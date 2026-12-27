#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace syncbeat {

/**
 * Lock-free Host Ring-to-DAC timeline anchor written strictly from Host's
 * Oboe onAudioReady callback and read from Host's producer thread.
 *
 * Uses relaxed atomic fields protected by an acquire/release sequence counter
 * so there are zero mutexes and zero C++17 data races.
 */
struct DacAnchor {
    uint64_t ringFramePos = 0;
    int64_t dacMonoNs = 0;
    int32_t sampleRate = 48000;
    int64_t updateMonoNs = 0;
    bool valid = false;
    bool hwTimestamped = false;
};

class DacAnchorSeqLock {
public:
    void reset() {
        const uint32_t s = seq_.load(std::memory_order_relaxed);
        seq_.store(s + 1u, std::memory_order_release);
        ringFramePos_.store(0, std::memory_order_relaxed);
        dacMonoNs_.store(0, std::memory_order_relaxed);
        sampleRate_.store(48000, std::memory_order_relaxed);
        updateMonoNs_.store(0, std::memory_order_relaxed);
        valid_.store(false, std::memory_order_relaxed);
        hwTimestamped_.store(false, std::memory_order_relaxed);
        seq_.store(s + 2u, std::memory_order_release);
    }

    void store(const DacAnchor& anchor) {
        const uint32_t s = seq_.load(std::memory_order_relaxed);
        seq_.store(s + 1u, std::memory_order_release);
        ringFramePos_.store(anchor.ringFramePos, std::memory_order_relaxed);
        dacMonoNs_.store(anchor.dacMonoNs, std::memory_order_relaxed);
        sampleRate_.store(anchor.sampleRate, std::memory_order_relaxed);
        updateMonoNs_.store(anchor.updateMonoNs, std::memory_order_relaxed);
        valid_.store(anchor.valid, std::memory_order_relaxed);
        hwTimestamped_.store(anchor.hwTimestamped, std::memory_order_relaxed);
        seq_.store(s + 2u, std::memory_order_release);
    }

    bool load(DacAnchor& out) const {
        for (int attempt = 0; attempt < 4; ++attempt) {
            const uint32_t s1 = seq_.load(std::memory_order_acquire);
            if ((s1 & 1u) != 0u) continue;
            DacAnchor candidate;
            candidate.ringFramePos = ringFramePos_.load(std::memory_order_relaxed);
            candidate.dacMonoNs = dacMonoNs_.load(std::memory_order_relaxed);
            candidate.sampleRate = sampleRate_.load(std::memory_order_relaxed);
            candidate.updateMonoNs = updateMonoNs_.load(std::memory_order_relaxed);
            candidate.valid = valid_.load(std::memory_order_relaxed);
            candidate.hwTimestamped = hwTimestamped_.load(std::memory_order_relaxed);
            std::atomic_thread_fence(std::memory_order_acquire);
            const uint32_t s2 = seq_.load(std::memory_order_relaxed);
            if (s1 == s2) {
                out = candidate;
                return true;
            }
        }
        return false;
    }

private:
    std::atomic<uint32_t> seq_{0};
    std::atomic<uint64_t> ringFramePos_{0};
    std::atomic<int64_t> dacMonoNs_{0};
    std::atomic<int32_t> sampleRate_{48000};
    std::atomic<int64_t> updateMonoNs_{0};
    std::atomic<bool> valid_{false};
    std::atomic<bool> hwTimestamped_{false};
};

/**
 * Callback-thread-only helper for smoothing AAudioStream_getTimestamp(CLOCK_MONOTONIC)
 * sampled at ~100 ms cadence without invoking getTimestamp() across threads.
 */
struct DacTimestampTracker {
    static constexpr int64_t kQueryIntervalNs = 100000000LL; // 100 ms
    static constexpr int64_t kMaxAbsPosDeltaFrames = 48000LL; // 1 s sanity cap
    static constexpr int64_t kMaxAheadOrBehindNs = 500000000LL; // 500 ms sanity cap
    static constexpr int64_t kSnapDiffNs = 10000000LL; // 10 ms snap threshold
    static constexpr double kFilterAlpha = 0.2;

