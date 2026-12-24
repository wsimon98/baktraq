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
    };

    enum class Record { kPacket, kMark, kEnd };

    class Reader {
    public:
        // The next record; kEnd when there is no more. A packet is left in `packet`.
        Record Next(std::vector<uint8_t>& packet);

    private:
        friend class BaktraqStore;
        const esp_partition_t* partition_ = nullptr;
        std::vector<uint16_t> sectors_;
        std::vector<uint8_t> buffer_;
        size_t index_ = 0;         // which of sectors_ is in buffer_
        size_t offset_ = 0;
        bool loaded_ = false;
    };

    static BaktraqStore& GetInstance() {
        static BaktraqStore instance;
        return instance;
    }

    bool Begin();                                    // read what is on the partition; false when there is none
    bool Ready() const { return ready_; }

    // Writing: one recording at a time.
    bool Create(const std::string& id, uint32_t from, int frame_ms);
    bool AppendPacket(const uint8_t* data, size_t len);
    bool AppendMark();
    void Close();                                    // writes the end note
    bool IsWriting() const { return writing_; }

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
};

#endif  // BAKTRAQ_STORE_H
