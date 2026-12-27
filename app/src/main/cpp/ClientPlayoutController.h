#pragma once

#include "AudioDsp.h"
#include "TimestampedAudioQueue.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace syncbeat {

/**
 * Pure-C++ Client time-aligned playout controller running strictly on Oboe's
 * onAudioReady callback thread.
 *
 * Sign conventions:
 * - T_target_client = hostPlayMonoNs - clockOffsetNs + manualOffsetNs
 * - errorNs = T_actual_dac - T_target_client
 *   Positive errorNs => Client is LATE (playing behind schedule) => skip frames (coarse)
 *   or run ratio > 1.0 (PI micro-resampling) to consume queue faster and catch up.
 *   Negative errorNs => Client is EARLY (playing ahead of schedule) => hold silence
 *   (coarse) or run ratio < 1.0 to slow down.
 */
class ClientPlayoutController {
public:
    static constexpr double kSampleRate = 48000.0;
    static constexpr double kNsPerFrame = 1000000000.0 / kSampleRate;
    static constexpr int64_t kCoarseThresholdNs = 25000000LL; // 25 ms
    static constexpr int64_t kStartAlignToleranceNs = 2000000LL; // 2 ms
    static constexpr int32_t kCoarsePersistCallbacks = 3;
    static constexpr size_t kCrossfadeFrames = 480; // 10 ms @ 48 kHz
    static constexpr size_t kMinStartFrames = 240;  // 5 ms (1 chunk)
    static constexpr size_t kMinQueueFrames = 4;    // p0..p3 + max advance 2
    static constexpr int64_t kWaitLockTimeoutNs = 1000000000LL; // 1 s

    // PI controller (heavily damped: Kp=0.20, Ki=0.004 -> zeta ~ 1.58, suppresses PI-zero overshoot)
    static constexpr double kMinRatio = 0.9985; // -1500 ppm
    static constexpr double kMaxRatio = 1.0015; // +1500 ppm
    static constexpr double kKp = 0.20;
    static constexpr double kKi = 0.004;
    static constexpr double kIntegralGateSec = 0.003; // Only accumulate crystal-drift integral within ±3 ms
    static constexpr double kMaxIntegralContrib = 0.0005; // ±500 ppm anti-windup
    static constexpr double kMaxIntegralSec = kMaxIntegralContrib / kKi;
    static constexpr double kErrorFilterTauSec = 0.150;

    static inline float cubicHermite(float p0, float p1, float p2, float p3, float t) {
        const float c0 = p1;
        const float c1 = 0.5f * (p2 - p0);
        const float c2 = p0 - 2.5f * p1 + 2.0f * p2 - 0.5f * p3;
        const float c3 = 0.5f * (p3 - p0) + 1.5f * (p1 - p2);
        return ((c3 * t + c2) * t + c1) * t + c0;
    }

    void reset() {
        state_ = State::WaitingForStart;
        hasLockedOnce_ = false;
        waitStartMonoNs_ = 0;
        histL_ = {0, 0};
        histR_ = {0, 0};
        phaseFrac_ = 0.0;
        errorFilterValid_ = false;
        errorFilteredNs_ = 0.0;
        integralSec_ = 0.0;
        resampleRatio_ = 1.0;
        coarsePersistCount_ = 0;
        lastManualOffsetNs_ = 0;
        manualOffsetInit_ = false;

        fadeIndex_ = 0;
        skipFrames_ = 0;
        holdSilenceRemaining_ = 0;

        primed_.store(false, std::memory_order_relaxed);
        syncErrorMs_.store(0.0, std::memory_order_relaxed);
        publishedRatio_.store(1.0, std::memory_order_relaxed);
        coarseSnapCount_.store(0, std::memory_order_relaxed);
        reprimeCount_.store(0, std::memory_order_relaxed);
    }

    void onStreamReopened() {
        // Re-anchor cleanly against the replacement AAudio stream without discarding lock stats.
        errorFilterValid_ = false;
        coarsePersistCount_ = 0;
        if (state_ != State::WaitingForStart) {
            state_ = State::WaitingForStart;
            fadeIndex_ = 0;
            skipFrames_ = 0;
            holdSilenceRemaining_ = 0;
            primed_.store(false, std::memory_order_relaxed);
        }
    }

