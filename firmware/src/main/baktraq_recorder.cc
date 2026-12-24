#include "baktraq_recorder.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include <cJSON.h>
#include <esp_heap_caps.h>
#include <esp_log.h>
#include <esp_random.h>
#include <esp_timer.h>

#include "application.h"
#include "baktraq_find.h"
#include "baktraq_store.h"
#include "board.h"
#include "protocol.h"
#include "settings.h"
#include "system_info.h"
#include <web_socket.h>

#define TAG "BaktraqRecorder"

namespace {
constexpr int64_t kSecond = 1000000LL;
constexpr int64_t kFirstConnectWait = 8 * kSecond;     // a new recording waits this long for the receiver
constexpr int64_t kOfflineWait = 20 * kSecond;         // a running one waits this long after a drop
constexpr int64_t kStopOfflineWait = 4 * kSecond;      // and this long when the button already said stop
constexpr int64_t kSavedWait = 20 * kSecond;           // for the receiver's "saved"
constexpr int64_t kSavedWaitConfirming = 10 * kSecond; // the same, from a receiver that confirms what it holds
constexpr int64_t kConfirmWait = 12 * kSecond;         // sent audio must be confirmed within this time
constexpr int64_t kAnswerWait = 5 * kSecond;           // for the answer to "start"
constexpr int64_t kRetry = 3 * kSecond;
constexpr int64_t kSendStoredEvery = 30 * kSecond;     // then less and less often, to spare the battery
constexpr int64_t kSendStoredSlowest = 300 * kSecond;

int64_t Now() { return esp_timer_get_time(); }
}  // namespace

std::string BaktraqRecorder::Setting() {
    Settings settings("wifi", false);
    std::string url = settings.GetString("rec_url");
    if (url == "auto" || url.rfind("ws://", 0) == 0 || url.rfind("wss://", 0) == 0) {
        return url;
    }
    return "";
}

int BaktraqRecorder::Seconds() const {
    return static_cast<int>(static_cast<uint64_t>(packets_) * frame_ms_ / 1000);
}

int BaktraqRecorder::Waiting() { return BaktraqStore::GetInstance().Waiting(); }

void BaktraqRecorder::SendSoon() {
    send_soon_ = true;
    if (task_ != nullptr) {
        xTaskNotifyGive(task_);
    }
}

void BaktraqRecorder::Begin() {
    if (task_ != nullptr) {
        return;
    }
    {
        Settings settings("wifi", false);
        last_good_ = settings.GetString("rec_last");
    }
    xTaskCreate([](void* arg) {
        static_cast<BaktraqRecorder*>(arg)->Task();
        vTaskDelete(NULL);
    }, "baktraq_rec", 8192, this, 2, &task_);
}

// ---------------------------------------------------------------- the ring

void BaktraqRecorder::RingWrite(const uint8_t* data, size_t len) {
    size_t first = std::min(len, capacity_ - tail_);
    memcpy(ring_ + tail_, data, first);
    memcpy(ring_, data + first, len - first);
    tail_ = (tail_ + len) % capacity_;
    used_ += len;
    unsent_ += len;
}

void BaktraqRecorder::RingRead(size_t pos, uint8_t* out, size_t len) const {
    pos %= capacity_;
    size_t first = std::min(len, capacity_ - pos);
    memcpy(out, ring_ + pos, first);
    memcpy(out + first, ring_, len - first);
}

size_t BaktraqRecorder::RingEntryLength(size_t pos) const {
    uint8_t header[2];
    RingRead(pos, header, 2);
    return header[0] | (header[1] << 8);
}

void BaktraqRecorder::RingDropOldest() {
    if (used_ == 0) {
        return;
    }
    size_t len = RingEntryLength(head_);
    bool was_unsent = used_ == unsent_;
    head_ = (head_ + 2 + len) % capacity_;
    used_ -= 2 + len;
    if (len > 0) {
        head_number_++;
    }
    if (was_unsent) {
        send_ = head_;
        unsent_ = used_;
        send_number_ = head_number_;
        lost_unsent_++;
    }
}

void BaktraqRecorder::RingAppend(const uint8_t* data, size_t len) {
    while (used_ + len + 2 > capacity_ && used_ > 0) {
        if (used_ == unsent_) {
            dropped_++;   // nothing already sent is left to give up: the oldest unsent audio goes
        }
        RingDropOldest();
    }
    uint8_t header[2] = {static_cast<uint8_t>(len & 0xff), static_cast<uint8_t>(len >> 8)};
    RingWrite(header, 2);
    if (len > 0) {
        RingWrite(data, len);
    }
}

