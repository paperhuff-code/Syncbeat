#pragma once

#include "AudioDsp.h"
#include "AudioProtocol.h"
#include "ClientPlayoutController.h"
#include "ClockSync.h"
#include "JitterBuffer.h"
#include "PacketHistoryRing.h"
#include "SpscRingBuffer.h"
#include "TimestampedAudioQueue.h"

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <netinet/in.h>
#include <string>
#include <thread>

#include <oboe/Oboe.h>

namespace syncbeat {

class AudioEngine {
public:
    static constexpr int32_t kTargetSampleRate = 48000;
    static constexpr int32_t kChannelCount = 2;
    static constexpr size_t kChunkBytes = kAudioPayloadBytes; // 240 stereo frames * 4 bytes (5 ms)

    static constexpr int32_t kFlagPrimed = 1 << 0;
    static constexpr int32_t kFlagPipeEnded = 1 << 1;
    static constexpr int32_t kFlagStreamDisconnected = 1 << 2;
    static constexpr int32_t kFlagClockLocked = 1 << 3;

    static constexpr size_t kTelemetryDoublesSize = 7;
    static constexpr size_t kTelemetryLongsSize = 27;

    enum class Mode : int32_t {
        Idle = 0,
        Capture = 1,
        TestBeat = 2,
        ClientReceive = 3,
    };

    AudioEngine();
    ~AudioEngine();

    AudioEngine(const AudioEngine&) = delete;
    AudioEngine& operator=(const AudioEngine&) = delete;

    // Takes ownership of pipeReadFd (closes it on failure or stop()).
    // Returns 0 (oboe::Result::OK) on success, or negative Oboe Result code on failure.
    int32_t startCapturePlayback(int pipeReadFd);
    int32_t reopenOutputStream();
    int32_t startTestBeat();
    void stop();

    // Host UDP streaming, peer SYNC_REQ echoing, and NACK retransmission control.
    int32_t startHostUdp(int preferredPort);
    void setHostSessionId(uint32_t sessionId);
    bool setHostUdpTarget(uint32_t sessionId, const char* clientIp, int clientUdpPort);
    // Clears active audio streaming target/session while keeping peerClientIp_ alive for SYNC_REQ replies.
    void clearHostUdpTarget();
    void stopHostUdp();

    // Client UDP receive, PTP-Lite clock sync, and time-aligned playback control.
    int32_t prepareClientUdp(int preferredPort);
    int32_t getClientUdpFd() const;
    bool startClientUdpSession(const char* hostIp, int hostUdpPort);
    void stopClientUdpSession();
    int32_t startClientPlayback(const char* hostIp, int hostUdpPort, uint32_t sessionId);
    void stopClientPlayback();
    void closeClientUdp();
    void setManualOffsetMs(float offsetMs);

    std::string getStreamInfo() const;

    // outDoubles length >= 7:
    //   [rmsAmplitude, rmsDb, minRttMs, clockSkewPpm, syncErrorMs, resampleRatio, manualOffsetMs]
    // outLongs length >= 27:
    //   0..10: [totalFrames, nonZeroFrames, elapsedMs, bufferFillFrames, xRunCount,
    //           sampleRate, framesPerBurst, overflowDroppedFrames, reprimeCount,
    //           trimCount, lastErrorCode]
    //  11..21: [packetsSent, packetsReceived, packetsMissingDetected, packetsRecoveredNack,
    //           packetsUnrecoveredDropped, nackRequests, nackPacketsResent,
    //           outOfOrderPackets, lateOrDuplicatePackets, udpSendErrOrHeldPkts, activeSessionId]
    //  22..26: [clockOffsetNs, clockSyncSamples, coarseSnapCount, dacTimestampValid, hostSyncRespSent]
    // Returns flags bitmask (kFlagPrimed | kFlagPipeEnded | kFlagStreamDisconnected | kFlagClockLocked).
    int32_t getTelemetry(double* outDoubles, int64_t* outLongs) const;

private:
    class DataCallback : public oboe::AudioStreamDataCallback {
    public:
        explicit DataCallback(AudioEngine& engine) : engine_(engine) {}
        oboe::DataCallbackResult onAudioReady(
            oboe::AudioStream* oboeStream,
            void* audioData,
            int32_t numFrames) override;

    private:
        AudioEngine& engine_;
    };

    class ErrorCallback : public oboe::AudioStreamErrorCallback {
    public:
        explicit ErrorCallback(AudioEngine& engine) : engine_(engine) {}
        void onErrorAfterClose(oboe::AudioStream* oboeStream, oboe::Result error) override;

    private:
        AudioEngine& engine_;
    };

    int32_t openAndStartStream();
    void stopInternal();
    void stopHostUdpInternal();
    void stopClientUdpSessionInternal();
    void closeClientUdpInternal();
    void resetHostClockAnchors(bool bumpEpoch);

    void pipeReaderLoop(int pipeReadFd, int stopEventFd);
    void testBeatLoop(int stopEventFd);
    void emitHostChunk(const int16_t* stereoSamples, int32_t frames);
    void nackListenerLoop(int udpFd, int stopEventFd);
    void clientUdpLoop(int udpFd, int stopEventFd, sockaddr_in hostAddr);
    void sendSyncReq(int udpFd, const sockaddr_in& hostAddr, uint32_t sessionId);
    void sendNackBatch(int udpFd, const sockaddr_in& hostAddr, uint32_t sessionId, const std::vector<uint32_t>& seqs);
    void publishJitterStats();
    void drainUdpSocket(int udpFd);