    bool hasHwTimestamp = false;
    int64_t lastQueryNs = 0;
    double nsPerFrame = 1000000000.0 / 48000.0;
    double filteredOriginNs = 0.0; // Estimated CLOCK_MONOTONIC ns of stream frame 0
    int64_t lastHwPos = 0;
    int64_t lastHwTimeNs = 0;

    void reset(int32_t sampleRate = 48000) {
        hasHwTimestamp = false;
        lastQueryNs = 0;
        const int32_t sr = sampleRate > 0 ? sampleRate : 48000;
        nsPerFrame = 1000000000.0 / static_cast<double>(sr);
        filteredOriginNs = 0.0;
        lastHwPos = 0;
        lastHwTimeNs = 0;
    }

    bool shouldQuery(int64_t nowNs) const {
        return !hasHwTimestamp || (nowNs - lastQueryNs) >= kQueryIntervalNs;
    }

    void recordQueryAttempt(int64_t nowNs) {
        lastQueryNs = nowNs;
    }

    bool ingestHwTimestamp(int64_t nowNs, int64_t streamPos, int64_t hwPos, int64_t hwTimeNs) {
        if (hwPos <= 0 || hwTimeNs <= 0) return false;
        const int64_t posDiff = streamPos - hwPos;
        if (posDiff > kMaxAbsPosDeltaFrames || posDiff < -kMaxAbsPosDeltaFrames) {
            return false;
        }
        const double rawOut0Dac = static_cast<double>(hwTimeNs) + static_cast<double>(posDiff) * nsPerFrame;
        const double ahead = rawOut0Dac - static_cast<double>(nowNs);
        if (std::fabs(ahead) > static_cast<double>(kMaxAheadOrBehindNs)) {
            return false;
        }

        const double rawOrigin = static_cast<double>(hwTimeNs) - static_cast<double>(hwPos) * nsPerFrame;
        if (!hasHwTimestamp || std::fabs(rawOrigin - filteredOriginNs) >= static_cast<double>(kSnapDiffNs)) {
            filteredOriginNs = rawOrigin;
        } else {
            filteredOriginNs += kFilterAlpha * (rawOrigin - filteredOriginNs);
        }
        lastHwPos = hwPos;
        lastHwTimeNs = hwTimeNs;
        hasHwTimestamp = true;
        return true;
    }

    int64_t estimateOut0DacNs(int64_t nowNs, int64_t streamPos, int32_t framesPerBurst) const {
        if (hasHwTimestamp) {
            return static_cast<int64_t>(std::llround(filteredOriginNs + static_cast<double>(streamPos) * nsPerFrame));
        }
        const int64_t fallbackBufferFrames = framesPerBurst > 0 ? static_cast<int64_t>(framesPerBurst) * 2 : 192;
        return nowNs + static_cast<int64_t>(std::llround(static_cast<double>(fallbackBufferFrames) * nsPerFrame));
    }
};

/**
 * Native C++ PTP-Lite clock offset & skew estimator using Min-RTT filtering.
 *
 * Sign convention: hostMonoNs ≈ clientMonoNs + clockOffsetNs.
 * Positive skewPpm means Host monotonic clock runs faster than Client clock.
 *
 * Written exclusively by clientUdpLoop; lock-free published snapshot read by
 * Client's Oboe onAudioReady callback and telemetry polling.
 */