    bool isPrimed() const { return primed_.load(std::memory_order_relaxed); }
    double syncErrorMs() const { return syncErrorMs_.load(std::memory_order_relaxed); }
    double resampleRatio() const { return publishedRatio_.load(std::memory_order_relaxed); }
    int64_t coarseSnapCount() const { return coarseSnapCount_.load(std::memory_order_relaxed); }
    int64_t reprimeCount() const { return reprimeCount_.load(std::memory_order_relaxed); }

    void render(
        TimestampedAudioQueue& queue,
        int16_t* outStereo,
        int32_t numFrames,
        int64_t nowMonoNs,
        int64_t out0ActualDacNs,
        bool hasClockEstimate,
        bool isClockLocked,
        int64_t clockOffsetNs,
        int64_t manualOffsetNs) {
        if (numFrames <= 0 || outStereo == nullptr) return;

        if (!manualOffsetInit_) {
            lastManualOffsetNs_ = manualOffsetNs;
            manualOffsetInit_ = true;
        } else if (manualOffsetNs != lastManualOffsetNs_) {
            lastManualOffsetNs_ = manualOffsetNs;
            // Reset error smoothing when the user shifts manual calibration so feedback reacts promptly.
            errorFilterValid_ = false;
            coarsePersistCount_ = 0;
        }

        const double dtSec = static_cast<double>(numFrames) / kSampleRate;
        int32_t frameIdx = 0;
        bool updatedErrorThisCallback = false;

        while (frameIdx < numFrames) {
            const int64_t frameDacNs = out0ActualDacNs +
                static_cast<int64_t>(std::llround(static_cast<double>(frameIdx) * kNsPerFrame));
            const size_t remaining = static_cast<size_t>(numFrames - frameIdx);

            if (state_ == State::WaitingForStart) {
                if (waitStartMonoNs_ == 0) {
                    waitStartMonoNs_ = nowMonoNs;
                }
                const bool clockReady = isClockLocked ||
                    (hasClockEstimate && (nowMonoNs - waitStartMonoNs_) >= kWaitLockTimeoutNs);
                if (!clockReady || queue.availableFrames() < kMinStartFrames) {
                    std::memset(outStereo + frameIdx * 2, 0, remaining * 2 * sizeof(int16_t));
                    break;
                }

                const int64_t targetNs = targetClientNs(queue, clockOffsetNs, manualOffsetNs, 0.0);
                const int64_t errorNs = frameDacNs - targetNs;
                syncErrorMs_.store(static_cast<double>(errorNs) / 1e6, std::memory_order_relaxed);

                if (errorNs < -kStartAlignToleranceNs) {
                    // Early: hold silence until T_actual_dac approaches T_target_client.
                    const int64_t waitFrames = std::max<int64_t>(
                        1,
                        static_cast<int64_t>(std::llround(static_cast<double>(-errorNs) / kNsPerFrame)));
                    const size_t zeros = std::min(remaining, static_cast<size_t>(waitFrames));
                    std::memset(outStereo + frameIdx * 2, 0, zeros * 2 * sizeof(int16_t));
                    frameIdx += static_cast<int32_t>(zeros);
                    continue;
                }

                if (errorNs > kStartAlignToleranceNs) {
                    // Late on start/restart: discard frames ahead of deadline before fading in.
                    const size_t skip = static_cast<size_t>(
                        std::llround(static_cast<double>(errorNs) / kNsPerFrame));
                    const size_t avail = queue.availableFrames();
                    if (avail <= skip + kMinQueueFrames) {
                        queue.discard(avail);
                        std::memset(outStereo + frameIdx * 2, 0, remaining * 2 * sizeof(int16_t));
                        break;
                    }
                    queue.discard(skip);
                    const int64_t alignedErrNs = frameDacNs - targetClientNs(queue, clockOffsetNs, manualOffsetNs, 0.0);
                    syncErrorMs_.store(static_cast<double>(alignedErrNs) / 1e6, std::memory_order_relaxed);
                }

                // Ready to start playback cleanly with a 10 ms fade-in from silence.
                if (hasLockedOnce_) {
                    reprimeCount_.fetch_add(1, std::memory_order_relaxed);
                }
                hasLockedOnce_ = true;
                phaseFrac_ = 0.0;
                primeHistoryFromQueue(queue);
                errorFilterValid_ = false;
                coarsePersistCount_ = 0;
                fadeIndex_ = 0;
                state_ = State::FadeIn;
                primed_.store(true, std::memory_order_relaxed);
                continue;
            }

            if (state_ == State::CrossfadeSkip) {
                if (queue.availableFrames() <= skipFrames_ + kMinQueueFrames) {
                    queue.discard(queue.availableFrames());
                    state_ = State::WaitingForStart;
                    primed_.store(false, std::memory_order_relaxed);
                    skipFrames_ = 0;
                    fadeIndex_ = 0;
                    continue;
                }
                int16_t oldL = 0, oldR = 0, newL = 0, newR = 0;
                queue.peekFrame(0, oldL, oldR);
                queue.peekFrame(skipFrames_, newL, newR);
                const float alpha = kCrossfadeFrames > 1
                    ? static_cast<float>(fadeIndex_) / static_cast<float>(kCrossfadeFrames - 1)
                    : 1.0f;
                const float inv = 1.0f - alpha;
                outStereo[frameIdx * 2] = clampToInt16(std::lrintf(oldL * inv + newL * alpha));
                outStereo[frameIdx * 2 + 1] = clampToInt16(std::lrintf(oldR * inv + newR * alpha));

                pushHistory(newL, newR);
                queue.discard(1);
                frameIdx += 1;
                fadeIndex_ += 1;

                if (fadeIndex_ >= kCrossfadeFrames) {
                    queue.discard(skipFrames_);
                    skipFrames_ = 0;
                    fadeIndex_ = 0;
                    phaseFrac_ = 0.0;
                    errorFilterValid_ = false;
                    errorFilteredNs_ = 0.0;
                    coarsePersistCount_ = 0;
                    state_ = State::Tracking;
                }
                continue;
            }

            if (state_ == State::FadeOutToSilence) {
                const size_t avail = queue.availableFrames();
                if (avail == 0) {
                    state_ = State::HoldSilence;
                    fadeIndex_ = 0;
                    continue;
                }
                int16_t l = 0, r = 0;
                queue.peekFrame(0, l, r);
                const float alpha = kCrossfadeFrames > 1
                    ? static_cast<float>(fadeIndex_) / static_cast<float>(kCrossfadeFrames - 1)
                    : 1.0f;
                const float gain = 1.0f - alpha;
                outStereo[frameIdx * 2] = clampToInt16(std::lrintf(l * gain));
                outStereo[frameIdx * 2 + 1] = clampToInt16(std::lrintf(r * gain));

                pushHistory(l, r);
                queue.discard(1);
                frameIdx += 1;
                fadeIndex_ += 1;

                if (fadeIndex_ >= kCrossfadeFrames) {
                    fadeIndex_ = 0;
                    state_ = State::HoldSilence;
                }
                continue;
            }

            if (state_ == State::HoldSilence) {
                // Full silenceFrames held here — FadeOutToSilence and FadeIn consume from the queue
                // and therefore do not shift the timeline relative to T_target_client.
                const size_t zeros = std::min(remaining, holdSilenceRemaining_);
                std::memset(outStereo + frameIdx * 2, 0, zeros * 2 * sizeof(int16_t));
                frameIdx += static_cast<int32_t>(zeros);
                holdSilenceRemaining_ -= zeros;

                if (holdSilenceRemaining_ == 0) {
                    if (queue.availableFrames() < kMinQueueFrames) {
                        state_ = State::WaitingForStart;
                        primed_.store(false, std::memory_order_relaxed);
                    } else {
                        phaseFrac_ = 0.0;
                        primeHistoryFromQueue(queue);
                        fadeIndex_ = 0;
                        errorFilterValid_ = false;
                        errorFilteredNs_ = 0.0;
                        coarsePersistCount_ = 0;
                        state_ = State::FadeIn;
                    }
                }
                continue;
            }

            if (state_ == State::FadeIn) {
                const size_t avail = queue.availableFrames();
                if (avail < kMinQueueFrames) {
                    drainToSilence(queue, outStereo, frameIdx, remaining);
                    break;
                }
                int16_t l = 0, r = 0;
                queue.peekFrame(0, l, r);
                const float gain = kCrossfadeFrames > 1
                    ? static_cast<float>(fadeIndex_) / static_cast<float>(kCrossfadeFrames - 1)
                    : 1.0f;
                outStereo[frameIdx * 2] = clampToInt16(std::lrintf(l * gain));
                outStereo[frameIdx * 2 + 1] = clampToInt16(std::lrintf(r * gain));

                pushHistory(l, r);
                queue.discard(1);
                frameIdx += 1;
                fadeIndex_ += 1;

                if (fadeIndex_ >= kCrossfadeFrames) {
                    fadeIndex_ = 0;
                    state_ = State::Tracking;
                }
                continue;
            }

            // State::Tracking
            if (queue.availableFrames() < kMinQueueFrames) {
                drainToSilence(queue, outStereo, frameIdx, remaining);
                break;
            }

            if (!updatedErrorThisCallback && hasClockEstimate) {
                updatedErrorThisCallback = true;
                const int64_t targetNs = targetClientNs(queue, clockOffsetNs, manualOffsetNs, phaseFrac_);
                const int64_t rawErrorNs = frameDacNs - targetNs;

                if (std::llabs(rawErrorNs) > kCoarseThresholdNs) {
                    coarsePersistCount_ += 1;
                    if (coarsePersistCount_ >= kCoarsePersistCallbacks) {
                        coarsePersistCount_ = 0;
                        syncErrorMs_.store(static_cast<double>(rawErrorNs) / 1e6, std::memory_order_relaxed);
                        if (rawErrorNs > 0) {
                            // Late: discard queued frames to jump forward to schedule.
                            const size_t skip = static_cast<size_t>(
                                std::llround(static_cast<double>(rawErrorNs) / kNsPerFrame));
                            coarseSnapCount_.fetch_add(1, std::memory_order_relaxed);
                            if (queue.availableFrames() > skip + kCrossfadeFrames + kMinQueueFrames) {
                                skipFrames_ = skip;
                                fadeIndex_ = 0;
                                state_ = State::CrossfadeSkip;
                                continue;
                            } else {
                                queue.discard(queue.availableFrames());
                                errorFilterValid_ = false;
                                state_ = State::WaitingForStart;
                                primed_.store(false, std::memory_order_relaxed);
                                std::memset(outStereo + frameIdx * 2, 0, remaining * 2 * sizeof(int16_t));
                                break;
                            }
                        } else {
                            // Early: fade out (consumes queue), hold FULL silenceFrames (shifts timeline), fade in (consumes queue).
                            const size_t silenceFrames = std::max<size_t>(
                                1,
                                static_cast<size_t>(std::llround(static_cast<double>(-rawErrorNs) / kNsPerFrame)));
                            coarseSnapCount_.fetch_add(1, std::memory_order_relaxed);
                            holdSilenceRemaining_ = silenceFrames;
                            fadeIndex_ = 0;
                            state_ = State::FadeOutToSilence;
                            continue;
                        }
                    }
                } else {
                    coarsePersistCount_ = 0;
                }

                const double alpha = dtSec / (kErrorFilterTauSec + dtSec);
                if (!errorFilterValid_) {
                    errorFilteredNs_ = static_cast<double>(rawErrorNs);
                    errorFilterValid_ = true;
                } else {
                    errorFilteredNs_ += alpha * (static_cast<double>(rawErrorNs) - errorFilteredNs_);
                }
                syncErrorMs_.store(errorFilteredNs_ / 1e6, std::memory_order_relaxed);

                // PI feedback guardrail:
                // Positive errorNs (T_actual_dac > T_target_client, Client late) => ratio > 1.0 (consume faster).
                const double errorSec = errorFilteredNs_ * 1e-9;
                const double rawRatio = 1.0 + kKp * errorSec + kKi * integralSec_;
                const bool satHigh = (rawRatio > kMaxRatio && errorSec > 0.0);
                const bool satLow = (rawRatio < kMinRatio && errorSec < 0.0);
                if (!satHigh && !satLow && std::fabs(errorSec) <= kIntegralGateSec) {
                    integralSec_ = std::clamp(integralSec_ + errorSec * dtSec, -kMaxIntegralSec, kMaxIntegralSec);
                }
                resampleRatio_ = std::clamp(
                    1.0 + kKp * errorSec + kKi * integralSec_,
                    kMinRatio,
                    kMaxRatio);
                publishedRatio_.store(resampleRatio_, std::memory_order_relaxed);
            }

            // Render 1 stereo frame using 4-point cubic Hermite interpolation.
            int16_t s1L = 0, s1R = 0, s2L = 0, s2R = 0, s3L = 0, s3R = 0;
            queue.peekFrame(0, s1L, s1R);
            queue.peekFrame(1, s2L, s2R);
            queue.peekFrame(2, s3L, s3R);
            const float t = static_cast<float>(phaseFrac_);
            const float outL = cubicHermite(
                static_cast<float>(histL_[1]),
                static_cast<float>(s1L),
                static_cast<float>(s2L),
                static_cast<float>(s3L),
                t);
            const float outR = cubicHermite(
                static_cast<float>(histR_[1]),
                static_cast<float>(s1R),
                static_cast<float>(s2R),
                static_cast<float>(s3R),
                t);
            outStereo[frameIdx * 2] = clampToInt16(std::lrintf(outL));
            outStereo[frameIdx * 2 + 1] = clampToInt16(std::lrintf(outR));

            phaseFrac_ += resampleRatio_;
            const uint64_t advance = static_cast<uint64_t>(phaseFrac_);
            phaseFrac_ -= static_cast<double>(advance);
            for (uint64_t i = 0; i < advance; ++i) {
                int16_t cL = 0, cR = 0;
                queue.peekFrame(0, cL, cR);
                pushHistory(cL, cR);
                queue.discard(1);
            }
            frameIdx += 1;
        }
    }

private:
    enum class State : uint8_t {
        WaitingForStart = 0,
        FadeIn = 1,
        Tracking = 2,
        CrossfadeSkip = 3,
        FadeOutToSilence = 4,
        HoldSilence = 5,
    };

