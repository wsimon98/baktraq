#ifndef BAKTRAQ_RECORDER_H
#define BAKTRAQ_RECORDER_H

// baktraq recorder: streams the microphone (the same Opus packets the voice chat uses) to a receiver,
// which is the baktraq phone app or a self-hosted baktraq server. The receiver's address and this gadget's
// key are set on the Wi-Fi set-up page and kept in NVS ("wifi": rec_url, rec_key).
// Network drops are bridged: packets wait in memory (about 10 minutes) and are sent after the reconnect.

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

struct AudioStreamPacket;
class WebSocket;

class BaktraqRecorder {
public:
    static BaktraqRecorder& GetInstance() {
        static BaktraqRecorder instance;
        return instance;
    }

    // All four are called from the application's main task.
    bool Start();                                        // false when no receiver address is set
    void Stop();                                         // sends what is left, then "stop"; returns at once
    void Mark();                                         // bookmark "now"
    void Push(std::unique_ptr<AudioStreamPacket> packet);

    bool IsActive() const { return active_; }            // from Start() until the sender task has finished
    bool IsStopping() const { return stopping_; }
    int Seconds() const;                                 // length recorded so far

private:
    BaktraqRecorder() = default;
    void Task();
    bool Connect();
    static std::string RecordUrl();

public:
    static bool HasReceiver() { return !RecordUrl().empty(); }

private:

    static constexpr size_t kMaxQueuedBytes = 1536 * 1024;   // about 10 minutes of speech

    // Packets wait in one block of external RAM as [2-byte length][payload], oldest first.
    void WriteBytes(const uint8_t* data, size_t len);
    void ReadBytes(size_t pos, uint8_t* out, size_t len) const;
    void DropFront();

    std::mutex mutex_;
    uint8_t* ring_ = nullptr;
    size_t capacity_ = 0;
    size_t head_ = 0;
    size_t tail_ = 0;
    size_t used_ = 0;
    uint32_t head_seq_ = 0;      // goes up each time the oldest packet leaves
    uint32_t dropped_ = 0;
    int pending_marks_ = 0;

    std::atomic<bool> active_{false};
    std::atomic<bool> stopping_{false};
    std::atomic<bool> connected_{false};
    std::atomic<bool> saved_{false};
    std::atomic<int> saved_seconds_{0};
    std::atomic<uint32_t> packets_{0};
    int frame_ms_ = 60;
    std::string id_;
    std::shared_ptr<WebSocket> websocket_;
};

#endif  // BAKTRAQ_RECORDER_H