class ClockSyncEstimator {
public:
    static constexpr size_t kWindowSize = 40;
    static constexpr size_t kBestCount = 6; // lowest 15% of 40 samples
    static constexpr size_t kLockMinSamples = 6;
    static constexpr int64_t kMaxValidRttNs = 500000000LL; // 500 ms
    static constexpr int64_t kStepSnapOffsetNs = 50000000LL; // 50 ms
    static constexpr uint64_t kMinSkewSpanNs = 1000000000ULL; // 1 s
    static constexpr uint64_t kSmoothSkewSpanNs = 2000000000ULL; // 2 s
    static constexpr double kMaxSkewPpm = 500.0;
    static constexpr double kSkewEmaAlpha = 0.1;
    static constexpr double kOffsetSmoothAlpha = 0.25;
    static constexpr int64_t kMaxExtrapolationCorrectionNs = 5000000LL; // ±5 ms safety clamp
    static constexpr int64_t kMaxExtrapolationAgeNs = 10000000000LL; // 10 s
    static constexpr size_t kPendingSlots = 16;

    static constexpr int32_t kInitialBurstCount = 10;
    static constexpr int64_t kBurstIntervalNs = 50000000LL; // 50 ms
    static constexpr int64_t kSteadyIntervalNs = 250000000LL; // 250 ms

    struct Snapshot {
        bool hasEstimate = false;
        bool locked = false;
        int64_t anchorClientNs = 0;
        int64_t anchorOffsetNs = 0;
        double skewRatio = 0.0; // (host - client) slope in s/s
        double minRttMs = -1.0;
        double skewPpm = 0.0;
        int64_t totalValidSamples = 0;
    };

    void reset() {
        count_ = 0;
        writeIdx_ = 0;
        totalValidSamples_ = 0;
        smoothedOffsetValid_ = false;
        smoothedOffsetRefNs_ = 0.0;
        smoothedOffsetTimeNs_ = 0;
        smoothedSkewRatio_ = 0.0;
        nextSyncSeq_ = 1;
        burstRemaining_ = kInitialBurstCount;
        for (auto& p : pending_) {
            p.valid = false;
            p.seq = 0;
            p.t1Ns = 0;
        }
        publish(Snapshot{});
    }

    uint32_t recordSent(uint64_t t1ClientSendNs) {
        const uint32_t seq = nextSyncSeq_++;
        if (seq == 0) {
            return recordSent(t1ClientSendNs);
        }
        PendingReq& slot = pending_[seq % kPendingSlots];
        slot.valid = true;
        slot.seq = seq;
        slot.t1Ns = t1ClientSendNs;
        return seq;
    }

    int64_t nextPingIntervalNs() {
        if (burstRemaining_ > 0) {
            burstRemaining_ -= 1;
            return kBurstIntervalNs;
        }
        return kSteadyIntervalNs;
    }

    bool onSyncResponse(
        uint32_t seq,
        uint64_t t1EchoNs,
        uint64_t t2HostRecvNs,
        uint64_t t3HostSendNs,
        uint64_t t4ClientRecvNs) {
        const PendingReq& slot = pending_[seq % kPendingSlots];
        if (!slot.valid || slot.seq != seq || slot.t1Ns != t1EchoNs) {
            return false;
        }
        pending_[seq % kPendingSlots].valid = false;
        return ingestSample(t1EchoNs, t2HostRecvNs, t3HostSendNs, t4ClientRecvNs);
    }

