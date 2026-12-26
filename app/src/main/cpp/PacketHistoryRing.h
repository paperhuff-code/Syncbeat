#pragma once

#include "AudioProtocol.h"

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <mutex>

namespace syncbeat {

/**
 * Fixed-size 100-packet (500 ms @ 5 ms/pkt) retransmission ring for Host NACK recovery.
 *
 * Accessed only by the Host producer thread and Host UDP NACK listener thread
 * (never from the Oboe real-time audio callback).
 */
class PacketHistoryRing {
public:
    static constexpr size_t kCapacityPackets = 100; // 500 ms @ 5 ms per packet

    void clear() {
        std::lock_guard<std::mutex> lock(mutex_);
        for (auto& slot : slots_) {
            slot.valid = false;
            slot.sessionId = 0;
            slot.seq = 0;
            slot.len = 0;
        }
    }

    void store(uint32_t sessionId, uint32_t seq, const uint8_t* packetBytes, size_t len) {
        if (packetBytes == nullptr || len == 0 || len > kAudioPacketBytes) return;
        std::lock_guard<std::mutex> lock(mutex_);
        Slot& slot = slots_[seq % kCapacityPackets];
        slot.valid = true;
        slot.sessionId = sessionId;
        slot.seq = seq;
        slot.len = len;
        std::memcpy(slot.data.data(), packetBytes, len);
    }

    bool copyForRetransmit(
        uint32_t sessionId,
        uint32_t seq,
        uint8_t* outBuf,
        size_t outCap,
        size_t& outLen) const {
        if (outBuf == nullptr) return false;
        std::lock_guard<std::mutex> lock(mutex_);
        const Slot& slot = slots_[seq % kCapacityPackets];
        if (!slot.valid || slot.sessionId != sessionId || slot.seq != seq) {
            return false;
        }
        if (outCap < slot.len) return false;
        std::memcpy(outBuf, slot.data.data(), slot.len);
        setPacketFlags(outBuf, slot.len, kPktFlagRetransmit);
        outLen = slot.len;
        return true;
    }

private:
    struct Slot {
        bool valid = false;
        uint32_t sessionId = 0;
        uint32_t seq = 0;
        size_t len = 0;
        std::array<uint8_t, kAudioPacketBytes> data{};
    };

    mutable std::mutex mutex_;
    std::array<Slot, kCapacityPackets> slots_{};
};

} // namespace syncbeat
