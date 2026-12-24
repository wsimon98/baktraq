#include "baktraq_store.h"

#include <algorithm>
#include <cstring>

#include <esp_attr.h>
#include <esp_log.h>
#include <esp_random.h>
#include <esp_rtc_time.h>
#include <esp_timer.h>

#define TAG "BaktraqStore"

namespace {
constexpr size_t kSector = 4096;
constexpr size_t kHeader = 16;
constexpr uint32_t kMagic = 0x31534B42;          // "BKS1"
constexpr uint16_t kEndOfData = 0xFFFF;          // erased flash: nothing written here yet
constexpr uint16_t kNote = 0x8000;               // set on a record that is not audio
constexpr size_t kMaxPacket = 4000;
constexpr size_t kIdLength = 32;
// The first note of a stored recording: 'I', the id, the first packet's number, the frame length, and two
// bytes for loops. The last one is written as 0xFF and cleared later, which flash allows without erasing.
constexpr size_t kInfoNote = 1 + kIdLength + 4 + 2;
constexpr size_t kInfoNoteLoop = kInfoNote + 2;
constexpr size_t kInfoLoopAt = kInfoNote;        // 1 = a stretch of a loop
constexpr size_t kInfoKeepAt = kInfoNote + 1;    // 0xFF = may make room, 0x00 = keep

struct SectorHeader {
    uint32_t magic;
    uint32_t serial;
    uint32_t seq;
    uint32_t check;
};
static_assert(sizeof(SectorHeader) == kHeader, "sector header size");

uint32_t CheckOf(uint32_t serial, uint32_t seq) { return kMagic ^ serial ^ (seq * 0x9E3779B1u) ^ 0x5A5A5A5Au; }

// These survive deep sleep and restarts, but not losing power. Together they answer "how long ago", as long as
// the gadget has had power the whole time.
RTC_NOINIT_ATTR uint32_t s_power_token;
RTC_NOINIT_ATTR uint32_t s_power_token_check;

uint32_t PowerToken() {
    if (s_power_token == 0 || s_power_token_check != ~s_power_token) {
        s_power_token = esp_random() | 1u;
        s_power_token_check = ~s_power_token;
    }
    return s_power_token;
}

uint32_t PoweredSeconds() { return static_cast<uint32_t>(esp_rtc_get_time_us() / 1000000ULL); }

void Put32(uint8_t* at, uint32_t value) { memcpy(at, &value, 4); }
uint32_t Get32(const uint8_t* at) {
    uint32_t value;
    memcpy(&value, at, 4);
    return value;
}
}  // namespace

bool BaktraqStore::Begin() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (ready_) {
        return true;
    }
    partition_ = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, static_cast<esp_partition_subtype_t>(0x40), "store");
    if (partition_ == nullptr || partition_->size < 8 * kSector || partition_->size / kSector > 60000) {
        ESP_LOGW(TAG, "No storage partition: recordings cannot be kept on the gadget");
        partition_ = nullptr;
        return false;
    }
    PowerToken();
    size_t count = partition_->size / kSector;
    slots_.assign(count, Slot{});
    std::vector<uint8_t> buffer(kSector);
    uint32_t top = 0;
    for (size_t i = 0; i < count; i++) {
        if (esp_partition_read(partition_, i * kSector, buffer.data(), kSector) != ESP_OK) {
            continue;   // stays dirty; Tidy erases it
        }
        SectorHeader header;
        memcpy(&header, buffer.data(), kHeader);
        if (header.magic == kMagic && header.check == CheckOf(header.serial, header.seq) && header.seq < 0xFFFF) {
            slots_[i] = Slot{kUsed, static_cast<uint16_t>(header.seq), header.serial};
            top = std::max(top, header.serial);
            continue;
        }
        bool blank = true;
        for (size_t j = 0; j < kSector; j++) {
            if (buffer[j] != 0xFF) {
                blank = false;
                break;
            }
        }
        slots_[i].state = blank ? kClean : kDirty;
    }
    next_serial_ = top + 1;
    // A recording without its first sector was being deleted when the power went: finish the job.
    for (size_t i = 0; i < count; i++) {
        if (slots_[i].state != kUsed) {
            continue;
        }
        bool has_first = false;
        for (size_t j = 0; j < count && !has_first; j++) {
            has_first = slots_[j].state == kUsed && slots_[j].serial == slots_[i].serial && slots_[j].seq == 0;
        }
        if (!has_first) {
            uint32_t orphan = slots_[i].serial;
            for (auto& slot : slots_) {
                if (slot.state == kUsed && slot.serial == orphan) {
                    slot.state = kDirty;
                }
            }
        }
    }
    ready_ = true;
    size_t clean = 0, dirty = 0;
    for (const auto& slot : slots_) {
        clean += slot.state == kClean;
        dirty += slot.state == kDirty;
    }
    ESP_LOGI(TAG, "Storage: %u sectors, %u free, %u to erase", static_cast<unsigned>(count), static_cast<unsigned>(clean),
             static_cast<unsigned>(dirty));
    return true;
}