    // Direct ingestion helper (also used by unit tests).
    bool ingestSample(
        uint64_t t1ClientSendNs,
        uint64_t t2HostRecvNs,
        uint64_t t3HostSendNs,
        uint64_t t4ClientRecvNs) {
        if (t4ClientRecvNs < t1ClientSendNs || t3HostSendNs < t2HostRecvNs) {
            return false;
        }
        const uint64_t clientElapsed = t4ClientRecvNs - t1ClientSendNs;
        const uint64_t hostTurnaround = t3HostSendNs - t2HostRecvNs;
        if (clientElapsed < hostTurnaround) {
            return false;
        }
        const int64_t rttNs = static_cast<int64_t>(clientElapsed - hostTurnaround);
        if (rttNs < 0 || rttNs >= kMaxValidRttNs) {
            return false;
        }

        // Exact signed offset = ((t2 - t1) + (t3 - t4)) / 2 without int64 overflow.
        const __int128 d1 = static_cast<__int128>(t2HostRecvNs) - static_cast<__int128>(t1ClientSendNs);
        const __int128 d2 = static_cast<__int128>(t3HostSendNs) - static_cast<__int128>(t4ClientRecvNs);
        const int64_t offsetNs = static_cast<int64_t>((d1 + d2) / 2);

        // If offset suddenly jumps > 50 ms against an established lock, reset window cleanly.
        if (smoothedOffsetValid_ && count_ >= kLockMinSamples) {
            const int64_t predNs = predictSmoothedOffset(static_cast<int64_t>(t4ClientRecvNs));
            if (std::llabs(offsetNs - predNs) > kStepSnapOffsetNs && rttNs < 50000000LL) {
                count_ = 0;
                writeIdx_ = 0;
                smoothedOffsetValid_ = false;
                smoothedSkewRatio_ = 0.0;
            }
        }

        Sample& s = window_[writeIdx_];
        s.clientTimeNs = t4ClientRecvNs;
        s.rttNs = rttNs;
        s.offsetNs = offsetNs;
        writeIdx_ = (writeIdx_ + 1) % kWindowSize;
        if (count_ < kWindowSize) {
            count_ += 1;
        }
        totalValidSamples_ += 1;

        recomputeAndPublish(t4ClientRecvNs);
        return true;
    }

    bool loadSnapshot(Snapshot& out) const {
        for (int attempt = 0; attempt < 4; ++attempt) {
            const uint32_t s1 = pubSeq_.load(std::memory_order_acquire);
            if ((s1 & 1u) != 0u) continue;
            Snapshot snap;
            snap.hasEstimate = pubHasEstimate_.load(std::memory_order_relaxed);
            snap.locked = pubLocked_.load(std::memory_order_relaxed);
            snap.anchorClientNs = pubAnchorClientNs_.load(std::memory_order_relaxed);
            snap.anchorOffsetNs = pubAnchorOffsetNs_.load(std::memory_order_relaxed);
            snap.skewRatio = pubSkewRatio_.load(std::memory_order_relaxed);
            snap.minRttMs = pubMinRttMs_.load(std::memory_order_relaxed);
            snap.skewPpm = pubSkewPpm_.load(std::memory_order_relaxed);
            snap.totalValidSamples = pubTotalSamples_.load(std::memory_order_relaxed);
            std::atomic_thread_fence(std::memory_order_acquire);
            const uint32_t s2 = pubSeq_.load(std::memory_order_relaxed);
            if (s1 == s2) {
                out = snap;
                return true;
            }
        }
        return false;
    }

    static int64_t estimateOffsetAt(const Snapshot& snap, int64_t clientMonoNs) {
        if (!snap.hasEstimate) return 0;
        const int64_t dt = std::clamp<int64_t>(
            clientMonoNs - snap.anchorClientNs,
            -kMaxExtrapolationAgeNs,
            kMaxExtrapolationAgeNs);
        const int64_t corr = std::clamp<int64_t>(
            static_cast<int64_t>(std::llround(snap.skewRatio * static_cast<double>(dt))),
            -kMaxExtrapolationCorrectionNs,
            kMaxExtrapolationCorrectionNs);
        return snap.anchorOffsetNs + corr;
    }

    bool estimateOffsetNs(int64_t clientMonoNs, int64_t& outOffsetNs, bool& outLocked) const {
        Snapshot snap;
        if (!loadSnapshot(snap) || !snap.hasEstimate) {
            outOffsetNs = 0;
            outLocked = false;
            return false;
        }
        outOffsetNs = estimateOffsetAt(snap, clientMonoNs);
        outLocked = snap.locked;
        return true;
    }

private:
    struct PendingReq {
        bool valid = false;
        uint32_t seq = 0;
        uint64_t t1Ns = 0;
    };

    struct Sample {
        uint64_t clientTimeNs = 0;
        int64_t rttNs = 0;
        int64_t offsetNs = 0;
    };