// Give up what the receiver holds for sure.
void BaktraqRecorder::RingDropConfirmed() {
    uint32_t confirmed = confirmed_;
    while (used_ > unsent_ && head_number_ < confirmed) {
        RingDropOldest();
    }
}

void BaktraqRecorder::RingRewind() {
    send_ = head_;
    unsent_ = used_;
    send_number_ = head_number_;
}

// ---------------------------------------------------------------- called by the application

bool BaktraqRecorder::Start() {
    if (active_) {
        return true;
    }
    if (!HasReceiver() && !BaktraqStore::GetInstance().Ready()) {
        return false;
    }
    char id[17];
    snprintf(id, sizeof(id), "%08x%08x", static_cast<unsigned>(esp_random()), static_cast<unsigned>(esp_random()));
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (ring_ == nullptr) {
            capacity_ = kRingBytes;
            ring_ = static_cast<uint8_t*>(heap_caps_malloc(capacity_, MALLOC_CAP_SPIRAM));
            if (ring_ == nullptr) {
                capacity_ = 128 * 1024;
                ring_ = static_cast<uint8_t*>(malloc(capacity_));
            }
            if (ring_ == nullptr) {
                return false;
            }
        }
        head_ = send_ = tail_ = used_ = unsent_ = 0;
        head_number_ = send_number_ = 0;
        lost_unsent_ = dropped_ = 0;
        id_ = id;
    }
    packets_ = 0;
    stopping_ = false;
    connected_ = false;
    storing_ = false;
    storage_full_ = false;
    active_ = true;
    if (task_ != nullptr) {
        xTaskNotifyGive(task_);
    }
    ESP_LOGI(TAG, "Recording %s started", id_.c_str());
    return true;
}

void BaktraqRecorder::Stop() {
    if (active_) {
        stopping_ = true;
        if (task_ != nullptr) {
            xTaskNotifyGive(task_);
        }
    }
}

void BaktraqRecorder::Mark() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!active_ || stopping_) {
        return;
    }
    if (storing_) {
        BaktraqStore::GetInstance().AppendMark();
    } else if (ring_ != nullptr) {
        RingAppend(nullptr, 0);
    }
}