bool BaktraqStore::TakeSector(uint32_t serial, uint16_t seq) {
    for (size_t n = 0; n < slots_.size(); n++) {
        size_t i = (search_from_ + n) % slots_.size();
        if (slots_[i].state != kClean) {
            continue;
        }
        SectorHeader header{kMagic, serial, seq, CheckOf(serial, seq)};
        if (esp_partition_write(partition_, i * kSector, &header, kHeader) != ESP_OK) {
            slots_[i].state = kDirty;
            continue;
        }
        slots_[i] = Slot{kUsed, seq, serial};
        write_sector_ = static_cast<int>(i);
        write_offset_ = kHeader;
        write_seq_ = seq;
        search_from_ = i + 1;
        return true;
    }
    return false;   // full
}

bool BaktraqStore::Append(uint16_t header, const uint8_t* body, size_t len) {
    if (!writing_ || write_sector_ < 0) {
        return false;
    }
    if (write_offset_ + 2 + len > kSector) {
        if (write_seq_ >= 0xFFFE || !TakeSector(write_serial_, write_seq_ + 1)) {
            return false;
        }
    }
    // The length first, then the audio: after a power cut the reader finds either nothing or a whole slot.
    const uint8_t head[2] = {static_cast<uint8_t>(header & 0xFF), static_cast<uint8_t>(header >> 8)};
    size_t at = write_sector_ * kSector + write_offset_;
    write_offset_ += 2 + len;   // the slot is used up even if a write fails half-way
    if (esp_partition_write(partition_, at, head, 2) != ESP_OK) {
        return false;
    }
    return len == 0 || esp_partition_write(partition_, at + 2, body, len) == ESP_OK;
}

bool BaktraqStore::Create(const std::string& id, uint32_t from, int frame_ms, bool loop) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!ready_ || writing_ || id.empty() || id.size() > kIdLength) {
        return false;
    }
    uint32_t serial = next_serial_;
    if (!TakeSector(serial, 0)) {
        return false;
    }
    next_serial_++;
    writing_ = true;
    write_serial_ = serial;
    uint8_t note[kInfoNoteLoop] = {0};
    note[0] = 'I';
    memcpy(note + 1, id.data(), id.size());
    Put32(note + 1 + kIdLength, from);
    note[1 + kIdLength + 4] = frame_ms & 0xFF;
    note[1 + kIdLength + 5] = (frame_ms >> 8) & 0xFF;
    note[kInfoLoopAt] = loop ? 1 : 0;
    note[kInfoKeepAt] = 0xFF;
    if (!Append(kNote | sizeof(note), note, sizeof(note))) {
        writing_ = false;
        return false;
    }
    return true;
}

bool BaktraqStore::AppendPacket(const uint8_t* data, size_t len) {
    if (len == 0 || len > kMaxPacket) {
        return true;   // not audio we can keep; not a reason to stop
    }
    std::lock_guard<std::mutex> lock(mutex_);
    return Append(static_cast<uint16_t>(len), data, len);
}

bool BaktraqStore::AppendMark(uint8_t kind) {
    std::lock_guard<std::mutex> lock(mutex_);
    uint8_t note[2] = {'M', kind};
    return Append(kNote | sizeof(note), note, sizeof(note));
}

void BaktraqStore::Close() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!writing_) {
        return;
    }
    uint8_t note[9];
    note[0] = 'E';
    Put32(note + 1, PowerToken());
    Put32(note + 5, PoweredSeconds());
    Append(kNote | sizeof(note), note, sizeof(note));   // if it does not fit, the recording just has no end note
    writing_ = false;
    write_sector_ = -1;
}

std::vector<uint16_t> BaktraqStore::SectorsOf(uint32_t serial) {
    std::vector<std::pair<uint16_t, uint16_t>> found;   // (seq, sector)
    for (size_t i = 0; i < slots_.size(); i++) {
        if (slots_[i].state == kUsed && slots_[i].serial == serial) {
            found.emplace_back(slots_[i].seq, static_cast<uint16_t>(i));
        }
    }
    std::sort(found.begin(), found.end());
    std::vector<uint16_t> sectors;
    for (size_t n = 0; n < found.size() && found[n].first == n; n++) {   // stop at a gap in the run
        sectors.push_back(found[n].second);
    }
    return sectors;
}