    int64_t predictSmoothedOffset(int64_t clientMonoNs) const {
        const int64_t dt = std::clamp<int64_t>(
            clientMonoNs - smoothedOffsetTimeNs_,
            -kMaxExtrapolationAgeNs,
            kMaxExtrapolationAgeNs);
        const double corr = std::clamp(
            smoothedSkewRatio_ * static_cast<double>(dt),
            -static_cast<double>(kMaxExtrapolationCorrectionNs),
            static_cast<double>(kMaxExtrapolationCorrectionNs));
        return static_cast<int64_t>(std::llround(smoothedOffsetRefNs_ + corr));
    }

    void recomputeAndPublish(uint64_t latestClientNs) {
        if (count_ == 0) return;

        std::array<Sample, kWindowSize> sorted{};
        for (size_t i = 0; i < count_; ++i) {
            sorted[i] = window_[i];
        }
        const size_t keep = (count_ >= kWindowSize)
            ? kBestCount
            : std::max<size_t>(1, std::min<size_t>(kBestCount, (count_ * 15 + 99) / 100));

        std::partial_sort(
            sorted.begin(),
            sorted.begin() + static_cast<std::ptrdiff_t>(keep),
            sorted.begin() + static_cast<std::ptrdiff_t>(count_),
            [](const Sample& a, const Sample& b) { return a.rttNs < b.rttNs; });

        const int64_t minRttNs = sorted[0].rttNs;
        const int64_t outlierCapNs = std::max<int64_t>(minRttNs * 4, minRttNs + 10000000LL);
        size_t effectiveKeep = 1;
        while (effectiveKeep < keep && sorted[effectiveKeep].rttNs <= outlierCapNs) {
            effectiveKeep += 1;
        }

        // Center time and offset around sample 0 of the best set for numerical precision.
        const uint64_t t0 = sorted[0].clientTimeNs;
        const int64_t o0 = sorted[0].offsetNs;
        double sumT = 0.0;
        double sumO = 0.0;
        uint64_t minT = sorted[0].clientTimeNs;
        uint64_t maxT = sorted[0].clientTimeNs;
        for (size_t i = 0; i < effectiveKeep; ++i) {
            const double dt = static_cast<double>(
                static_cast<__int128>(sorted[i].clientTimeNs) - static_cast<__int128>(t0));
            const double dOff = static_cast<double>(
                static_cast<__int128>(sorted[i].offsetNs) - static_cast<__int128>(o0));
            sumT += dt;
            sumO += dOff;
            minT = std::min(minT, sorted[i].clientTimeNs);
            maxT = std::max(maxT, sorted[i].clientTimeNs);
        }
        const double meanT = sumT / static_cast<double>(effectiveKeep);
        const double meanO = sumO / static_cast<double>(effectiveKeep);
        const int64_t refClientNs = static_cast<int64_t>(t0) + static_cast<int64_t>(std::llround(meanT));
        const double candidateRefOffset = static_cast<double>(o0) + meanO;

        const uint64_t spanNs = maxT >= minT ? (maxT - minT) : 0ULL;
        if (effectiveKeep >= 2 && spanNs >= kMinSkewSpanNs) {
            double num = 0.0;
            double den = 0.0;
            for (size_t i = 0; i < effectiveKeep; ++i) {
                const double x = static_cast<double>(
                    static_cast<__int128>(sorted[i].clientTimeNs) - static_cast<__int128>(t0)) - meanT;
                const double y = static_cast<double>(
                    static_cast<__int128>(sorted[i].offsetNs) - static_cast<__int128>(o0)) - meanO;
                num += x * y;
                den += x * x;
            }
            if (den > 1.0) {
                const double rawSkew = std::clamp(num / den, -kMaxSkewPpm * 1e-6, kMaxSkewPpm * 1e-6);
                if (spanNs >= kSmoothSkewSpanNs) {
                    smoothedSkewRatio_ += kSkewEmaAlpha * (rawSkew - smoothedSkewRatio_);
                } else {
                    smoothedSkewRatio_ = rawSkew;
                }
            }
        }

        // Evaluate candidate offset at latestClientNs so offset smoothing stays aligned across time.
        const double dtToLatest = static_cast<double>(
            static_cast<__int128>(latestClientNs) - static_cast<__int128>(refClientNs));
        const double candidateAtLatest = candidateRefOffset + smoothedSkewRatio_ * dtToLatest;

        if (!smoothedOffsetValid_) {
            smoothedOffsetRefNs_ = candidateAtLatest;
            smoothedOffsetTimeNs_ = static_cast<int64_t>(latestClientNs);
            smoothedOffsetValid_ = true;
        } else {
            const double predicted = static_cast<double>(predictSmoothedOffset(static_cast<int64_t>(latestClientNs)));
            const double err = candidateAtLatest - predicted;
            if (std::fabs(err) >= static_cast<double>(kStepSnapOffsetNs)) {
                smoothedOffsetRefNs_ = candidateAtLatest;
            } else {
                smoothedOffsetRefNs_ = predicted + kOffsetSmoothAlpha * err;
            }
            smoothedOffsetTimeNs_ = static_cast<int64_t>(latestClientNs);
        }

        Snapshot snap;
        snap.hasEstimate = true;
        snap.locked = count_ >= kLockMinSamples;
        snap.anchorClientNs = smoothedOffsetTimeNs_;
        snap.anchorOffsetNs = static_cast<int64_t>(std::llround(smoothedOffsetRefNs_));
        snap.skewRatio = smoothedSkewRatio_;
        snap.minRttMs = static_cast<double>(minRttNs) / 1e6;
        snap.skewPpm = smoothedSkewRatio_ * 1e6;
        snap.totalValidSamples = totalValidSamples_;
        publish(snap);
    }

