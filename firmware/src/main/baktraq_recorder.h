#ifndef BAKTRAQ_RECORDER_H
#define BAKTRAQ_RECORDER_H

// baktraq recorder: sends the microphone (the same Opus packets the voice chat uses) to a receiver, which is the
// baktraq phone app or a self-hosted baktraq server. docs/protocol.md in the baktraq repository is the contract.
//
// - The receiver's address (or the word "auto": find the phone) and this gadget's key are kept in the settings
//   area ("wifi": rec_url, rec_key).
// - While the receiver answers, audio goes out as it is recorded. Audio stays in memory until the receiver has
//   said that it holds it, so after a dropped connection the gadget sends that part again.
// - When the receiver cannot be reached, the recording moves to the gadget's own storage (baktraq_store) and is
//   sent later, whenever the receiver answers again.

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

    void Begin();                                        // once at start-up: storage, and the background task

    // These four are called from the application's main task.
    bool Start();                                        // false when there is nowhere to send or keep audio
    void Stop();                                         // returns at once; the task finishes the recording
    void Mark();                                         // bookmark "now"
    void Push(std::unique_ptr<AudioStreamPacket> packet);

    bool IsActive() const { return active_; }            // from Start() until the recording is safely somewhere
    bool IsStopping() const { return stopping_; }
    bool IsBusy() const { return active_ || syncing_; }  // do not sleep now
    bool IsSending() const { return connected_ && !storing_; }
    bool IsOnGadget() const { return storing_; }         // this recording is being kept on the gadget
    int Seconds() const;                                 // length recorded so far
    int Waiting();                                       // recordings kept on the gadget, not sent yet
    void SendSoon();                                     // try the receiver now, not at the next regular try

    static bool HasReceiver() { return !Setting().empty(); }

private:
    BaktraqRecorder() = default;
    enum class Outcome { kSaved, kKept, kUnconfirmed, kLost };

    void Task();
    Outcome RunRecording();
    bool SendStored();                                   // true when nothing is left on the gadget
    bool MoveToStorage();
    bool Connect(const std::string& hello);
    bool Open(const std::string& url, const std::string& hello);
    void Disconnect();
    std::string Hello(const std::string& id, uint32_t from, int frame_ms, int ended_ago) const;
    static std::string Setting();                        // "", "auto", or a ws:// / wss:// address

    static constexpr size_t kRingBytes = 1536 * 1024;    // about 10 minutes of speech
    static constexpr size_t kKeepSentBytes = 96 * 1024;  // kept for sending again when the receiver does not
                                                         // say what it holds (protocol version 1)

    // The ring holds entries [2-byte length][payload], oldest first. Length 0 is a bookmark.
    //   head_ .. send_   sent already, but the receiver has not said yet that it holds it
    //   send_ .. tail_   not sent yet
    void RingWrite(const uint8_t* data, size_t len);
    void RingRead(size_t pos, uint8_t* out, size_t len) const;
    size_t RingEntryLength(size_t pos) const;
    void RingAppend(const uint8_t* data, size_t len);
    void RingDropOldest();
    void RingDropConfirmed();
    void RingRewind();

    std::mutex mutex_;
    uint8_t* ring_ = nullptr;
    size_t capacity_ = 0;
    size_t head_ = 0;
    size_t send_ = 0;
    size_t tail_ = 0;
    size_t used_ = 0;            // head_ .. tail_
    size_t unsent_ = 0;          // send_ .. tail_
    uint32_t head_number_ = 0;   // packet number of the first packet at or after head_
    uint32_t send_number_ = 0;   // packet number of the first packet at or after send_
    uint32_t lost_unsent_ = 0;   // goes up when an entry is dropped before it was sent
    uint32_t dropped_ = 0;

    std::atomic<bool> active_{false};
    std::atomic<bool> stopping_{false};
    std::atomic<bool> connected_{false};
    std::atomic<bool> storing_{false};
    std::atomic<bool> storage_full_{false};
    std::atomic<bool> syncing_{false};
    std::atomic<bool> saved_{false};
    std::atomic<int> saved_seconds_{0};
    std::atomic<uint32_t> packets_{0};
    std::atomic<bool> send_soon_{false};
    std::atomic<bool> answered_{false};      // the receiver answered this connection's "start"
    std::atomic<bool> confirms_{false};      // this receiver says what it holds ("packets", "have")
    std::atomic<uint32_t> confirmed_{0};     // it holds every packet below this number
    std::atomic<bool> count_confirmations_{false};
    std::atomic<int64_t> confirmed_at_{0};   // when it last said so
    int frame_ms_ = 60;
    std::string id_;
    std::string last_good_;      // with "auto": the address that worked last time
    std::shared_ptr<WebSocket> websocket_;
    TaskHandle_t task_ = nullptr;
};

#endif  // BAKTRAQ_RECORDER_H
