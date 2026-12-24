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
constexpr int64_t kLoopLookEvery = 30 * kSecond;       // a loop kept on the gadget looks for the receiver this often,
constexpr int64_t kLoopLookSlowest = 120 * kSecond;    // then less often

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

int BaktraqRecorder::SecondsSinceReceiver() const {
    int64_t at = receiver_at_;
    return at == 0 ? -1 : static_cast<int>((Now() - at) / kSecond);
}

void BaktraqRecorder::SendSoon() {
    send_soon_ = true;
    if (task_ != nullptr) {
        xTaskNotifyGive(task_);
    }
}

void BaktraqRecorder::LookForReceiver() {
    look_ = true;
    SendSoon();
}

void BaktraqRecorder::Begin() {
    if (task_ != nullptr) {
        return;
    }
    {
        Settings settings("wifi", false);
        last_good_ = settings.GetString("rec_last");
        int keep = settings.GetInt("keep_min", 5);
        keep_minutes_ = keep >= 1 && keep <= 60 ? keep : 5;
    }
    replay_ = static_cast<uint8_t*>(heap_caps_malloc(kReplayBytes, MALLOC_CAP_SPIRAM));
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

uint16_t BaktraqRecorder::RingEntryHeader(size_t pos) const {
    uint8_t header[2];
    RingRead(pos, header, 2);
    return static_cast<uint16_t>(header[0] | (header[1] << 8));
}

size_t BaktraqRecorder::RingEntryLength(size_t pos) const {
    uint16_t header = RingEntryHeader(pos);
    return header >= kRingMark ? 0 : header;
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

void BaktraqRecorder::RingAppend(const uint8_t* data, size_t len, uint8_t mark) {
    while (used_ + len + 2 > capacity_ && used_ > 0) {
        if (used_ == unsent_) {
            dropped_++;   // nothing already sent is left to give up: the oldest unsent audio goes
        }
        RingDropOldest();
    }
    size_t value = len > 0 || mark == 0 ? len : kRingMark + mark;
    uint8_t header[2] = {static_cast<uint8_t>(value & 0xff), static_cast<uint8_t>(value >> 8)};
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

// ---------------------------------------------------------------- the last half minute, for playing back

void BaktraqRecorder::ReplayAdd(const uint8_t* data, size_t len) {
    if (replay_ == nullptr || len == 0 || len > 4000) {
        return;
    }
    auto at = [this](size_t pos) -> uint8_t& { return replay_[pos % kReplayBytes]; };
    int most = kReplayMs / std::max(frame_ms_, 1);
    while (replay_count_ > 0 && (replay_used_ + len + 2 > kReplayBytes || replay_count_ >= most)) {
        size_t oldest = at(replay_head_) | (at(replay_head_ + 1) << 8);
        replay_head_ = (replay_head_ + 2 + oldest) % kReplayBytes;
        replay_used_ -= 2 + oldest;
        replay_count_--;
    }
    size_t tail = replay_head_ + replay_used_;
    at(tail) = len & 0xff;
    at(tail + 1) = len >> 8;
    for (size_t i = 0; i < len; i++) {
        at(tail + 2 + i) = data[i];
    }
    replay_used_ += 2 + len;
    replay_count_++;
}

void BaktraqRecorder::StopReplay() { replay_stop_ = true; }

bool BaktraqRecorder::Replay() {
    if (active_ || replaying_) {
        return false;
    }
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (replay_ == nullptr || replay_count_ == 0) {
            return false;
        }
    }
    replay_stop_ = false;
    replaying_ = true;
    xTaskCreate([](void* arg) {
        auto* self = static_cast<BaktraqRecorder*>(arg);
        auto& audio = Application::GetInstance().GetAudioService();
        size_t pos, left;
        int count, frame_ms;
        {
            std::lock_guard<std::mutex> lock(self->mutex_);
            pos = self->replay_head_;
            left = self->replay_used_;
            count = self->replay_count_;
            frame_ms = self->frame_ms_;
        }
        ESP_LOGI(TAG, "Playing back %d packets", count);
        int played = 0;
        while (left > 0 && !self->replay_stop_ && !self->active_) {
            auto packet = std::make_unique<AudioStreamPacket>();
            {
                std::lock_guard<std::mutex> lock(self->mutex_);
                size_t len = self->replay_[pos % kReplayBytes] | (self->replay_[(pos + 1) % kReplayBytes] << 8);
                if (len == 0 || len + 2 > left) {
                    break;
                }
                packet->payload.resize(len);
                for (size_t i = 0; i < len; i++) {
                    packet->payload[i] = self->replay_[(pos + 2 + i) % kReplayBytes];
                }
                pos += 2 + len;
                left -= 2 + len;
            }
            packet->sample_rate = 16000;
            packet->frame_duration = frame_ms;
            audio.PushPacketToDecodeQueue(std::move(packet), true);   // waits while the player is busy
            played++;
        }
        ESP_LOGI(TAG, "Played back %d packets", played);
        self->replaying_ = false;
        vTaskDelete(NULL);
    }, "baktraq_play", 4096, this, 2, nullptr);
    return true;
}

// ---------------------------------------------------------------- called by the application

bool BaktraqRecorder::Start(bool loop) {
    if (active_) {
        return true;
    }
    replay_stop_ = true;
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
        replay_head_ = replay_used_ = 0;
        replay_count_ = 0;
        stretches_.clear();
        stretch_from_ = 0;
    }
    loop_ = loop;
    inside_ = false;
    back_to_live_ = false;
    packets_ = 0;
    stopping_ = false;
    connected_ = false;
    storing_ = false;
    storage_full_ = false;
    active_ = true;
    if (task_ != nullptr) {
        xTaskNotifyGive(task_);
    }
    ESP_LOGI(TAG, "%s %s started", loop ? "Loop" : "Recording", id_.c_str());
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

// A stretch of this loop was begun on the gadget. Remembers the newest few, for "keep".
void BaktraqRecorder::NewStretch(uint32_t serial) {
    if (!loop_ || serial == 0) {
        return;
    }
    stretches_.push_back(serial);
    if (stretches_.size() > kStretchesKept) {
        stretches_.erase(stretches_.begin());
    }
    if (inside_) {
        BaktraqStore::GetInstance().Keep(serial);   // a recording inside the loop is running: all of it stays
    }
}

// Writes a mark to the stretch being stored. In a loop a mark also says which stretches may no longer make
// room for newer audio: the one it is in, and as many before it as "keep" reaches back.
void BaktraqRecorder::StoreMark(uint8_t kind) {
    auto& store = BaktraqStore::GetInstance();
    store.AppendMark(kind);
    if (!loop_) {
        return;
    }
    if (kind == BaktraqStore::kMarkPlain || kind == BaktraqStore::kMarkBegin) {
        size_t reach = static_cast<size_t>(keep_minutes_ * 60 * 1000 / std::max(frame_ms_, 1) / kStretchPackets) + 2;
        for (size_t i = 0; i < stretches_.size() && i < reach; i++) {
            store.Keep(stretches_[stretches_.size() - 1 - i]);
        }
    } else {
        store.Keep(store.WritingSerial());
    }
}

void BaktraqRecorder::Mark(uint8_t kind) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!active_ || stopping_) {
        return;
    }
    if (loop_ && kind == BaktraqStore::kMarkBegin) {
        inside_ = true;
    }
    if (storing_) {
        StoreMark(kind);
    } else if (ring_ != nullptr) {
        RingAppend(nullptr, 0, kind);
    }
    if (loop_ && kind == BaktraqStore::kMarkEnd) {
        inside_ = false;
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
        auto& store = BaktraqStore::GetInstance();
        bool ok = store.AppendPacket(packet->payload.data(), len);
        for (int tries = 0; !ok && loop_ && tries < 4 && store.MakeRoomForLoop(kLoopReserve); tries++) {
            ok = store.AppendPacket(packet->payload.data(), len);   // the loop's oldest audio made room
        }
        if (!ok) {
            storage_full_ = true;
            return;
        }
    } else {
        if (ring_ == nullptr) {
            return;
        }
        RingAppend(packet->payload.data(), len);
    }
    ReplayAdd(packet->payload.data(), len);
    packets_++;
}

