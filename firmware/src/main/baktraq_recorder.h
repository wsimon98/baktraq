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
    bool Start(bool loop = false);                       // false when there is nowhere to send or keep audio
    void Stop();                                         // returns at once; the task finishes the recording
    void Mark(uint8_t kind = 0);                         // "now": a bookmark, or in a loop one of BaktraqStore::kMark...
    void Push(std::unique_ptr<AudioStreamPacket> packet);
    bool Replay();                                       // play the last half minute that was recorded; false when there is none
    void StopReplay();
    bool IsReplaying() const { return replaying_; }

    bool IsActive() const { return active_; }            // from Start() until the recording is safely somewhere
    bool IsStopping() const { return stopping_; }
    bool IsBusy() const { return active_ || syncing_; }  // do not sleep now
    bool IsSending() const { return connected_ && !storing_; }
    bool IsOnGadget() const { return storing_; }         // this recording is being kept on the gadget
    bool IsLoop() const { return loop_; }                // it is a loop: no end until it is switched off
    int KeepMinutes() const { return keep_minutes_; }    // what "keep" keeps, as the receiver last said
    int SecondsSinceReceiver() const;                    // since a receiver last answered; -1 when none has
    int Seconds() const;                                 // length recorded so far
    int Waiting();                                       // recordings kept on the gadget, not sent yet
    void SendSoon();                                     // try the receiver now, not at the next regular try
    void LookForReceiver();                              // the same, and with nothing to send just ask whether it is there

    static bool HasReceiver() { return !Setting().empty(); }

private:
    BaktraqRecorder() = default;
    enum class Outcome { kSaved, kKept, kUnconfirmed, kLost };

    void Task();
    Outcome RunRecording();
    bool SendStored(bool during_loop = false);           // true when nothing is left on the gadget
    bool MoveToStorage();
    void LoopOnGadget(int64_t now);                      // room, stretches, and looking for the receiver
    void StoreMark(uint8_t kind);                        // with mutex_ held
    void NewStretch(uint32_t serial);
    void ReplayAdd(const uint8_t* data, size_t len);     // with mutex_ held
    bool Connect(const std::string& hello);
    bool Open(const std::string& url, const std::string& hello);
    void Disconnect();
    std::string Hello(const std::string& id, uint32_t from, int frame_ms, int ended_ago, bool loop, bool more = false) const;
    static std::string Setting();                        // "", "auto", or a ws:// / wss:// address

    static constexpr size_t kRingBytes = 1536 * 1024;    // about 10 minutes of speech
    static constexpr size_t kKeepSentBytes = 96 * 1024;  // kept for sending again when the receiver does not
                                                         // say what it holds (protocol version 1)

    // The ring holds entries [2-byte length][payload], oldest first. Length 0 is a mark, and so are the
    // lengths from kRingMark up (kRingMark + kind).
    //   head_ .. send_   sent already, but the receiver has not said yet that it holds it
    //   send_ .. tail_   not sent yet
    void RingWrite(const uint8_t* data, size_t len);
    void RingRead(size_t pos, uint8_t* out, size_t len) const;
    size_t RingEntryLength(size_t pos) const;            // the bytes after the header
    uint16_t RingEntryHeader(size_t pos) const;
    void RingAppend(const uint8_t* data, size_t len, uint8_t mark = 0);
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

    static constexpr uint16_t kRingMark = 0xFFF0;
    static constexpr size_t kReplayBytes = 192 * 1024;
    static constexpr int kReplayMs = 30000;
    static constexpr int kStretchPackets = 5000;         // a loop is kept on the gadget in stretches of 5 minutes
    static constexpr int kLoopReserve = 8;               // clean sectors a loop keeps ahead of itself
    static constexpr size_t kStretchesKept = 8;

    // The last half minute, for playing back. Entries [2-byte length][payload] in a ring of its own.
    uint8_t* replay_ = nullptr;
    size_t replay_head_ = 0;
    size_t replay_used_ = 0;
    int replay_count_ = 0;
    std::atomic<bool> replaying_{false};
    std::atomic<bool> replay_stop_{false};

    // Loop.
    std::atomic<bool> loop_{false};
    std::atomic<bool> inside_{false};                    // a recording inside the loop is running
    std::atomic<int> keep_minutes_{5};
    std::atomic<int64_t> receiver_at_{0};                // when a receiver last answered
    std::vector<uint32_t> stretches_;                    // this loop's newest stretches on the gadget, oldest first
    uint32_t stretch_from_ = 0;                          // number of the first packet in the stretch being written
    int64_t next_look_ = 0;
    int64_t look_every_ = 0;
    bool back_to_live_ = false;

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
    std::atomic<bool> look_{false};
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