BaktraqStore::Record BaktraqStore::Reader::Next(std::vector<uint8_t>& packet) {
    while (index_ < sectors_.size()) {
        if (!loaded_) {
            buffer_.resize(kSector);
            if (esp_partition_read(partition_, sectors_[index_] * kSector, buffer_.data(), kSector) != ESP_OK) {
                return Record::kEnd;
            }
            loaded_ = true;
            offset_ = kHeader;
        }
        if (offset_ + 2 > kSector) {
            index_++;
            loaded_ = false;
            continue;
        }
        uint16_t header = buffer_[offset_] | (buffer_[offset_ + 1] << 8);
        if (header == kEndOfData) {
            index_++;
            loaded_ = false;
            continue;
        }
        size_t len = header & 0x7FFF;
        if (offset_ + 2 + len > kSector) {   // damaged: skip the rest of this sector
            index_++;
            loaded_ = false;
            continue;
        }
        const uint8_t* body = buffer_.data() + offset_ + 2;
        offset_ += 2 + len;
        if (header & kNote) {
            if (len >= 1 && body[0] == 'M') {
                mark_ = len >= 2 ? body[1] : 0;
                return Record::kMark;
            }
            continue;   // the other notes are not for the receiver
        }
        if (len == 0) {
            continue;
        }
        packet.assign(body, body + len);
        return Record::kPacket;
    }
    return Record::kEnd;
}

bool BaktraqStore::ReadInfo(uint32_t serial, Info& info) {
    auto sectors = SectorsOf(serial);
    if (sectors.empty()) {
        return false;
    }
    std::vector<uint8_t> buffer(kSector);
    if (esp_partition_read(partition_, sectors.front() * kSector, buffer.data(), kSector) != ESP_OK) {
        return false;
    }
    uint16_t header = buffer[kHeader] | (buffer[kHeader + 1] << 8);
    const uint8_t* body = buffer.data() + kHeader + 2;
    if ((header != (kNote | kInfoNote) && header != (kNote | kInfoNoteLoop)) || body[0] != 'I') {
        return false;
    }
    if (header == (kNote | kInfoNoteLoop)) {
        info.loop = body[kInfoLoopAt] == 1;
        info.keep = body[kInfoKeepAt] != 0xFF;
    }
    info.serial = serial;
    info.id.assign(reinterpret_cast<const char*>(body + 1), strnlen(reinterpret_cast<const char*>(body + 1), kIdLength));
    info.from = Get32(body + 1 + kIdLength);
    info.frame_ms = body[1 + kIdLength + 4] | (body[1 + kIdLength + 5] << 8);
    info.sectors = sectors.size();
    // The end note, when there is one, is the last record of the last sector.
    if (sectors.size() > 1 && esp_partition_read(partition_, sectors.back() * kSector, buffer.data(), kSector) != ESP_OK) {
        return true;
    }
    size_t offset = kHeader;
    while (offset + 2 <= kSector) {
        header = buffer[offset] | (buffer[offset + 1] << 8);
        size_t len = header & 0x7FFF;
        if (header == kEndOfData || offset + 2 + len > kSector) {
            break;
        }
        body = buffer.data() + offset + 2;
        if ((header & kNote) && len == 9 && body[0] == 'E') {
            info.ended = true;
            uint32_t now = PoweredSeconds();
            uint32_t then = Get32(body + 5);
            info.age_known = Get32(body + 1) == PowerToken() && now >= then;
            info.ended_ago = info.age_known ? now - then : 0;
        }
        offset += 2 + len;
    }
    return true;
}

std::vector<BaktraqStore::Info> BaktraqStore::List() {
    std::vector<Info> list;
    if (!ready_) {
        return list;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<uint32_t> serials;
    for (const auto& slot : slots_) {
        if (slot.state == kUsed && slot.seq == 0 && !(writing_ && slot.serial == write_serial_)) {
            serials.push_back(slot.serial);
        }
    }
    std::sort(serials.begin(), serials.end());
    for (uint32_t serial : serials) {
        Info info;
        if (ReadInfo(serial, info)) {
            list.push_back(info);
        } else {
            for (auto& slot : slots_) {   // unreadable: let Tidy take it away
                if (slot.state == kUsed && slot.serial == serial) {
                    slot.state = kDirty;
                }
            }
        }
    }
    return list;
}

int BaktraqStore::Waiting() {
    if (!ready_) {
        return 0;   // also while Begin() is still reading the partition, which takes a moment
    }
    std::lock_guard<std::mutex> lock(mutex_);
    int count = 0;
    for (const auto& slot : slots_) {
        count += slot.state == kUsed && slot.seq == 0 && !(writing_ && slot.serial == write_serial_);
    }
    return count;
}

std::unique_ptr<BaktraqStore::Reader> BaktraqStore::Open(uint32_t serial) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto reader = std::make_unique<Reader>();
    reader->partition_ = partition_;
    reader->sectors_ = SectorsOf(serial);
    return reader;
}

