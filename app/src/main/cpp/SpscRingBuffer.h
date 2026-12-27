#pragma once

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace syncbeat {

/**
 * Lock-free single-producer, single-consumer (SPSC) ring buffer for interleaved
 * 16-bit stereo PCM frames.
 *
 * Producer thread only calls write() / availableToWrite().
 * Consumer thread only calls read() / peekFrame() / discard() / availableToReadConsumer().
 * Other threads may read approximate occupancy via availableToReadApprox().
 */
class SpscRingBuffer {
public:
    static constexpr size_t kChannelCount = 2;
    static constexpr size_t kCapacityFrames = 32768; // ~682.7 ms @ 48 kHz (power of 2)
    static constexpr size_t kMask = kCapacityFrames - 1;

    static_assert((kCapacityFrames & kMask) == 0, "kCapacityFrames must be a power of 2");

    SpscRingBuffer() = default;
    SpscRingBuffer(const SpscRingBuffer&) = delete;
    SpscRingBuffer& operator=(const SpscRingBuffer&) = delete;

    // Must only be called when neither producer nor consumer is running.
    void reset() {
        writePos_.store(0, std::memory_order_relaxed);
        readPos_.store(0, std::memory_order_relaxed);
        std::memset(samples_, 0, sizeof(samples_));
    }

    size_t availableToWrite() const {
        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        const uint64_t used = w - r;
        return used >= kCapacityFrames ? 0 : (kCapacityFrames - static_cast<size_t>(used));
    }

    size_t availableToReadConsumer() const {
        const uint64_t r = readPos_.load(std::memory_order_relaxed);
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        return static_cast<size_t>(w - r);
    }

    size_t availableToReadApprox() const {
        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        const uint64_t r = readPos_.load(std::memory_order_relaxed);
        return w >= r ? std::min(static_cast<size_t>(w - r), kCapacityFrames) : 0;
    }

    // Producer-only monotonic frame cursor.
    uint64_t writePosProducer() const {
        return writePos_.load(std::memory_order_relaxed);
    }

    // Consumer-only monotonic frame cursor.
    uint64_t readPosConsumer() const {
        return readPos_.load(std::memory_order_relaxed);
    }

    size_t write(const int16_t* interleavedStereo, size_t frames) {
        if (frames == 0 || interleavedStereo == nullptr) return 0;

        const uint64_t w = writePos_.load(std::memory_order_relaxed);
        const uint64_t r = readPos_.load(std::memory_order_acquire);
        const uint64_t used = w - r;
        const size_t freeFrames = used >= kCapacityFrames
            ? 0
            : (kCapacityFrames - static_cast<size_t>(used));
        const size_t toWrite = std::min(frames, freeFrames);
        if (toWrite == 0) return 0;

        const size_t startIdx = static_cast<size_t>(w & kMask);
        const size_t firstPart = std::min(toWrite, kCapacityFrames - startIdx);
        const size_t secondPart = toWrite - firstPart;

        std::memcpy(
            samples_ + startIdx * kChannelCount,
            interleavedStereo,
            firstPart * kChannelCount * sizeof(int16_t));
        if (secondPart > 0) {
            std::memcpy(
                samples_,
                interleavedStereo + firstPart * kChannelCount,
                secondPart * kChannelCount * sizeof(int16_t));
        }

        writePos_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    size_t read(int16_t* outInterleavedStereo, size_t frames) {
        if (frames == 0 || outInterleavedStereo == nullptr) return 0;

        const uint64_t r = readPos_.load(std::memory_order_relaxed);
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        const size_t avail = static_cast<size_t>(w - r);
        const size_t toRead = std::min(frames, avail);
        if (toRead == 0) return 0;

        const size_t startIdx = static_cast<size_t>(r & kMask);
        const size_t firstPart = std::min(toRead, kCapacityFrames - startIdx);
        const size_t secondPart = toRead - firstPart;

        std::memcpy(
            outInterleavedStereo,
            samples_ + startIdx * kChannelCount,
            firstPart * kChannelCount * sizeof(int16_t));
        if (secondPart > 0) {
            std::memcpy(
                outInterleavedStereo + firstPart * kChannelCount,
                samples_,
                secondPart * kChannelCount * sizeof(int16_t));
        }

        readPos_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

    // Consumer-only: caller guarantees offsetFrames < availableToReadConsumer().
    void peekFrame(size_t offsetFrames, int16_t& left, int16_t& right) const {
        const uint64_t r = readPos_.load(std::memory_order_relaxed);
        const size_t idx = static_cast<size_t>((r + offsetFrames) & kMask) * kChannelCount;
        left = samples_[idx];
        right = samples_[idx + 1];
    }

    size_t discard(size_t frames) {
        const uint64_t r = readPos_.load(std::memory_order_relaxed);
        const uint64_t w = writePos_.load(std::memory_order_acquire);
        const size_t avail = static_cast<size_t>(w - r);
        const size_t toDiscard = std::min(frames, avail);
        readPos_.store(r + toDiscard, std::memory_order_release);
        return toDiscard;
    }

private:
    alignas(64) std::atomic<uint64_t> writePos_{0};
    alignas(64) std::atomic<uint64_t> readPos_{0};
    int16_t samples_[kCapacityFrames * kChannelCount]{};
};

} // namespace syncbeat
