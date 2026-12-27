#pragma once

#include "SpscRingBuffer.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace syncbeat {

inline int16_t clampToInt16(long v) {
    if (v > 32767L) return 32767;
    if (v < -32768L) return -32768;
    return static_cast<int16_t>(v);
}

/**
 * Consumer-side delay controller run strictly on the Host Oboe audio callback thread.
 *
 * - Primes to 180 ms (8,640 frames @ 48 kHz) before emitting audio.
 * - Outputs clean silence on pause/drain (with a short fade-out on the last
 *   available frames) and automatically re-primes to 180 ms when audio resumes.
 * - If buffer fill exceeds 260 ms (12,480 frames), smoothly crossfades over
 *   5 ms (240 frames) and trims excess frames back to 180 ms.
 */
class DelayController {
public:
    static constexpr size_t kTargetDelayFrames = 8640;  // 180 ms @ 48 kHz
    static constexpr size_t kMaxBufferFrames = 12480;   // 260 ms @ 48 kHz
    static constexpr size_t kClientMaxBufferFrames = 14400; // 300 ms @ 48 kHz (unused in Phase 4 Client)
    static constexpr size_t kTrimFadeFrames = 240;      // 5 ms crossfade @ 48 kHz

    // Exact mapping between a callback output frame offset and the Host ring frame index read for it.
    struct RenderMap {
        bool hasMapping = false;
        uint64_t ringPos = 0;
        int32_t outFrameOffset = 0;
    };

    void configure(size_t targetDelayFrames, size_t maxBufferFrames) {
        targetDelayFrames_ = std::max<size_t>(kTrimFadeFrames * 2, targetDelayFrames);
        maxBufferFrames_ = std::max<size_t>(targetDelayFrames_ + kTrimFadeFrames, maxBufferFrames);
    }

    size_t targetDelayFrames() const {
        return targetDelayFrames_;
    }

    size_t maxBufferFrames() const {
        return maxBufferFrames_;
    }

    void reset() {
        primed_.store(false, std::memory_order_relaxed);
        hasPrimedOnce_ = false;
        trimActive_ = false;
        trimSkipFrames_ = 0;
        trimFadeIndex_ = 0;
        reprimeCount_.store(0, std::memory_order_relaxed);
        trimCount_.store(0, std::memory_order_relaxed);
    }

    bool isPrimed() const {
        return primed_.load(std::memory_order_relaxed);
    }

    int64_t reprimeCount() const {
        return reprimeCount_.load(std::memory_order_relaxed);
    }

    int64_t trimCount() const {
        return trimCount_.load(std::memory_order_relaxed);
    }