void BaktraqRecorder::Push(std::unique_ptr<AudioStreamPacket> packet) {
    if (!active_ || stopping_ || !packet || packet->payload.empty()) {
        return;
    }
    if (packet->frame_duration > 0) {
        frame_ms_ = packet->frame_duration;
    }
    size_t len = packet->payload.size();
    if (len > 4000) {
        return;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    if (storing_) {
        if (storage_full_) {
            return;
        }
        if (!BaktraqStore::GetInstance().AppendPacket(packet->payload.data(), len)) {
            storage_full_ = true;
            return;
        }
    } else {
        if (ring_ == nullptr) {
            return;
        }
        RingAppend(packet->payload.data(), len);
    }
    packets_++;
}

// ---------------------------------------------------------------- the connection

std::string BaktraqRecorder::Hello(const std::string& id, uint32_t from, int frame_ms, int ended_ago) const {
    std::string hello = "{\"type\":\"start\",\"id\":\"" + id + "\",\"sample_rate\":16000,\"frame_ms\":" + std::to_string(frame_ms) +
                        ",\"from\":" + std::to_string(from);
    if (ended_ago >= 0) {
        hello += ",\"ended_ago\":" + std::to_string(ended_ago);
    }
    return hello + "}";
}

void BaktraqRecorder::Disconnect() {
    if (websocket_) {
        websocket_->Close();
        websocket_.reset();
    }
    connected_ = false;
}

bool BaktraqRecorder::Open(const std::string& url, const std::string& hello) {
    Disconnect();
    auto network = Board::GetInstance().GetNetwork();
    websocket_ = network->CreateWebSocket(2);
    if (websocket_ == nullptr) {
        return false;
    }
    Settings settings("wifi", false);
    std::string token = settings.GetString("rec_key");
    if (!token.empty()) {
        if (token.find(" ") == std::string::npos) {
            token = "Bearer " + token;
        }
        websocket_->SetHeader("Authorization", token.c_str());
    }
    websocket_->SetHeader("Device-Id", SystemInfo::GetMacAddress().c_str());
    websocket_->OnData([this](const char* data, size_t len, bool binary) {
        if (binary) {
            return;
        }
        cJSON* root = cJSON_ParseWithLength(data, len);
        if (root == nullptr) {
            return;
        }
        cJSON* type = cJSON_GetObjectItem(root, "type");
        cJSON* seconds = cJSON_GetObjectItem(root, "seconds");
        cJSON* packets = cJSON_GetObjectItem(root, "packets");
        if (cJSON_IsString(type) && strcmp(type->valuestring, "saved") == 0) {
            saved_seconds_ = cJSON_IsNumber(seconds) ? seconds->valueint : 0;
            saved_ = true;
        } else if (cJSON_IsString(type) &&
                   (strcmp(type->valuestring, "have") == 0 || strcmp(type->valuestring, "recording") == 0)) {
            if (cJSON_IsNumber(packets) && packets->valuedouble >= 0) {
                uint32_t held = static_cast<uint32_t>(packets->valuedouble);
                if (count_confirmations_ && held > confirmed_) {
                    confirmed_ = held;
                }
                confirmed_at_ = Now();
                confirms_ = true;
            }
            if (strcmp(type->valuestring, "recording") == 0) {
                answered_ = true;
            }
        }
        cJSON_Delete(root);
    });
    websocket_->OnDisconnected([this]() { connected_ = false; });
    if (auto opened = websocket_->Connect(url.c_str()); !opened) {
        websocket_.reset();
        return false;
    }
    answered_ = false;
    confirms_ = false;        // learnt again from this receiver's answer
    if (!websocket_->Send(hello)) {
        Disconnect();
        return false;
    }
    connected_ = true;
    // Nothing is sent before the receiver has answered: its answer says whether it confirms what it holds.
    int64_t until = Now() + kAnswerWait;
    while (!answered_ && connected_ && Now() < until) {
        vTaskDelay(pdMS_TO_TICKS(20));
    }
    if (!answered_ || !connected_) {
        ESP_LOGW(TAG, "No answer from the receiver");
        Disconnect();
        return false;
    }
    confirmed_at_ = Now();
    return true;
}

bool BaktraqRecorder::Connect(const std::string& hello) {
    std::string setting = Setting();
    if (setting.empty() || !BaktraqNetworkUp()) {
        return false;
    }
    if (setting != "auto") {
        return Open(setting, hello);
    }
    // "auto": the address that worked last time, then whoever announces the service, then the gateway.
    if (!last_good_.empty() && Open(last_good_, hello)) {
        return true;
    }
    std::vector<std::string> candidates = BaktraqFindReceivers(&active_);
    std::string gateway = BaktraqGatewayReceiver();
    if (!gateway.empty()) {
        candidates.push_back(gateway);
    }
    for (const auto& url : candidates) {
        if (url == last_good_) {
            continue;
        }
        if (Open(url, hello)) {
            last_good_ = url;
            Settings settings("wifi", true);
            settings.SetString("rec_last", url);
            ESP_LOGI(TAG, "Found the receiver");
            return true;
        }
    }
    ESP_LOGW(TAG, "Receiver not found");
    return false;
}

// ---------------------------------------------------------------- one recording

bool BaktraqRecorder::MoveToStorage() {
    auto& store = BaktraqStore::GetInstance();
    if (!store.Ready()) {
        return false;
    }
    uint32_t from;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        RingDropConfirmed();
        RingRewind();   // what was sent but never confirmed may not have arrived: keep it too
        from = head_number_;
    }
    if (!store.Create(id_, from, frame_ms_)) {
        return false;
    }
    std::vector<uint8_t> entry;
    while (true) {
        bool mark = false;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (used_ == 0) {
                storing_ = true;   // from here Push() writes straight to storage
                break;
            }
            size_t len = RingEntryLength(head_);
            entry.resize(len);
            if (len > 0) {
                RingRead(head_ + 2, entry.data(), len);
            }
            mark = len == 0;
            RingDropOldest();
        }
        bool ok = mark ? store.AppendMark() : store.AppendPacket(entry.data(), entry.size());
        if (!ok) {
            storage_full_ = true;
        }
    }
    ESP_LOGI(TAG, "Recording %s moved to the gadget's storage from packet %u", id_.c_str(), static_cast<unsigned>(from));
    return true;
}