    static int64_t targetClientNs(
        const TimestampedAudioQueue& queue,
        int64_t clockOffsetNs,
        int64_t manualOffsetNs,
        double phaseFrac) {
        const uint64_t hostPlayNs = queue.peekHostPlayMonoNs(0);
        const int64_t fracNs = static_cast<int64_t>(std::llround(phaseFrac * kNsPerFrame));
        return static_cast<int64_t>(hostPlayNs) + fracNs - clockOffsetNs + manualOffsetNs;
    }

    void pushHistory(int16_t l, int16_t r) {
        histL_[0] = histL_[1];
        histR_[0] = histR_[1];
        histL_[1] = l;
        histR_[1] = r;
    }

    void primeHistoryFromQueue(const TimestampedAudioQueue& queue) {
        if (queue.availableFrames() > 0) {
            int16_t l = 0, r = 0;
            queue.peekFrame(0, l, r);
            histL_[0] = l;
            histR_[0] = r;
            histL_[1] = l;
            histR_[1] = r;
        } else {
            histL_ = {0, 0};
            histR_ = {0, 0};
        }
    }

    void drainToSilence(TimestampedAudioQueue& queue, int16_t* outStereo, int32_t frameIdx, size_t remaining) {
        const size_t avail = queue.availableFrames();
        const size_t playCount = std::min(avail, remaining);
        const float denom = static_cast<float>(playCount + 1);
        for (size_t k = 0; k < playCount; ++k) {
            int16_t l = 0, r = 0;
            queue.peekFrame(0, l, r);
            const float gain = 1.0f - static_cast<float>(k + 1) / denom;
            const size_t sIdx = static_cast<size_t>(frameIdx + static_cast<int32_t>(k)) * 2;
            outStereo[sIdx] = clampToInt16(std::lrintf(l * gain));
            outStereo[sIdx + 1] = clampToInt16(std::lrintf(r * gain));
            queue.discard(1);
        }
        if (remaining > playCount) {
            std::memset(
                outStereo + (frameIdx + static_cast<int32_t>(playCount)) * 2,
                0,
                (remaining - playCount) * 2 * sizeof(int16_t));
        }
        state_ = State::WaitingForStart;
        waitStartMonoNs_ = 0;
        errorFilterValid_ = false;
        coarsePersistCount_ = 0;
        primed_.store(false, std::memory_order_relaxed);
    }

    State state_ = State::WaitingForStart;
    bool hasLockedOnce_ = false;
    int64_t waitStartMonoNs_ = 0;
    std::array<int16_t, 2> histL_{0, 0};
    std::array<int16_t, 2> histR_{0, 0};
    double phaseFrac_ = 0.0;
    bool errorFilterValid_ = false;
    double errorFilteredNs_ = 0.0;
    double integralSec_ = 0.0;
    double resampleRatio_ = 1.0;
    int32_t coarsePersistCount_ = 0;
    int64_t lastManualOffsetNs_ = 0;
    bool manualOffsetInit_ = false;

    size_t fadeIndex_ = 0;
    size_t skipFrames_ = 0;
    size_t holdSilenceRemaining_ = 0;

    std::atomic<bool> primed_{false};
    std::atomic<double> syncErrorMs_{0.0};
    std::atomic<double> publishedRatio_{1.0};
    std::atomic<int64_t> coarseSnapCount_{0};
    std::atomic<int64_t> reprimeCount_{0};
};

} // namespace syncbeat