    void render(SpscRingBuffer& ring, int16_t* outStereo, int32_t numFrames, RenderMap* outMap = nullptr) {
        if (outMap != nullptr) {
            *outMap = RenderMap{};
        }
        if (numFrames <= 0 || outStereo == nullptr) return;

        int32_t frameIdx = 0;
        while (frameIdx < numFrames) {
            if (trimActive_) {
                if (ring.availableToReadConsumer() <= trimSkipFrames_) {
                    trimActive_ = false;
                    trimSkipFrames_ = 0;
                    trimFadeIndex_ = 0;
                    continue;
                }

                int16_t oldL = 0;
                int16_t oldR = 0;
                int16_t newL = 0;
                int16_t newR = 0;
                ring.peekFrame(0, oldL, oldR);
                ring.peekFrame(trimSkipFrames_, newL, newR);

                const float alpha = kTrimFadeFrames > 1
                    ? static_cast<float>(trimFadeIndex_) / static_cast<float>(kTrimFadeFrames - 1)
                    : 1.0f;
                const float inv = 1.0f - alpha;
                outStereo[frameIdx * 2] = clampToInt16(std::lrintf(oldL * inv + newL * alpha));
                outStereo[frameIdx * 2 + 1] = clampToInt16(std::lrintf(oldR * inv + newR * alpha));

                ring.discard(1);
                frameIdx += 1;
                trimFadeIndex_ += 1;

                if (trimFadeIndex_ >= kTrimFadeFrames) {
                    ring.discard(trimSkipFrames_);
                    trimActive_ = false;
                    trimSkipFrames_ = 0;
                    trimFadeIndex_ = 0;
                }
                continue;
            }

            if (!primed_.load(std::memory_order_relaxed)) {
                if (ring.availableToReadConsumer() >= targetDelayFrames_) {
                    primed_.store(true, std::memory_order_relaxed);
                    if (hasPrimedOnce_) {
                        reprimeCount_.fetch_add(1, std::memory_order_relaxed);
                    }
                    hasPrimedOnce_ = true;
                } else {
                    const size_t remaining = static_cast<size_t>(numFrames - frameIdx);
                    std::memset(
                        outStereo + frameIdx * 2,
                        0,
                        remaining * SpscRingBuffer::kChannelCount * sizeof(int16_t));
                    break;
                }
            }

            const size_t avail = ring.availableToReadConsumer();
            if (avail > maxBufferFrames_) {
                trimSkipFrames_ = avail - targetDelayFrames_;
                trimFadeIndex_ = 0;
                trimActive_ = true;
                trimCount_.fetch_add(1, std::memory_order_relaxed);
                continue;
            }

            const size_t remaining = static_cast<size_t>(numFrames - frameIdx);
            if (avail == 0) {
                std::memset(
                    outStereo + frameIdx * 2,
                    0,
                    remaining * SpscRingBuffer::kChannelCount * sizeof(int16_t));
                primed_.store(false, std::memory_order_relaxed);
                break;
            }

            if (outMap != nullptr && !outMap->hasMapping) {
                outMap->hasMapping = true;
                outMap->ringPos = ring.readPosConsumer();
                outMap->outFrameOffset = frameIdx;
            }

            if (avail < remaining) {
                // Pipe paused or stream drained: fade remaining frames cleanly to silence,
                // zero-fill the tail, and drop back to priming until frames resume.
                const size_t readCount = ring.read(outStereo + frameIdx * 2, avail);
                const float denom = static_cast<float>(readCount + 1);
                for (size_t k = 0; k < readCount; ++k) {
                    const float gain = 1.0f - static_cast<float>(k + 1) / denom;
                    const size_t sampleIdx = static_cast<size_t>(frameIdx + k) * 2;
                    outStereo[sampleIdx] = clampToInt16(std::lrintf(outStereo[sampleIdx] * gain));
                    outStereo[sampleIdx + 1] = clampToInt16(std::lrintf(outStereo[sampleIdx + 1] * gain));
                }
                const size_t zeroFrames = remaining - readCount;
                std::memset(
                    outStereo + (frameIdx + readCount) * 2,
                    0,
                    zeroFrames * SpscRingBuffer::kChannelCount * sizeof(int16_t));
                primed_.store(false, std::memory_order_relaxed);
                break;
            }

            ring.read(outStereo + frameIdx * 2, remaining);
            break;
        }
    }

private:
    size_t targetDelayFrames_ = kTargetDelayFrames;
    size_t maxBufferFrames_ = kMaxBufferFrames;
    std::atomic<bool> primed_{false};
    bool hasPrimedOnce_ = false;
    bool trimActive_ = false;
    size_t trimSkipFrames_ = 0;
    size_t trimFadeIndex_ = 0;
    std::atomic<int64_t> reprimeCount_{0};
    std::atomic<int64_t> trimCount_{0};
};

/**
 * Precomputed 120 BPM transient test click: 3 ms Hann-windowed 1.5 kHz sine burst
 * every 500 ms. Zero allocations and zero trig inside the real-time audio callback.
 */
class TestBeatGenerator {
public:
    static constexpr double kFrequencyHz = 1500.0;
    static constexpr double kAmplitude = 0.85;
    static constexpr int32_t kPulseMs = 3;
    static constexpr double kPi = 3.14159265358979323846;

    void configure(int32_t sampleRate) {
        sampleRate_ = sampleRate > 0 ? sampleRate : 48000;
        periodFrames_ = static_cast<size_t>(sampleRate_ / 2); // 500 ms = 120 BPM
        const size_t pulseFrames = std::max<size_t>(
            2,
            static_cast<size_t>((sampleRate_ * kPulseMs) / 1000));

        pulseTable_.resize(pulseFrames);
        for (size_t i = 0; i < pulseFrames; ++i) {
            const double hann = 0.5 * (1.0 - std::cos((2.0 * kPi * static_cast<double>(i)) /
                                                      static_cast<double>(pulseFrames - 1)));
            const double tone = std::sin((2.0 * kPi * kFrequencyHz * static_cast<double>(i)) /
                                         static_cast<double>(sampleRate_));
            const double sample = kAmplitude * 32767.0 * hann * tone;
            pulseTable_[i] = clampToInt16(std::lrint(sample));
        }
        sampleIndex_ = 0;
    }

    void resetPhase() {
        sampleIndex_ = 0;
    }

    const std::vector<int16_t>& pulseTable() const {
        return pulseTable_;
    }

    size_t periodFrames() const {
        return periodFrames_;
    }

    void render(int16_t* outStereo, int32_t numFrames) {
        if (numFrames <= 0 || outStereo == nullptr) return;
        const size_t pulseLen = pulseTable_.size();
        for (int32_t i = 0; i < numFrames; ++i) {
            const int16_t s = sampleIndex_ < pulseLen ? pulseTable_[sampleIndex_] : 0;
            outStereo[i * 2] = s;
            outStereo[i * 2 + 1] = s;
            sampleIndex_ += 1;
            if (sampleIndex_ >= periodFrames_) {
                sampleIndex_ = 0;
            }
        }
    }

private:
    int32_t sampleRate_ = 48000;
    size_t periodFrames_ = 24000;
    size_t sampleIndex_ = 0;
    std::vector<int16_t> pulseTable_;
};

} // namespace syncbeat