BaktraqRecorder::Outcome BaktraqRecorder::RunRecording() {
    auto& store = BaktraqStore::GetInstance();
    // A connection that was sending a kept recording is closed first, so that none of its late answers
    // ("saved", "have") can be taken for this recording's.
    Disconnect();
    confirms_ = false;
    confirmed_ = 0;
    count_confirmations_ = true;
    saved_ = false;
    saved_seconds_ = 0;
    int64_t started = Now();
    int64_t stop_started = 0;
    int64_t offline_since = started;
    int64_t next_connect = 0;
    bool ever_connected = false;
    bool stop_sent = false;
    int64_t stop_sent_at = 0;
    bool full_told = false;
    std::vector<uint8_t> payload;
    payload.reserve(512);

    while (true) {
        int64_t now = Now();
        if (stopping_ && stop_started == 0) {
            stop_started = now;
        }

        if (storing_) {
            if (storage_full_ && !stopping_ && !full_told) {
                full_told = true;
                Application::GetInstance().Schedule([]() { Application::GetInstance().StopRecordingStorageFull(); });
            }
            if (stopping_) {
                store.Close();
                return Outcome::kKept;
            }
            ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(200));
            continue;
        }

        if (stopping_ && saved_) {
            return Outcome::kSaved;
        }
        if (stopping_ && stop_sent && connected_ && now - stop_sent_at > (confirms_ ? kSavedWaitConfirming : kSavedWait)) {
            if (!confirms_) {
                return Outcome::kUnconfirmed;   // everything went out; an old receiver finishes it by itself
            }
            ESP_LOGW(TAG, "No answer to stop");
            Disconnect();                       // what is not confirmed is still in memory: try again, or keep it
            offline_since = now;
        }
        if (connected_ && confirms_ && !stop_sent) {
            bool waiting_for_it;
            {
                std::lock_guard<std::mutex> lock(mutex_);
                waiting_for_it = send_number_ > confirmed_;
            }
            if (!waiting_for_it) {
                confirmed_at_ = now;
            } else if (now - confirmed_at_ > kConfirmWait) {
                ESP_LOGW(TAG, "The receiver stopped confirming");
                Disconnect();                   // it looks connected but takes nothing in
                offline_since = now;
            }
        }

        if (!connected_) {
            stop_sent = false;
            if (now >= next_connect) {
                uint32_t from;
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    RingDropConfirmed();
                    RingRewind();
                    from = head_number_;
                }
                if (Connect(Hello(id_, from, frame_ms_, -1))) {
                    ever_connected = true;
                } else {
                    next_connect = Now() + kRetry;
                }
                now = Now();
            }
            if (!connected_) {
                int64_t wait = !HasReceiver() ? 0 : stopping_ ? kStopOfflineWait : !BaktraqNetworkUp() ? 3 * kSecond
                             : ever_connected ? kOfflineWait : kFirstConnectWait;
                int64_t since = stopping_ ? std::max(offline_since, stop_started) : offline_since;
                if (now - since > wait) {
                    Disconnect();
                    if (MoveToStorage()) {
                        continue;
                    }
                    if (stopping_ && now - stop_started > kSavedWait) {
                        return Outcome::kLost;   // no receiver and nowhere to keep it
                    }
                }
                ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(200));
                continue;
            }
        }
        offline_since = now;

        bool mark = false;
        bool have = false;
        uint32_t lost = 0;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (unsent_ > 0) {
                size_t len = RingEntryLength(send_);
                payload.resize(len);
                if (len > 0) {
                    RingRead(send_ + 2, payload.data(), len);
                }
                mark = len == 0;
                have = true;
                lost = lost_unsent_;
            }
        }
        if (have) {
            bool sent = mark ? websocket_->Send(std::string("{\"type\":\"mark\"}")) : websocket_->Send(payload.data(), payload.size(), true);
            if (!sent) {
                connected_ = false;   // it stays in the ring and goes out after the reconnect
                offline_since = Now();
                continue;
            }
            std::lock_guard<std::mutex> lock(mutex_);
            if (lost_unsent_ == lost && unsent_ > 0) {   // still where we read it: it has been sent
                size_t len = RingEntryLength(send_);
                send_ = (send_ + 2 + len) % capacity_;
                unsent_ -= 2 + len;
                if (len > 0) {
                    send_number_++;
                }
                RingDropConfirmed();
                if (!confirms_) {   // an old receiver never confirms: keep only the last stretch that was sent
                    while (used_ - unsent_ > kKeepSentBytes) {
                        RingDropOldest();
                    }
                }
            }
            continue;
        }
        if (stopping_ && !stop_sent) {
            stop_sent = websocket_->Send(std::string("{\"type\":\"stop\"}"));
            stop_sent_at = Now();
            if (!stop_sent) {
                connected_ = false;
                offline_since = Now();
            }
            continue;
        }
        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(20));
    }
}

// ---------------------------------------------------------------- what was kept on the gadget