    void updatePcmTelemetry(const int16_t* stereoSamples, int32_t frames);
    void resetTelemetry();
    void resetNetworkTelemetry();
    static int64_t monotonicNowNs();
    static int createBoundUdpSocket(int preferredPort, int rcvBufBytes, int sndBufBytes, int& outBoundPort);

    std::mutex lifecycleMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::shared_ptr<DataCallback> dataCallback_;
    std::shared_ptr<ErrorCallback> errorCallback_;

    // Active Host audio producer thread (pipeReaderLoop or testBeatLoop).
    std::thread workerThread_;
    int pipeReadFd_ = -1;
    int stopEventFd_ = -1;
    std::atomic<bool> workerRunning_{false};

    // Host UDP sender + NACK/SYNC_REQ listener (lifetime spans TCP connection / pairing).
    mutable std::mutex hostUdpMutex_;
    std::thread nackListenerThread_;
    int hostUdpFd_ = -1;
    int hostUdpPort_ = 0;
    int hostUdpStopEventFd_ = -1;
    std::atomic<bool> nackListenerRunning_{false};
    bool hasPeerClient_ = false;
    uint32_t peerClientIp_ = 0; // Network-order IPv4 kept for entire TCP connection (SYNC_REQ even when idle).
    bool hasClientTarget_ = false;
    sockaddr_in clientAddr_{};
    uint32_t hostSessionId_ = 0;
    uint32_t hostSeq_ = 0;
    PacketHistoryRing packetHistory_;

    // Host DAC timeline state (callback-thread tracker + lock-free SeqLock anchor + producer smoother).
    DacTimestampTracker hostDacTs_;
    DacAnchorSeqLock hostDacAnchor_;
    std::atomic<uint32_t> hostTimelineEpoch_{0};
    uint32_t producerTimelineEpoch_ = 0;
    bool hasSmoothedHostPlay_ = false;
    double smoothedHostPlayNs_ = 0.0;
    std::atomic<bool> hostDacTsValid_{false};
    std::atomic<int64_t> syncResponsesSent_{0};

    // Client UDP socket & connection-scoped receiver/PTP-Lite thread.
    mutable std::mutex clientUdpMutex_;
    std::thread clientUdpThread_;
    int clientUdpFd_ = -1;
    int clientUdpPort_ = 0;
    int clientUdpStopEventFd_ = -1;
    std::atomic<bool> clientUdpRunning_{false};

    // Synchronizes clientAudioActive_, jitterBuffer_, and clientPlayoutQueue_.reset()
    // ONLY between clientUdpLoop and start/stopClientPlayback (NEVER locked inside onAudioReady).
    std::mutex clientUdpStateMutex_;
    bool clientAudioActive_ = false;
    uint32_t clientAudioSessionId_ = 0;
    JitterBuffer jitterBuffer_;
    TimestampedAudioQueue clientPlayoutQueue_;

    // Client clock sync, callback-thread DAC tracker, and PI+Hermite playout controller.
    ClockSyncEstimator clockSync_;
    DacTimestampTracker clientDacTs_;
    ClientPlayoutController clientPlayout_;
    std::atomic<bool> clientDacTsValid_{false};
    std::atomic<int64_t> manualOffsetNs_{0};

    // Host ring buffer & delay controller.
    SpscRingBuffer ringBuffer_;
    DelayController delayController_;
    TestBeatGenerator testBeat_;

    std::atomic<int32_t> mode_{static_cast<int32_t>(Mode::Idle)};
    std::atomic<int64_t> activeSessionId_{0};
    std::atomic<int64_t> startMonotonicNs_{0};

    std::atomic<double> rmsAmplitude_{0.0};
    std::atomic<double> rmsDb_{-96.0};
    std::atomic<int64_t> totalFrames_{0};
    std::atomic<int64_t> nonZeroFrames_{0};
    std::atomic<int64_t> overflowDroppedFrames_{0};

    std::atomic<int64_t> actualSampleRate_{0};
    std::atomic<int64_t> framesPerBurst_{0};
    std::atomic<int64_t> lastXRunCount_{0};
    std::atomic<bool> pipeEnded_{false};
    std::atomic<bool> streamDisconnected_{false};
    std::atomic<int64_t> lastErrorCode_{0};

    // Network telemetry (atomics so getTelemetry() is lock-free).
    std::atomic<int64_t> packetsSent_{0};
    std::atomic<int64_t> udpSendErrors_{0};
    std::atomic<int64_t> nackRequestsReceived_{0};
    std::atomic<int64_t> nackPacketsResent_{0};

    std::atomic<int64_t> packetsReceived_{0};
    std::atomic<int64_t> packetsMissingDetected_{0};
    std::atomic<int64_t> packetsRecoveredNack_{0};
    std::atomic<int64_t> packetsUnrecoveredDropped_{0};
    std::atomic<int64_t> nackRequestsSent_{0};
    std::atomic<int64_t> outOfOrderPackets_{0};
    std::atomic<int64_t> lateOrDuplicatePackets_{0};
    std::atomic<int64_t> jitterHeldPackets_{0};

    mutable std::mutex infoMutex_;
    std::string streamInfo_ = "Idle";
};

} // namespace syncbeat