// ---------------------------------------------------------------- the connection

std::string BaktraqRecorder::Hello(const std::string& id, uint32_t from, int frame_ms, int ended_ago, bool loop, bool more) const {
    std::string hello = "{\"type\":\"start\",\"id\":\"" + id + "\",\"sample_rate\":16000,\"frame_ms\":" + std::to_string(frame_ms) +
                        ",\"from\":" + std::to_string(from);
    if (ended_ago >= 0) {
        hello += ",\"ended_ago\":" + std::to_string(ended_ago);
    }
    if (loop) {
        hello += ",\"loop\":true";
    }
    if (more) {
        hello += ",\"more\":true";   // a stretch of a loop that goes on after it: its "stop" ends the stretch only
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
                receiver_at_ = Now();
                // The receiver may send settings along. Names this firmware does not know are ignored.
                cJSON* settings = cJSON_GetObjectItem(root, "settings");
                cJSON* sounds = cJSON_GetObjectItem(settings, "sounds");
                cJSON* keep = cJSON_GetObjectItem(settings, "keep_minutes");
                if (cJSON_IsString(sounds)) {
                    int level = strcmp(sounds->valuestring, "off") == 0 ? 0 : strcmp(sounds->valuestring, "high") == 0 ? 2
                              : strcmp(sounds->valuestring, "low") == 0 ? 1 : -1;
                    if (level >= 0) {
                        Application::GetInstance().Schedule([level]() { Application::GetInstance().BaktraqSetSounds(level); });
                    }
                }
                if (cJSON_IsNumber(keep) && keep->valueint >= 1 && keep->valueint <= 60 && keep->valueint != keep_minutes_) {
                    keep_minutes_ = keep->valueint;
                    int minutes = keep->valueint;
                    Application::GetInstance().Schedule([minutes]() {
                        Settings settings("wifi", true);
                        settings.SetInt("keep_min", minutes);
                    });
                }
            } else {
                receiver_at_ = Now();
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
    if (hello.empty()) {      // only asked whether it is there
        receiver_at_ = Now();
        Disconnect();
        return true;
    }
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
    if (loop_) {
        while (store.CleanSectors() < static_cast<size_t>(kLoopReserve) && store.MakeRoomForLoop(kLoopReserve)) {
        }
    }
    if (!store.Create(id_, from, frame_ms_, loop_)) {
        return false;
    }
    {
        std::lock_guard<std::mutex> lock(mutex_);
        stretch_from_ = from;
        NewStretch(store.WritingSerial());
    }
    next_look_ = Now() + kLoopLookEvery;
    look_every_ = kLoopLookEvery;
    std::vector<uint8_t> entry;
    while (true) {
        bool mark = false;
        uint8_t kind = 0;
        bool ok = true;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (used_ == 0) {
                storing_ = true;   // from here Push() writes straight to storage
                break;
            }
            uint16_t header = RingEntryHeader(head_);
            size_t len = RingEntryLength(head_);
            entry.resize(len);
            if (len > 0) {
                RingRead(head_ + 2, entry.data(), len);
            }
            mark = len == 0;
            kind = header >= kRingMark ? header - kRingMark : 0;
            RingDropOldest();
            if (mark) {
                StoreMark(kind);
            }
        }
        if (!mark) {
            ok = store.AppendPacket(entry.data(), entry.size());
        }
        for (int tries = 0; !ok && loop_ && tries < 4 && store.MakeRoomForLoop(kLoopReserve); tries++) {
            ok = store.AppendPacket(entry.data(), entry.size());
        }
        if (!ok) {
            storage_full_ = true;
        }
    }
    ESP_LOGI(TAG, "Recording %s moved to the gadget's storage from packet %u", id_.c_str(), static_cast<unsigned>(from));
    return true;
}