bool BaktraqRecorder::SendStored() {
    auto& store = BaktraqStore::GetInstance();
    auto list = store.List();
    if (list.empty()) {
        return true;
    }
    int sent_count = 0;
    std::vector<uint8_t> packet;
    for (const auto& info : list) {
        if (active_) {
            break;   // a new recording comes first
        }
        saved_ = false;
        count_confirmations_ = false;   // these numbers belong to a kept recording, not to one being made
        if (!Connect(Hello(info.id, info.from, info.frame_ms, info.ended && info.age_known ? static_cast<int>(info.ended_ago) : -1))) {
            break;
        }
        syncing_ = true;
        auto reader = store.Open(info.serial);
        bool ok = true;
        int count = 0;
        while (ok && !active_) {
            auto kind = reader->Next(packet);
            if (kind == BaktraqStore::Record::kEnd) {
                break;
            }
            ok = kind == BaktraqStore::Record::kMark ? websocket_->Send(std::string("{\"type\":\"mark\"}"))
                                                     : websocket_->Send(packet.data(), packet.size(), true);
            if (++count % 50 == 0) {
                vTaskDelay(1);   // let the rest of the gadget breathe
            }
        }
        if (ok && !active_) {
            ok = websocket_->Send(std::string("{\"type\":\"stop\"}"));
            int64_t until = Now() + kSavedWait;
            while (ok && !saved_ && connected_ && !active_ && Now() < until) {
                vTaskDelay(pdMS_TO_TICKS(50));
            }
        }
        bool done = ok && saved_ && !active_;
        Disconnect();
        if (!done) {
            break;   // sent again from its beginning next time; the receiver skips what it holds
        }
        store.Delete(info.serial);
        sent_count++;
        ESP_LOGI(TAG, "Stored recording %s sent (%d packets)", info.id.c_str(), count);
    }
    Disconnect();
    if (sent_count > 0) {
        Application::GetInstance().Schedule([sent_count]() { Application::GetInstance().OnStoredRecordingsSent(sent_count); });
    }
    return store.Waiting() == 0;
}

// ---------------------------------------------------------------- the background task

void BaktraqRecorder::Task() {
    BaktraqFindBegin();
    auto& store = BaktraqStore::GetInstance();
    store.Begin();
    int64_t next_send = Now() + 5 * kSecond;
    int64_t send_every = kSendStoredEvery;
    while (true) {
        if (active_) {
            Outcome outcome = RunRecording();
            Disconnect();
            int seconds = outcome == Outcome::kSaved && saved_seconds_ > 0 ? saved_seconds_.load() : Seconds();
            ESP_LOGI(TAG, "Recording %s ended: %d s, outcome=%d, dropped=%u", id_.c_str(), seconds, static_cast<int>(outcome),
                     static_cast<unsigned>(dropped_));
            {
                std::lock_guard<std::mutex> lock(mutex_);
                free(ring_);
                ring_ = nullptr;
                used_ = unsent_ = 0;
            }
            storing_ = false;
            stopping_ = false;
            active_ = false;
            bool full = storage_full_;
            Application::GetInstance().Schedule([outcome, seconds, full]() {
                char text[48];
                const char* what = outcome == Outcome::kSaved ? "Saved" : outcome == Outcome::kKept ? (full ? "Storage full. Kept" : "Kept on gadget")
                                 : outcome == Outcome::kUnconfirmed ? "Sent, not confirmed" : "Could not be saved";
                snprintf(text, sizeof(text), "%s %d:%02d", what, seconds / 60, seconds % 60);
                Application::GetInstance().OnRecordingFinished(text, outcome == Outcome::kSaved || outcome == Outcome::kKept);
            });
            next_send = Now() + 2 * kSecond;
            send_every = kSendStoredEvery;
            continue;
        }
        if (store.Ready()) {
            bool more_to_erase = store.Tidy(1);
            bool soon = send_soon_.exchange(false);
            if (soon) {
                send_every = kSendStoredEvery;
            }
            if ((soon || Now() >= next_send) && store.Waiting() > 0 && HasReceiver() && BaktraqNetworkUp()) {
                bool all = SendStored();   // sets syncing_ once a receiver has answered
                syncing_ = false;
                next_send = Now() + (all ? 2 * kSecond : send_every);
                send_every = all ? kSendStoredEvery : std::min(send_every * 2, kSendStoredSlowest);
            } else if (Now() >= next_send) {
                next_send = Now() + kSendStoredEvery;
            }
            ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(more_to_erase ? 20 : 1000));
        } else {
            ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(1000));
        }
    }
}
