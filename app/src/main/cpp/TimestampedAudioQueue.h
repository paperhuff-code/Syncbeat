#pragma once

#include "AudioProtocol.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace syncbeat {

/**
 * Lock-free SPSC chunk queue carrying 240-frame (5 ms @ 48 kHz) stereo PCM chunks
 * together with each chunk's smoothed Host speaker DAC playout timestamp.
 *
 * Capacity: 256 chunks = 61,440 frames = 1,280 ms (~248 KB).
 * Producer thread only calls writeChunk().
 * Consumer thread (Oboe onAudioReady) only calls availableFrames(), peekFrame(),
 * peekHostPlayMonoNs(), and discard().
 */
class TimestampedAudioQueue {
public:
    static constexpr size_t kChunkFrames = kAudioFrameCount; // 240
    static constexpr size_t kChannels = kAudioChannels;      // 2
    static constexpr size_t kCapacityChunks = 256;           // 1.28 s @ 5 ms/chunk
    static constexpr size_t kChunkMask = kCapacityChunks - 1;
    static constexpr double kNsPerFrame = 1000000000.0 / 48000.0;

    static_assert((kCapacityChunks & kChunkMask) == 0, "kCapacityChunks must be a power of 2");

    // Must only be called when neither producer nor consumer is accessing the queue.
    void reset() {
        writeChunkPos_.store(0, std::memory_order_relaxed);
        readChunkPos_.store(0, std::memory_order_relaxed);
        readFramePos_.store(0, std::memory_order_relaxed);
        for (auto& slot : slots_) {
            slot.hostPlayMonoNs = 0;
            slot.samples.fill(0);
        }
    }

    bool writeChunk(const int16_t* stereoSamples, uint64_t hostPlayMonoNs) {
        if (stereoSamples == nullptr) return false;
        const uint64_t w = writeChunkPos_.load(std::memory_order_relaxed);
        const uint64_t r = readChunkPos_.load(std::memory_order_acquire);
        if ((w - r) >= kCapacityChunks) {
            return false;
        }
        ChunkSlot& slot = slots_[static_cast<size_t>(w & kChunkMask)];
        slot.hostPlayMonoNs = hostPlayMonoNs;
        std::memcpy(slot.samples.data(), stereoSamples, kAudioPayloadBytes);
        writeChunkPos_.store(w + 1, std::memory_order_release);
        return true;
    }

    // Consumer-only: exact frames available ahead of readFramePos_.
    size_t availableFrames() const {
        const uint64_t rFrame = readFramePos_.load(std::memory_order_relaxed);
        const uint64_t wFrames = writeChunkPos_.load(std::memory_order_acquire) * kChunkFrames;
        if (wFrames <= rFrame) return 0;
        return static_cast<size_t>(wFrames - rFrame);
    }

    // Approximate fill for non-consumer telemetry threads.
    size_t availableFramesApprox() const {
        const uint64_t wFrames = writeChunkPos_.load(std::memory_order_relaxed) * kChunkFrames;
        const uint64_t rFrame = readFramePos_.load(std::memory_order_relaxed);
        const uint64_t maxFrames = kCapacityChunks * kChunkFrames;
        return wFrames >= rFrame ? static_cast<size_t>(std::min<uint64_t>(wFrames - rFrame, maxFrames)) : 0;
    }

    // Consumer-only: caller guarantees offsetFrames < availableFrames().
    void peekFrame(size_t offsetFrames, int16_t& outL, int16_t& outR) const {
        const uint64_t absFrame = readFramePos_.load(std::memory_order_relaxed) + offsetFrames;
        const uint64_t chunkIdx = absFrame / kChunkFrames;
        const size_t inChunk = static_cast<size_t>(absFrame % kChunkFrames);
        const ChunkSlot& slot = slots_[static_cast<size_t>(chunkIdx & kChunkMask)];
        const size_t sIdx = inChunk * kChannels;
        outL = slot.samples[sIdx];
        outR = slot.samples[sIdx + 1];
    }

    // Consumer-only: caller guarantees offsetFrames < availableFrames().
    uint64_t peekHostPlayMonoNs(size_t offsetFrames = 0) const {
        const uint64_t absFrame = readFramePos_.load(std::memory_order_relaxed) + offsetFrames;
        const uint64_t chunkIdx = absFrame / kChunkFrames;
        const size_t inChunk = static_cast<size_t>(absFrame % kChunkFrames);
        const ChunkSlot& slot = slots_[static_cast<size_t>(chunkIdx & kChunkMask)];
        return slot.hostPlayMonoNs + static_cast<uint64_t>(std::llround(static_cast<double>(inChunk) * kNsPerFrame));
    }

    // Consumer-only: advances readFramePos_ and releases completed chunks back to producer.
    size_t discard(size_t frames) {
        const uint64_t avail = static_cast<uint64_t>(availableFrames());
        const uint64_t toDiscard = std::min<uint64_t>(static_cast<uint64_t>(frames), avail);
        const uint64_t nextFrame = readFramePos_.load(std::memory_order_relaxed) + toDiscard;
        readFramePos_.store(nextFrame, std::memory_order_relaxed);
        readChunkPos_.store(nextFrame / kChunkFrames, std::memory_order_release);
        return static_cast<size_t>(toDiscard);
    }

private:
    struct ChunkSlot {
        uint64_t hostPlayMonoNs = 0;
        std::array<int16_t, kChunkFrames * kChannels> samples{};
    };

    alignas(64) std::atomic<uint64_t> writeChunkPos_{0};
    alignas(64) std::atomic<uint64_t> readChunkPos_{0};
    alignas(64) std::atomic<uint64_t> readFramePos_{0};
    std::array<ChunkSlot, kCapacityChunks> slots_{};
};

} // namespace syncbeat
