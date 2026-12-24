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
#include "board.h"
#include "protocol.h"
#include "settings.h"
#include "system_info.h"
#include <web_socket.h>

#define TAG "BaktraqRecorder"

std::string BaktraqRecorder::RecordUrl() {
    // For example ws://192.168.1.50:8750/record/
    Settings settings("wifi", false);
    std::string url = settings.GetString("rec_url");
    if (url.rfind("ws://", 0) != 0 && url.rfind("wss://", 0) != 0) {
        return "";
    }
    return url;
}

int BaktraqRecorder::Seconds() const {
    return static_cast<int>(static_cast<uint64_t>(packets_) * frame_ms_ / 1000);
}

bool BaktraqRecorder::Start() {
    if (active_) {
        return true;
    }
    if (RecordUrl().empty()) {
        return false;
    }
    char id[17];
    snprintf(id, sizeof(id), "%08x%08x", static_cast<unsigned>(esp_random()), static_cast<unsigned>(esp_random()));
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (ring_ == nullptr) {
            capacity_ = kMaxQueuedBytes;
            ring_ = static_cast<uint8_t*>(heap_caps_malloc(capacity_, MALLOC_CAP_SPIRAM));
            if (ring_ == nullptr) {
                capacity_ = 128 * 1024;
                ring_ = static_cast<uint8_t*>(malloc(capacity_));
            }
            if (ring_ == nullptr) {
                return false;
            }
        }
        head_ = tail_ = used_ = 0;
        head_seq_ = 0;
        dropped_ = 0;
        pending_marks_ = 0;
        id_ = id;
    }
    packets_ = 0;
    saved_ = false;
    saved_seconds_ = 0;
    stopping_ = false;
    connected_ = false;
    active_ = true;
    if (xTaskCreate([](void* arg) {
            static_cast<BaktraqRecorder*>(arg)->Task();
            vTaskDelete(NULL);
        }, "baktraq_rec", 6144, this, 2, nullptr) != pdPASS) {
        active_ = false;
        return false;
    }
    ESP_LOGI(TAG, "Recording %s started", id_.c_str());
    return true;
}

void BaktraqRecorder::Stop() {
    if (active_) {
        stopping_ = true;
    }
}

void BaktraqRecorder::Mark() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (active_ && !stopping_) {
        pending_marks_++;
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
    if (ring_ == nullptr) {
        return;
    }
    while (used_ + len + 2 > capacity_ && used_ > 0) {   // offline for too long: the oldest audio goes
        DropFront();
        dropped_++;
    }
    uint8_t header[2] = {static_cast<uint8_t>(len & 0xff), static_cast<uint8_t>(len >> 8)};
    WriteBytes(header, 2);
    WriteBytes(packet->payload.data(), len);
    packets_++;
}

void BaktraqRecorder::WriteBytes(const uint8_t* data, size_t len) {
    size_t first = std::min(len, capacity_ - tail_);
    memcpy(ring_ + tail_, data, first);
    memcpy(ring_, data + first, len - first);
    tail_ = (tail_ + len) % capacity_;
    used_ += len;
}

void BaktraqRecorder::ReadBytes(size_t pos, uint8_t* out, size_t len) const {
    pos %= capacity_;
    size_t first = std::min(len, capacity_ - pos);
    memcpy(out, ring_ + pos, first);
    memcpy(out + first, ring_, len - first);
}

void BaktraqRecorder::DropFront() {
    uint8_t header[2];
    ReadBytes(head_, header, 2);
    size_t len = header[0] | (header[1] << 8);
    head_ = (head_ + 2 + len) % capacity_;
    used_ -= 2 + len;
    head_seq_++;
}

bool BaktraqRecorder::Connect() {
    websocket_.reset();
    connected_ = false;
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
        if (cJSON_IsString(type) && strcmp(type->valuestring, "saved") == 0) {
            saved_seconds_ = cJSON_IsNumber(seconds) ? seconds->valueint : 0;
            saved_ = true;
        }
        cJSON_Delete(root);
    });
    websocket_->OnDisconnected([this]() { connected_ = false; });
    std::string url = RecordUrl();
    if (auto opened = websocket_->Connect(url.c_str()); !opened) {
        ESP_LOGW(TAG, "Receiver not reachable");
        return false;
    }
    std::string hello = "{\"type\":\"start\",\"id\":\"" + id_ + "\",\"sample_rate\":16000,\"frame_ms\":" + std::to_string(frame_ms_) + "}";
    if (!websocket_->Send(hello)) {
        return false;
    }
    connected_ = true;
    return true;
}

void BaktraqRecorder::Task() {
    int64_t stop_started = 0;
    int64_t next_connect = 0;
    bool stop_sent = false;
    std::vector<uint8_t> payload;
    payload.reserve(512);
    while (true) {
        int64_t now = esp_timer_get_time();
        if (stopping_ && stop_started == 0) {
            stop_started = now;
        }
        // Give up 20 s after Stop: the receiver finishes a recording by itself when the gadget stays away.
        if (stopping_ && (saved_ || now - stop_started > 20 * 1000000LL)) {
            break;
        }
        if (!connected_) {
            if (now >= next_connect) {
                if (!Connect()) {
                    next_connect = esp_timer_get_time() + 3 * 1000000LL;
                }
            }
            if (!connected_) {
                vTaskDelay(pdMS_TO_TICKS(200));
                continue;
            }
        }
        int marks = 0;
        uint32_t seq = 0;
        payload.clear();
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (used_ > 0) {
                uint8_t header[2];
                ReadBytes(head_, header, 2);
                payload.resize(header[0] | (header[1] << 8));
                ReadBytes(head_ + 2, payload.data(), payload.size());
                seq = head_seq_;
            } else {
                marks = pending_marks_;
                pending_marks_ = 0;
            }
        }
        if (!payload.empty()) {
            if (websocket_->Send(payload.data(), payload.size(), true)) {
                std::lock_guard<std::mutex> lock(mutex_);
                if (used_ > 0 && head_seq_ == seq) {   // still the oldest: it has been sent, let it go
                    DropFront();
                }
            } else {
                connected_ = false;   // it stays in the buffer and is sent after the reconnect
            }
            continue;
        }
        for (int i = 0; i < marks; i++) {
            websocket_->Send(std::string("{\"type\":\"mark\"}"));
        }
        if (stopping_ && !stop_sent) {
            stop_sent = websocket_->Send(std::string("{\"type\":\"stop\"}"));
            if (!stop_sent) {
                connected_ = false;
            }
        }
        vTaskDelay(pdMS_TO_TICKS(20));
    }
    if (websocket_) {
        websocket_->Close();
        websocket_.reset();
    }
    bool saved = saved_;
    int seconds = saved ? saved_seconds_.load() : Seconds();
    ESP_LOGI(TAG, "Recording %s ended: %d s, saved=%d, dropped=%u", id_.c_str(), seconds, saved, static_cast<unsigned>(dropped_));
    {
        std::lock_guard<std::mutex> lock(mutex_);
        free(ring_);
        ring_ = nullptr;
        used_ = 0;
    }
    connected_ = false;
    stopping_ = false;
    active_ = false;
    Application::GetInstance().Schedule([saved, seconds]() {
        char text[48];
        snprintf(text, sizeof(text), saved ? "Saved %d:%02d" : "Sent %d:%02d, not confirmed", seconds / 60, seconds % 60);
        Application::GetInstance().OnRecordingFinished(text, saved);
    });
}