void BaktraqStore::Delete(uint32_t serial) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!ready_ || (writing_ && serial == write_serial_)) {
        return;
    }
    // Zeroing a header needs no erase. The first sector goes first: once it is gone the recording is gone,
    // and whatever is left of it is cleaned up at the next start.
    const uint8_t zeros[kHeader] = {0};
    for (int pass = 0; pass < 2; pass++) {
        for (size_t i = 0; i < slots_.size(); i++) {
            auto& slot = slots_[i];
            if (slot.state == kUsed && slot.serial == serial && (slot.seq == 0) == (pass == 0)) {
                esp_partition_write(partition_, i * kSector, zeros, kHeader);
                slot.state = kDirty;
            }
        }
    }
}

void BaktraqStore::DeleteAll() {
    std::vector<uint32_t> serials;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        for (const auto& slot : slots_) {
            if (slot.state == kUsed && slot.seq == 0) {
                serials.push_back(slot.serial);
            }
        }
    }
    for (uint32_t serial : serials) {
        Delete(serial);
    }
}

void BaktraqStore::Keep(uint32_t serial) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!ready_ || serial == 0) {
        return;
    }
    for (size_t i = 0; i < slots_.size(); i++) {
        if (slots_[i].state == kUsed && slots_[i].serial == serial && slots_[i].seq == 0) {
            const uint8_t keep = 0x00;
            esp_partition_write(partition_, i * kSector + kHeader + 2 + kInfoKeepAt, &keep, 1);
            return;
        }
    }
}

size_t BaktraqStore::CleanSectors() {
    if (!ready_) {
        return 0;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    size_t clean = 0;
    for (const auto& slot : slots_) {
        clean += slot.state == kClean;
    }
    return clean;
}

bool BaktraqStore::EraseOneLocked() {
    for (size_t i = 0; i < slots_.size(); i++) {
        if (slots_[i].state != kDirty) {
            continue;
        }
        int64_t before = esp_timer_get_time();
        if (esp_partition_erase_range(partition_, i * kSector, kSector) == ESP_OK) {
            slots_[i].state = kClean;
        }
        longest_erase_ms_ = std::max(longest_erase_ms_, static_cast<int>((esp_timer_get_time() - before) / 1000));
        return true;
    }
    return false;
}

// Called again and again while a loop is being kept on the gadget. Each call does at most one erase, so the
// microphone is never kept waiting for long.
bool BaktraqStore::MakeRoomForLoop(int reserve) {
    uint32_t oldest = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!ready_) {
            return false;
        }
        size_t clean = 0;
        for (const auto& slot : slots_) {
            clean += slot.state == kClean;
        }
        if (clean >= static_cast<size_t>(reserve)) {
            return true;
        }
        if (EraseOneLocked()) {
            return true;
        }
        // Nothing left to erase: the oldest loop stretch that nobody asked to keep goes.
        std::vector<uint32_t> serials;
        for (const auto& slot : slots_) {
            if (slot.state == kUsed && slot.seq == 0 && !(writing_ && slot.serial == write_serial_)) {
                serials.push_back(slot.serial);
            }
        }
        std::sort(serials.begin(), serials.end());
        for (uint32_t serial : serials) {
            Info info;
            if (serial != held_serial_ && ReadInfo(serial, info) && info.loop && !info.keep) {
                oldest = serial;
                break;
            }
        }
    }
    if (oldest == 0) {
        return false;
    }
    ESP_LOGI(TAG, "Loop: the oldest stretch makes room");
    Delete(oldest);
    return true;
}

bool BaktraqStore::Tidy(int max_sectors) {
    bool more = false;
    for (size_t i = 0; i < slots_.size(); i++) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!ready_ || writing_) {
            return false;
        }
        if (slots_[i].state != kDirty) {
            continue;
        }
        if (max_sectors <= 0) {
            more = true;
            break;
        }
        if (esp_partition_erase_range(partition_, i * kSector, kSector) == ESP_OK) {
            slots_[i].state = kClean;
        }
        max_sectors--;
    }
    return more;
}

size_t BaktraqStore::FreeBytes() {
    if (!ready_) {
        return 0;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    size_t clean = 0;
    for (const auto& slot : slots_) {
        clean += slot.state == kClean;
    }
    return clean * (kSector - kHeader);
}