namespace {
std::string MarkMessage(uint8_t kind) {
    switch (kind) {
        case BaktraqStore::kMarkBegin: return "{\"type\":\"mark\",\"kind\":\"begin\"}";
        case BaktraqStore::kMarkEnd: return "{\"type\":\"mark\",\"kind\":\"end\"}";
        case BaktraqStore::kMarkBookmark: return "{\"type\":\"mark\",\"kind\":\"bookmark\"}";
        default: return "{\"type\":\"mark\"}";
    }
}
}  // namespace

// A loop is being kept on the gadget. Three jobs, each time round: keep room ahead of the microphone by giving
// up the oldest audio, begin a new stretch every few minutes, and look for the receiver now and then. When the
// receiver is there, everything kept goes to it, and the loop carries on live.
void BaktraqRecorder::LoopOnGadget(int64_t now) {
    auto& store = BaktraqStore::GetInstance();
    if (store.CleanSectors() < static_cast<size_t>(kLoopReserve) && !store.MakeRoomForLoop(kLoopReserve) &&
        store.CleanSectors() == 0) {
        storage_full_ = true;   // everything on the gadget is to be kept: there is no room left to loop in
        return;
    }
    auto new_stretch = [&]() {
        std::lock_guard<std::mutex> lock(mutex_);
        store.Close();
        stretch_from_ = packets_;
        if (!store.Create(id_, stretch_from_, frame_ms_, true)) {
            storage_full_ = true;
            return false;
        }
        NewStretch(store.WritingSerial());
        return true;
    };
    if (packets_ - stretch_from_ >= static_cast<uint32_t>(kStretchPackets) && !new_stretch()) {
        return;
    }
    if (now < next_look_ || !HasReceiver() || !BaktraqNetworkUp()) {
        return;
    }
    next_look_ = Now() + look_every_;
    look_every_ = std::min(look_every_ * 2, kLoopLookSlowest);
    if (store.Waiting() == 0) {
        if (packets_ - stretch_from_ < 100 || !new_stretch()) {   // nothing finished to offer yet
            return;
        }
    }
    if (!SendStored(true) || stopping_) {
        return;   // not there, or not all of it went: try again later
    }
    // It took everything that was finished. Now the stretch being written: close it, send it too, and let
    // what the microphone hears meanwhile wait in memory.
    {
        std::lock_guard<std::mutex> lock(mutex_);
        store.Close();
        head_ = send_ = tail_ = used_ = unsent_ = 0;
        head_number_ = send_number_ = packets_;
        storing_ = false;
    }
    if (!SendStored(true)) {
        // It went away again. Older audio must reach it before newer audio does, so back to keeping.
        MoveToStorage();
        return;
    }
    back_to_live_ = true;
    ESP_LOGI(TAG, "Loop: the receiver is back, going on live from packet %u", static_cast<unsigned>(head_number_));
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
            if (loop_ && !storage_full_) {
                LoopOnGadget(now);
                if (back_to_live_) {
                    // The receiver is back and has what was kept. From here the loop goes out live again.
                    back_to_live_ = false;
                    confirms_ = false;
                    count_confirmations_ = true;
                    saved_ = false;
                    stop_sent = false;
                    ever_connected = true;
                    offline_since = Now();
                    next_connect = 0;
                    continue;
                }
            }
            ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(loop_ ? 100 : 200));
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
                if (Connect(Hello(id_, from, frame_ms_, -1, loop_))) {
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
        uint8_t kind = 0;
        bool have = false;
        uint32_t lost = 0;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (unsent_ > 0) {
                uint16_t header = RingEntryHeader(send_);
                size_t len = RingEntryLength(send_);
                payload.resize(len);
                if (len > 0) {
                    RingRead(send_ + 2, payload.data(), len);
                }
                mark = len == 0;
                kind = header >= kRingMark ? header - kRingMark : 0;
                have = true;
                lost = lost_unsent_;
            }
        }
        if (have) {
            bool sent = mark ? websocket_->Send(MarkMessage(kind)) : websocket_->Send(payload.data(), payload.size(), true);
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

bool BaktraqRecorder::SendStored(bool during_loop) {
    auto& store = BaktraqStore::GetInstance();
    auto list = store.List();
    if (list.empty()) {
        return true;
    }
    int sent_count = 0;
    std::vector<uint8_t> packet;
    // A new recording comes first. A loop that is itself waiting on the gadget sends in between, until it is stopped.
    auto give_way = [&]() { return during_loop ? stopping_.load() : active_.load(); };
    for (size_t n = 0; n < list.size(); n++) {
        const auto& info = list[n];
        if (give_way()) {
            break;
        }
        bool more = info.loop && during_loop && info.id == id_;
        for (size_t later = n + 1; later < list.size() && info.loop && !more; later++) {
            more = list[later].id == info.id;
        }
        saved_ = false;
        count_confirmations_ = false;   // these numbers belong to a kept recording, not to one being made
        if (!Connect(Hello(info.id, info.from, info.frame_ms, info.ended && info.age_known ? static_cast<int>(info.ended_ago) : -1,
                           info.loop, more))) {
            break;
        }
        syncing_ = true;
        store.Hold(info.serial);
        auto reader = store.Open(info.serial);
        bool ok = true;
        int count = 0;
        while (ok && !give_way()) {
            auto kind = reader->Next(packet);
            if (kind == BaktraqStore::Record::kEnd) {
                break;
            }
            ok = kind == BaktraqStore::Record::kMark ? websocket_->Send(MarkMessage(info.loop ? reader->mark() : 0))
                                                     : websocket_->Send(packet.data(), packet.size(), true);
            if (++count % 50 == 0) {
                vTaskDelay(1);   // let the rest of the gadget breathe
                if (during_loop && storing_) {
                    store.MakeRoomForLoop(kLoopReserve);   // the loop goes on being written meanwhile
                }
            }
        }
        if (ok && !give_way()) {
            ok = websocket_->Send(std::string("{\"type\":\"stop\"}"));
            int64_t until = Now() + kSavedWait;
            while (ok && !saved_ && connected_ && !give_way() && Now() < until) {
                vTaskDelay(pdMS_TO_TICKS(50));
            }
        }
        bool done = ok && saved_ && !give_way();
        store.Hold(0);
        Disconnect();
        if (!done) {
            break;   // sent again from its beginning next time; the receiver skips what it holds
        }
        store.Delete(info.serial);
        sent_count++;
        ESP_LOGI(TAG, "Stored recording %s sent (%d packets)", info.id.c_str(), count);
    }
    Disconnect();
    if (during_loop) {
        syncing_ = false;
    } else if (sent_count > 0) {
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
            bool loop = loop_;
            loop_ = false;
            inside_ = false;
            Application::GetInstance().Schedule([outcome, seconds, full, loop]() {
                char text[48];
                if (loop) {
                    snprintf(text, sizeof(text), "%s", outcome == Outcome::kSaved ? "Loop off" : outcome == Outcome::kKept
                             ? (full ? "Storage full. Loop off" : "Loop off. Rest is on gadget") : outcome == Outcome::kUnconfirmed
                             ? "Loop off, not confirmed" : "Loop could not be saved");
                } else {
                    const char* what = outcome == Outcome::kSaved ? "Saved" : outcome == Outcome::kKept ? (full ? "Storage full. Kept" : "Kept on gadget")
                                     : outcome == Outcome::kUnconfirmed ? "Sent, not confirmed" : "Could not be saved";
                    snprintf(text, sizeof(text), "%s %d:%02d", what, seconds / 60, seconds % 60);
                }
                Application::GetInstance().OnRecordingFinished(text, outcome == Outcome::kSaved || outcome == Outcome::kKept);
            });
            next_send = Now() + 2 * kSecond;
            send_every = kSendStoredEvery;
            continue;
        }
        if (store.Ready()) {
            bool more_to_erase = store.Tidy(1);
            bool soon = send_soon_.exchange(false);
            bool look = look_.exchange(false);
            if (soon) {
                send_every = kSendStoredEvery;
            }
            if ((soon || Now() >= next_send) && store.Waiting() > 0 && HasReceiver() && BaktraqNetworkUp()) {
                bool all = SendStored();   // sets syncing_ once a receiver has answered
                syncing_ = false;
                next_send = Now() + (all ? 2 * kSecond : send_every);
                send_every = all ? kSendStoredEvery : std::min(send_every * 2, kSendStoredSlowest);
            } else if (look && store.Waiting() == 0 && HasReceiver() && BaktraqNetworkUp()) {
                // Nothing to send, but somebody asked: is the receiver there? The status shows the answer.
                bool there = Connect("");
                Disconnect();
                if (!there) {
                    receiver_at_ = 0;
                }
                Application::GetInstance().Schedule([]() { Application::GetInstance().BaktraqStatus(false); });
            } else if (Now() >= next_send) {
                next_send = Now() + kSendStoredEvery;
            }
            ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(more_to_erase ? 20 : 1000));
        } else {
            ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(1000));
        }
    }
}
