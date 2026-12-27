#pragma once

#include "AudioProtocol.h"

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace syncbeat {

/**
 * Sequence-indexed reorder & NACK jitter buffer running strictly on the Client
 * UDP receiver thread (zero lock contention with Oboe's onAudioReady callback).
 *
 * - Steady-state in-order packets emit immediately into SpscRingBuffer (0 ms added delay).
 * - Gaps trigger immediate NACK requests, retry at 25 ms spacing (max 3 attempts),
 *   and expire cleanly after 90 ms to 240 zero frames so the 180 ms downstream
 *   playout controller does not underrun.
 */
class JitterBuffer {
public:
    static constexpr size_t kWindowPackets = 48; // 240 ms @ 5 ms/packet
    static constexpr uint64_t kMaxGapWaitNs = 90000000ULL;       // 90 ms
    static constexpr uint64_t kNackRetryIntervalNs = 25000000ULL; // 25 ms
    static constexpr uint8_t kMaxNackAttempts = 3;
    static constexpr int32_t kResetJumpThreshold = static_cast<int32_t>(kWindowPackets * 4);

    struct Stats {
        int64_t packetsReceived = 0;
        int64_t packetsMissingDetected = 0;
        int64_t packetsRecoveredNack = 0;
        int64_t packetsUnrecoveredDropped = 0;
        int64_t nackRequestsSent = 0;
        int64_t outOfOrderPackets = 0;
        int64_t duplicatePackets = 0;
        int64_t latePackets = 0;
        int64_t heldPackets = 0;
    };

    static constexpr uint64_t kChunkDurationNs = 5000000ULL; // 5 ms

    void reset(uint32_t expectedSessionId) {
        expectedSessionId_ = expectedSessionId;
        anchored_ = false;
        nextEmitSeq_ = 0;
        lastEmittedHostPlayNs_ = 0;
        for (auto& slot : slots_) {
            clearSlot(slot);
        }
        stats_ = Stats{};
        zeroChunk_.fill(0);
    }

    uint32_t expectedSessionId() const {
        return expectedSessionId_;
    }

    const Stats& stats() const {
        return stats_;
    }

    void recordNackBatchSent() {
        stats_.nackRequestsSent += 1;
    }

    bool hasPendingGap() const {
        if (!anchored_) return false;
        return slots_[nextEmitSeq_ % kWindowPackets].state == SlotState::Missing;
    }

    size_t heldPacketCount() const {
        return static_cast<size_t>(std::max<int64_t>(0, stats_.heldPackets));
    }

    template <typename EmitFn>
    void onPacket(
        const PacketHeader& hdr,
        const int16_t* stereoSamples,
        uint64_t nowNs,
        EmitFn&& emit,
        std::vector<uint32_t>& outNackSeqs) {
        if (stereoSamples == nullptr || hdr.frameCount != kAudioFrameCount) return;
        if (expectedSessionId_ != 0 && hdr.sessionId != expectedSessionId_) return;

        if (!anchored_) {
            anchored_ = true;
            nextEmitSeq_ = hdr.seq;
            stats_.packetsReceived += 1;
            lastEmittedHostPlayNs_ = hdr.hostPlayMonoNs;
            emit(stereoSamples, static_cast<int32_t>(kAudioFrameCount), hdr.hostPlayMonoNs);
            nextEmitSeq_ += 1;
            recomputeHeldPackets();
            return;
        }

        const int32_t diff = seqDiff(hdr.seq, nextEmitSeq_);
        if (diff < 0) {
            stats_.latePackets += 1;
            return;
        }

        // Massive forward discontinuity (e.g. prolonged stall): resync without dumping huge silence.
        if (diff >= kResetJumpThreshold) {
            const int32_t skipped = countOpenMissingOrSkipped(diff);
            stats_.packetsUnrecoveredDropped += skipped;
            clearAllSlots();
            nextEmitSeq_ = hdr.seq;
            stats_.packetsReceived += 1;
            lastEmittedHostPlayNs_ = hdr.hostPlayMonoNs;
            emit(stereoSamples, static_cast<int32_t>(kAudioFrameCount), hdr.hostPlayMonoNs);
            nextEmitSeq_ += 1;
            recomputeHeldPackets();
            return;
        }

        // Advance window if the arriving packet falls beyond our reorder ring.
        if (diff >= static_cast<int32_t>(kWindowPackets)) {
            const uint32_t targetBase = hdr.seq - static_cast<uint32_t>(kWindowPackets - 1);
            advanceTo(targetBase, emit);
        }

        // Mark any newly observed intervening sequence slots as Missing and queue immediate NACK.
        const uint32_t highestSeenBefore = highestOccupiedSeq();
        const bool hadHigher = hasAnyOccupied();
        for (uint32_t s = nextEmitSeq_; seqDiff(s, hdr.seq) < 0; ++s) {
            Slot& gapSlot = slots_[s % kWindowPackets];
            if (gapSlot.state == SlotState::Empty) {
                gapSlot.state = SlotState::Missing;
                gapSlot.seq = s;
                gapSlot.firstMissingNs = nowNs;
                gapSlot.lastNackNs = nowNs;
                gapSlot.nackAttempts = 1;
                stats_.packetsMissingDetected += 1;
                if (outNackSeqs.size() < kMaxNackSeqs) {
                    outNackSeqs.push_back(s);
                }
            }
        }

        Slot& slot = slots_[hdr.seq % kWindowPackets];
        const bool wasMissing = (slot.state == SlotState::Missing && slot.seq == hdr.seq);
        if (slot.state == SlotState::Occupied && slot.seq == hdr.seq) {
            stats_.duplicatePackets += 1;
            return;
        }

        stats_.packetsReceived += 1;
        if ((hdr.flags & kPktFlagRetransmit) != 0 && wasMissing) {
            stats_.packetsRecoveredNack += 1;
        } else if (wasMissing || (hadHigher && seqDiff(hdr.seq, highestSeenBefore) < 0)) {
            stats_.outOfOrderPackets += 1;
        }

        slot.state = SlotState::Occupied;
        slot.seq = hdr.seq;
        slot.hostPlayMonoNs = hdr.hostPlayMonoNs;
        slot.firstMissingNs = 0;
        slot.lastNackNs = 0;
        slot.nackAttempts = 0;
        std::memcpy(slot.samples.data(), stereoSamples, kAudioPayloadBytes);

        drainReady(emit);
        recomputeHeldPackets();
    }

    template <typename EmitFn>
    void tick(uint64_t nowNs, EmitFn&& emit, std::vector<uint32_t>& outNackSeqs) {
        if (!anchored_) return;

        // First expire any missing slots at the head that exceeded kMaxGapWaitNs.
        while (true) {
            Slot& head = slots_[nextEmitSeq_ % kWindowPackets];
            if (head.state == SlotState::Missing && head.seq == nextEmitSeq_) {
                if (nowNs >= head.firstMissingNs && (nowNs - head.firstMissingNs) >= kMaxGapWaitNs) {
                    clearSlot(head);
                    stats_.packetsUnrecoveredDropped += 1;
                    const uint64_t estPlayNs = lastEmittedHostPlayNs_ > 0
                        ? (lastEmittedHostPlayNs_ + kChunkDurationNs)
                        : 0ULL;
                    lastEmittedHostPlayNs_ = estPlayNs;
                    emit(zeroChunk_.data(), static_cast<int32_t>(kAudioFrameCount), estPlayNs);
                    nextEmitSeq_ += 1;
                    drainReady(emit);
                    continue;
                }
            }
            break;
        }

        // Queue bounded NACK retries for remaining missing slots.
        for (size_t i = 0; i < kWindowPackets; ++i) {
            const uint32_t s = nextEmitSeq_ + static_cast<uint32_t>(i);
            Slot& slot = slots_[s % kWindowPackets];
            if (slot.state == SlotState::Missing && slot.seq == s) {
                if (slot.nackAttempts < kMaxNackAttempts &&
                    nowNs >= slot.lastNackNs &&
                    (nowNs - slot.lastNackNs) >= kNackRetryIntervalNs) {
                    if (outNackSeqs.size() < kMaxNackSeqs) {
                        slot.nackAttempts += 1;
                        slot.lastNackNs = nowNs;
                        outNackSeqs.push_back(s);
                    }
                }
            }
        }

        recomputeHeldPackets();
    }

private:
    enum class SlotState : uint8_t {
        Empty = 0,
        Missing = 1,
        Occupied = 2,
    };

    struct Slot {
        SlotState state = SlotState::Empty;
        uint32_t seq = 0;
        uint64_t hostPlayMonoNs = 0;
        uint64_t firstMissingNs = 0;
        uint64_t lastNackNs = 0;
        uint8_t nackAttempts = 0;
        std::array<int16_t, static_cast<size_t>(kAudioFrameCount) * kAudioChannels> samples{};
    };

    static void clearSlot(Slot& slot) {
        slot.state = SlotState::Empty;
        slot.seq = 0;
        slot.hostPlayMonoNs = 0;
        slot.firstMissingNs = 0;
        slot.lastNackNs = 0;
        slot.nackAttempts = 0;
    }

    void clearAllSlots() {
        for (auto& slot : slots_) {
            clearSlot(slot);
        }
    }

    bool hasAnyOccupied() const {
        for (const auto& slot : slots_) {
            if (slot.state == SlotState::Occupied) return true;
        }
        return false;
    }

    uint32_t highestOccupiedSeq() const {
        bool found = false;
        uint32_t best = nextEmitSeq_;
        for (const auto& slot : slots_) {
            if (slot.state == SlotState::Occupied) {
                if (!found || seqDiff(slot.seq, best) > 0) {
                    best = slot.seq;
                    found = true;
                }
            }
        }
        return best;
    }

    int32_t countOpenMissingOrSkipped(int32_t totalDiff) const {
        int32_t count = 0;
        for (const auto& slot : slots_) {
            if (slot.state == SlotState::Missing) {
                count += 1;
            }
        }
        const int32_t extra = totalDiff - static_cast<int32_t>(kWindowPackets);
        return std::max(count, std::max(0, extra));
    }

    template <typename EmitFn>
    void drainReady(EmitFn&& emit) {
        while (true) {
            Slot& head = slots_[nextEmitSeq_ % kWindowPackets];
            if (head.state == SlotState::Occupied && head.seq == nextEmitSeq_) {
                lastEmittedHostPlayNs_ = head.hostPlayMonoNs;
                emit(head.samples.data(), static_cast<int32_t>(kAudioFrameCount), head.hostPlayMonoNs);
                clearSlot(head);
                nextEmitSeq_ += 1;
            } else {
                break;
            }
        }
    }

    template <typename EmitFn>
    void advanceTo(uint32_t targetBase, EmitFn&& emit) {
        while (seqDiff(nextEmitSeq_, targetBase) < 0) {
            Slot& head = slots_[nextEmitSeq_ % kWindowPackets];
            if (head.state == SlotState::Occupied && head.seq == nextEmitSeq_) {
                lastEmittedHostPlayNs_ = head.hostPlayMonoNs;
                emit(head.samples.data(), static_cast<int32_t>(kAudioFrameCount), head.hostPlayMonoNs);
            } else {
                stats_.packetsUnrecoveredDropped += 1;
                const uint64_t estPlayNs = lastEmittedHostPlayNs_ > 0
                    ? (lastEmittedHostPlayNs_ + kChunkDurationNs)
                    : 0ULL;
                lastEmittedHostPlayNs_ = estPlayNs;
                emit(zeroChunk_.data(), static_cast<int32_t>(kAudioFrameCount), estPlayNs);
            }
            clearSlot(head);
            nextEmitSeq_ += 1;
        }
        drainReady(emit);
    }

    void recomputeHeldPackets() {
        int64_t count = 0;
        for (const auto& slot : slots_) {
            if (slot.state == SlotState::Occupied) {
                count += 1;
            }
        }
        stats_.heldPackets = count;
    }

    uint32_t expectedSessionId_ = 0;
    bool anchored_ = false;
    uint32_t nextEmitSeq_ = 0;
    uint64_t lastEmittedHostPlayNs_ = 0;
    std::array<Slot, kWindowPackets> slots_{};
    std::array<int16_t, static_cast<size_t>(kAudioFrameCount) * kAudioChannels> zeroChunk_{};
    Stats stats_{};
};

} // namespace syncbeat
