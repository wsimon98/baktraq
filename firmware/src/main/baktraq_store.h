#ifndef BAKTRAQ_STORE_H
#define BAKTRAQ_STORE_H

// Recordings kept on the gadget's own flash while no receiver can be reached.
//
// A raw partition named "store" is cut into 4 KB sectors. A sector belongs to one stored recording and holds a
// run of records: Opus packets, bookmarks, and two notes (what the recording is, and when it ended). Packets are
// written the moment they arrive, so a power cut loses at most the packet being written.
//
// Erasing a sector stalls the whole chip for tens of milliseconds, which a recording in progress would hear.
// So recordings only ever take sectors that are already erased, and Tidy() does the erasing while idle.
//
// A loop (recording without an end) is kept as a row of stretches of a few minutes each. When the storage runs
// out, the oldest stretch that nobody asked to keep makes room for the newest: MakeRoomForLoop(). That one does
// erase while recording, one sector at a time.

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <esp_partition.h>

class BaktraqStore {
public:
    struct Info {
        uint32_t serial = 0;       // order of creation; lower is older
        std::string id;            // the recording's id, as the receiver knows it
        uint32_t from = 0;         // number of the first packet stored here
        int frame_ms = 60;
        bool ended = false;        // the end note was written (false after a power cut)
        bool age_known = false;    // the gadget has had power ever since, so it knows how long ago that was
        uint32_t ended_ago = 0;    // seconds
        uint32_t sectors = 0;
        bool loop = false;         // a stretch of a loop
        bool keep = false;         // a loop stretch that must not make room for newer audio
    };

    enum class Record { kPacket, kMark, kEnd };
    // What a mark means. In a recording every mark is a bookmark. In a loop: keep what led up to here, a
    // recording inside the loop begins or ends, or a bookmark inside such a recording.
    enum : uint8_t { kMarkPlain = 0, kMarkBegin = 1, kMarkEnd = 2, kMarkBookmark = 3 };

    class Reader {
    public:
        // The next record; kEnd when there is no more. A packet is left in `packet`.
        Record Next(std::vector<uint8_t>& packet);
        uint8_t mark() const { return mark_; }      // after Next() returned kMark: which kind

    private:
        friend class BaktraqStore;
        const esp_partition_t* partition_ = nullptr;
        std::vector<uint16_t> sectors_;
        std::vector<uint8_t> buffer_;
        size_t index_ = 0;         // which of sectors_ is in buffer_
        size_t offset_ = 0;
        bool loaded_ = false;
        uint8_t mark_ = 0;
    };

    static BaktraqStore& GetInstance() {
        static BaktraqStore instance;
        return instance;
    }

    bool Begin();                                    // read what is on the partition; false when there is none
    bool Ready() const { return ready_; }

    // Writing: one recording at a time.
    bool Create(const std::string& id, uint32_t from, int frame_ms, bool loop = false);
    bool AppendPacket(const uint8_t* data, size_t len);
    bool AppendMark(uint8_t kind = kMarkPlain);
    void Close();                                    // writes the end note
    bool IsWriting() const { return writing_; }
    uint32_t WritingSerial() const { return writing_ ? write_serial_ : 0; }

    // Loops.
    void Keep(uint32_t serial);                      // this loop stretch stays until it has been sent
    void Hold(uint32_t serial) { held_serial_ = serial; }   // being sent right now: not to make room (0 = none)
    bool MakeRoomForLoop(int reserve);               // false when nothing more can be given up
    size_t CleanSectors();
    int LongestEraseMs() const { return longest_erase_ms_; }

    // Reading and removing what is stored.
    std::vector<Info> List();                        // oldest first; not the one being written
    std::unique_ptr<Reader> Open(uint32_t serial);
    void Delete(uint32_t serial);
    void DeleteAll();

    bool Tidy(int max_sectors);                      // erase used-up sectors; true while more are left. Never while recording.
    size_t FreeBytes();
    size_t TotalBytes() const { return slots_.size() * 4096; }
    int Waiting();                                   // stored recordings not being written

private:
    BaktraqStore() = default;
    enum : uint8_t { kClean = 0, kDirty = 1, kUsed = 2 };
    struct Slot {
        uint8_t state = kDirty;
        uint16_t seq = 0;
        uint32_t serial = 0;
    };

    bool TakeSector(uint32_t serial, uint16_t seq);  // a clean sector becomes the current one
    bool Append(uint16_t header, const uint8_t* body, size_t len);
    std::vector<uint16_t> SectorsOf(uint32_t serial);
    bool ReadInfo(uint32_t serial, Info& info);
    bool EraseOneLocked();

    std::mutex mutex_;
    const esp_partition_t* partition_ = nullptr;
    std::vector<Slot> slots_;
    bool ready_ = false;
    bool writing_ = false;
    uint32_t next_serial_ = 1;
    uint32_t write_serial_ = 0;
    uint16_t write_seq_ = 0;
    int write_sector_ = -1;
    size_t write_offset_ = 0;
    size_t search_from_ = 0;
    int longest_erase_ms_ = 0;
    std::atomic<uint32_t> held_serial_{0};
};

#endif  // BAKTRAQ_STORE_H