    void publish(const Snapshot& snap) {
        const uint32_t s = pubSeq_.load(std::memory_order_relaxed);
        pubSeq_.store(s + 1u, std::memory_order_release);
        pubHasEstimate_.store(snap.hasEstimate, std::memory_order_relaxed);
        pubLocked_.store(snap.locked, std::memory_order_relaxed);
        pubAnchorClientNs_.store(snap.anchorClientNs, std::memory_order_relaxed);
        pubAnchorOffsetNs_.store(snap.anchorOffsetNs, std::memory_order_relaxed);
        pubSkewRatio_.store(snap.skewRatio, std::memory_order_relaxed);
        pubMinRttMs_.store(snap.minRttMs, std::memory_order_relaxed);
        pubSkewPpm_.store(snap.skewPpm, std::memory_order_relaxed);
        pubTotalSamples_.store(snap.totalValidSamples, std::memory_order_relaxed);
        pubSeq_.store(s + 2u, std::memory_order_release);
    }

    std::array<PendingReq, kPendingSlots> pending_{};
    std::array<Sample, kWindowSize> window_{};
    size_t count_ = 0;
    size_t writeIdx_ = 0;
    int64_t totalValidSamples_ = 0;
    uint32_t nextSyncSeq_ = 1;
    int32_t burstRemaining_ = kInitialBurstCount;

    bool smoothedOffsetValid_ = false;
    double smoothedOffsetRefNs_ = 0.0;
    int64_t smoothedOffsetTimeNs_ = 0;
    double smoothedSkewRatio_ = 0.0;

    std::atomic<uint32_t> pubSeq_{0};
    std::atomic<bool> pubHasEstimate_{false};
    std::atomic<bool> pubLocked_{false};
    std::atomic<int64_t> pubAnchorClientNs_{0};
    std::atomic<int64_t> pubAnchorOffsetNs_{0};
    std::atomic<double> pubSkewRatio_{0.0};
    std::atomic<double> pubMinRttMs_{-1.0};
    std::atomic<double> pubSkewPpm_{0.0};
    std::atomic<int64_t> pubTotalSamples_{0};
};

} // namespace syncbeat
