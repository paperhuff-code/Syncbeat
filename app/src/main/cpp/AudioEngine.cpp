#include "AudioEngine.h"

#include <android/log.h>
#include <arpa/inet.h>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sstream>
#include <sys/eventfd.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include <vector>

namespace syncbeat {

namespace {
constexpr const char* kTag = "SyncBeatNative";
constexpr double kFullScale = 32768.0;
constexpr double kDbFloor = -96.0;
constexpr int64_t kChunkDurationNs = 5000000LL; // 5 ms
constexpr double kNsPerFrame48k = 1000000000.0 / 48000.0;
constexpr int64_t kMaxTestBeatLagNs = 25000000LL; // 25 ms
constexpr int kHostUdpSndBufBytes = 128 * 1024;
constexpr int kClientUdpRcvBufBytes = 256 * 1024;
constexpr int kMaxDrainDatagrams = 512;
constexpr double kHostPlaySmoothAlpha = 0.05;
constexpr double kHostPlaySnapThresholdNs = 15000000.0; // 15 ms
constexpr float kMinManualOffsetMs = -150.0f;
constexpr float kMaxManualOffsetMs = 150.0f;
} // namespace

AudioEngine::AudioEngine()
    : dataCallback_(std::make_shared<DataCallback>(*this)),
      errorCallback_(std::make_shared<ErrorCallback>(*this)) {
    testBeat_.configure(kTargetSampleRate);
    hostDacTs_.reset(kTargetSampleRate);
    clientDacTs_.reset(kTargetSampleRate);
}

AudioEngine::~AudioEngine() {
    stop();
    stopHostUdp();
    closeClientUdp();
}

int64_t AudioEngine::monotonicNowNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

int AudioEngine::createBoundUdpSocket(int preferredPort, int rcvBufBytes, int sndBufBytes, int& outBoundPort) {
    outBoundPort = 0;
    auto tryBind = [&](int port) -> int {
        const int fd = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_UDP);
        if (fd < 0) return -1;

        const int reuse = 1;
        ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
        if (rcvBufBytes > 0) {
            ::setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvBufBytes, sizeof(rcvBufBytes));
        }
        if (sndBufBytes > 0) {
            ::setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndBufBytes, sizeof(sndBufBytes));
        }

        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_ANY); // Wildcard so Wi-Fi and Mobile Hotspot both work.
        addr.sin_port = htons(static_cast<uint16_t>(port));

        if (::bind(fd, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) != 0) {
            ::close(fd);
            return -1;
        }

        sockaddr_in bound{};
        socklen_t boundLen = sizeof(bound);
        if (::getsockname(fd, reinterpret_cast<sockaddr*>(&bound), &boundLen) == 0) {
            outBoundPort = ntohs(bound.sin_port);
        }
        return fd;
    };

    int fd = preferredPort > 0 ? tryBind(preferredPort) : -1;
    if (fd < 0) {
        fd = tryBind(0);
    }
    if (fd >= 0) {
        const int flags = ::fcntl(fd, F_GETFL, 0);
        if (flags >= 0) {
            ::fcntl(fd, F_SETFL, flags | O_NONBLOCK);
        }
    }
    return fd;
}

void AudioEngine::resetHostClockAnchors(bool bumpEpoch) {
    hostDacTs_.reset(kTargetSampleRate);
    hostDacAnchor_.reset();
    hostDacTsValid_.store(false, std::memory_order_relaxed);
    if (bumpEpoch) {
        hostTimelineEpoch_.fetch_add(1, std::memory_order_release);
    } else {
        hasSmoothedHostPlay_ = false;
        smoothedHostPlayNs_ = 0.0;
        producerTimelineEpoch_ = hostTimelineEpoch_.load(std::memory_order_acquire);
    }
}

void AudioEngine::resetTelemetry() {
    rmsAmplitude_.store(0.0, std::memory_order_relaxed);
    rmsDb_.store(kDbFloor, std::memory_order_relaxed);
    totalFrames_.store(0, std::memory_order_relaxed);
    nonZeroFrames_.store(0, std::memory_order_relaxed);
    overflowDroppedFrames_.store(0, std::memory_order_relaxed);
    lastXRunCount_.store(0, std::memory_order_relaxed);
    pipeEnded_.store(false, std::memory_order_relaxed);
    streamDisconnected_.store(false, std::memory_order_relaxed);
    lastErrorCode_.store(0, std::memory_order_relaxed);
    startMonotonicNs_.store(monotonicNowNs(), std::memory_order_relaxed);
}

void AudioEngine::resetNetworkTelemetry() {
    packetsSent_.store(0, std::memory_order_relaxed);
    udpSendErrors_.store(0, std::memory_order_relaxed);
    nackRequestsReceived_.store(0, std::memory_order_relaxed);
    nackPacketsResent_.store(0, std::memory_order_relaxed);

    packetsReceived_.store(0, std::memory_order_relaxed);
    packetsMissingDetected_.store(0, std::memory_order_relaxed);
    packetsRecoveredNack_.store(0, std::memory_order_relaxed);
    packetsUnrecoveredDropped_.store(0, std::memory_order_relaxed);
    nackRequestsSent_.store(0, std::memory_order_relaxed);
    outOfOrderPackets_.store(0, std::memory_order_relaxed);
    lateOrDuplicatePackets_.store(0, std::memory_order_relaxed);
    jitterHeldPackets_.store(0, std::memory_order_relaxed);
}

int32_t AudioEngine::startCapturePlayback(int pipeReadFd) {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    stopInternal();

    if (pipeReadFd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Invalid pipe read fd: %d", pipeReadFd);
        return static_cast<int32_t>(oboe::Result::ErrorInvalidHandle);
    }

    const int flags = ::fcntl(pipeReadFd, F_GETFL, 0);
    if (flags >= 0) {
        ::fcntl(pipeReadFd, F_SETFL, flags | O_NONBLOCK);
    }

    const int stopEventFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (stopEventFd < 0) {
        const int err = errno;
        __android_log_print(ANDROID_LOG_ERROR, kTag, "eventfd failed: errno=%d", err);
        ::close(pipeReadFd);
        return static_cast<int32_t>(oboe::Result::ErrorInternal);
    }

    ringBuffer_.reset();
    delayController_.configure(DelayController::kTargetDelayFrames, DelayController::kMaxBufferFrames);
    delayController_.reset();
    resetHostClockAnchors(false);
    resetTelemetry();
    resetNetworkTelemetry();
    mode_.store(static_cast<int32_t>(Mode::Capture), std::memory_order_release);

    const int32_t openResult = openAndStartStream();
    if (openResult != static_cast<int32_t>(oboe::Result::OK)) {
        mode_.store(static_cast<int32_t>(Mode::Idle), std::memory_order_release);
        ::close(stopEventFd);
        ::close(pipeReadFd);
        return openResult;
    }

    pipeReadFd_ = pipeReadFd;
    stopEventFd_ = stopEventFd;
    workerRunning_.store(true, std::memory_order_release);
    workerThread_ = std::thread(&AudioEngine::pipeReaderLoop, this, pipeReadFd_, stopEventFd_);
    return static_cast<int32_t>(oboe::Result::OK);
}

int32_t AudioEngine::reopenOutputStream() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    const auto currentMode = static_cast<Mode>(mode_.load(std::memory_order_acquire));
    if (currentMode != Mode::Capture && currentMode != Mode::ClientReceive) {
        return static_cast<int32_t>(oboe::Result::ErrorInvalidState);
    }

    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }

    // Clear stale disconnect flag and reset DAC timestamp anchors before opening replacement stream.
    streamDisconnected_.store(false, std::memory_order_release);
    lastErrorCode_.store(0, std::memory_order_relaxed);
    lastXRunCount_.store(0, std::memory_order_relaxed);
    if (currentMode == Mode::Capture) {
        resetHostClockAnchors(true);
    } else if (currentMode == Mode::ClientReceive) {
        clientDacTs_.reset(kTargetSampleRate);
        clientDacTsValid_.store(false, std::memory_order_relaxed);
        clientPlayout_.onStreamReopened();
    }

    const int32_t openResult = openAndStartStream();
    if (openResult != static_cast<int32_t>(oboe::Result::OK)) {
        std::lock_guard<std::mutex> infoLock(infoMutex_);
        streamInfo_ = "Reopen failed (" + std::to_string(openResult) + ")";
    }
    return openResult;
}

int32_t AudioEngine::startTestBeat() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    stopInternal();

    const int stopEventFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (stopEventFd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "eventfd failed for TestBeat: errno=%d", errno);
        return static_cast<int32_t>(oboe::Result::ErrorInternal);
    }

    testBeat_.configure(kTargetSampleRate);
    testBeat_.resetPhase();
    ringBuffer_.reset();
    delayController_.configure(DelayController::kTargetDelayFrames, DelayController::kMaxBufferFrames);
    delayController_.reset();
    resetHostClockAnchors(false);
    resetTelemetry();
    resetNetworkTelemetry();
    mode_.store(static_cast<int32_t>(Mode::TestBeat), std::memory_order_release);

    const int32_t openResult = openAndStartStream();
    if (openResult != static_cast<int32_t>(oboe::Result::OK)) {
        mode_.store(static_cast<int32_t>(Mode::Idle), std::memory_order_release);
        ::close(stopEventFd);
        return openResult;
    }

    stopEventFd_ = stopEventFd;
    workerRunning_.store(true, std::memory_order_release);
    workerThread_ = std::thread(&AudioEngine::testBeatLoop, this, stopEventFd_);
    return static_cast<int32_t>(oboe::Result::OK);
}

void AudioEngine::stop() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    stopInternal();
}

void AudioEngine::stopInternal() {
    // Signal and join any active Host producer thread first so its fds are closed cleanly.
    workerRunning_.store(false, std::memory_order_release);
    if (stopEventFd_ >= 0) {
        const uint64_t wake = 1;
        const ssize_t ignored = ::write(stopEventFd_, &wake, sizeof(wake));
        (void)ignored;
    }
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    if (pipeReadFd_ >= 0) {
        ::close(pipeReadFd_);
        pipeReadFd_ = -1;
    }
    if (stopEventFd_ >= 0) {
        ::close(stopEventFd_);
        stopEventFd_ = -1;
    }

    // Stop and close the Oboe stream without holding any mutex taken by onAudioReady.
    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }

    mode_.store(static_cast<int32_t>(Mode::Idle), std::memory_order_release);
    ringBuffer_.reset();
    delayController_.reset();
    resetHostClockAnchors(false);
    clientDacTs_.reset(kTargetSampleRate);
    clientDacTsValid_.store(false, std::memory_order_relaxed);
    actualSampleRate_.store(0, std::memory_order_relaxed);
    framesPerBurst_.store(0, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> infoLock(infoMutex_);
        streamInfo_ = "Idle";
    }
}

int32_t AudioEngine::startHostUdp(int preferredPort) {
    std::lock_guard<std::mutex> lock(hostUdpMutex_);
    if (hostUdpFd_ >= 0) {
        return hostUdpPort_;
    }

    int boundPort = 0;
    const int udpFd = createBoundUdpSocket(preferredPort, 64 * 1024, kHostUdpSndBufBytes, boundPort);
    if (udpFd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to bind Host UDP socket (pref=%d, errno=%d)", preferredPort, errno);
        return -1;
    }

    const int stopFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (stopFd < 0) {
        ::close(udpFd);
        return -1;
    }

    hostUdpFd_ = udpFd;
    hostUdpPort_ = boundPort;
    hostUdpStopEventFd_ = stopFd;
    syncResponsesSent_.store(0, std::memory_order_relaxed);
    nackListenerRunning_.store(true, std::memory_order_release);
    nackListenerThread_ = std::thread(&AudioEngine::nackListenerLoop, this, udpFd, stopFd);
    __android_log_print(ANDROID_LOG_INFO, kTag, "Host UDP bound on 0.0.0.0:%d", boundPort);
    return boundPort;
}

void AudioEngine::setHostSessionId(uint32_t sessionId) {
    std::lock_guard<std::mutex> lock(hostUdpMutex_);
    if (hostSessionId_ != sessionId) {
        hostSessionId_ = sessionId;
        hostSeq_ = 0;
        packetHistory_.clear();
        activeSessionId_.store(static_cast<int64_t>(sessionId), std::memory_order_relaxed);
    }
}

bool AudioEngine::setHostUdpTarget(uint32_t sessionId, const char* clientIp, int clientUdpPort) {
    if (clientIp == nullptr || clientUdpPort <= 0 || clientUdpPort > 65535) {
        return false;
    }

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(clientUdpPort));
    if (::inet_pton(AF_INET, clientIp, &addr.sin_addr) != 1) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Invalid Client IPv4: %s", clientIp);
        return false;
    }

    std::lock_guard<std::mutex> lock(hostUdpMutex_);
    if (sessionId != 0 && hostSessionId_ != sessionId) {
        hostSessionId_ = sessionId;
        hostSeq_ = 0;
        packetHistory_.clear();
        activeSessionId_.store(static_cast<int64_t>(sessionId), std::memory_order_relaxed);
    }
    hasPeerClient_ = true;
    peerClientIp_ = addr.sin_addr.s_addr;
    clientAddr_ = addr;
    hasClientTarget_ = true;
    __android_log_print(ANDROID_LOG_INFO, kTag, "Host UDP target set: %s:%d (session=%u)", clientIp, clientUdpPort, hostSessionId_);
    return true;
}

void AudioEngine::clearHostUdpTarget() {
    std::lock_guard<std::mutex> lock(hostUdpMutex_);
    // Stop audio UDP sending and clear packet history, while preserving peerClientIp_
    // so SYNC_REQ pings continue to receive immediate replies while Host is idle.
    hasClientTarget_ = false;
    std::memset(&clientAddr_, 0, sizeof(clientAddr_));
    hostSessionId_ = 0;
    hostSeq_ = 0;
    packetHistory_.clear();
    activeSessionId_.store(0, std::memory_order_relaxed);
}

void AudioEngine::stopHostUdp() {
    stopHostUdpInternal();
}

void AudioEngine::stopHostUdpInternal() {
    int fdToClose = -1;
    int stopFdToClose = -1;
    std::thread threadToJoin;

    {
        std::lock_guard<std::mutex> lock(hostUdpMutex_);
        nackListenerRunning_.store(false, std::memory_order_release);
        hasPeerClient_ = false;
        peerClientIp_ = 0;
        hasClientTarget_ = false;
        std::memset(&clientAddr_, 0, sizeof(clientAddr_));
        hostSessionId_ = 0;
        hostSeq_ = 0;
        packetHistory_.clear();
        activeSessionId_.store(0, std::memory_order_relaxed);

        if (hostUdpStopEventFd_ >= 0) {
            const uint64_t wake = 1;
            const ssize_t ignored = ::write(hostUdpStopEventFd_, &wake, sizeof(wake));
            (void)ignored;
        }
        threadToJoin = std::move(nackListenerThread_);
        fdToClose = hostUdpFd_;
        stopFdToClose = hostUdpStopEventFd_;
        hostUdpFd_ = -1;
        hostUdpStopEventFd_ = -1;
        hostUdpPort_ = 0;
    }

    if (threadToJoin.joinable()) {
        threadToJoin.join();
    }
    if (fdToClose >= 0) {
        ::close(fdToClose);
    }
    if (stopFdToClose >= 0) {
        ::close(stopFdToClose);
    }
}

int32_t AudioEngine::prepareClientUdp(int preferredPort) {
    std::lock_guard<std::mutex> lock(clientUdpMutex_);
    if (clientUdpFd_ >= 0) {
        return clientUdpPort_;
    }

    int boundPort = 0;
    const int udpFd = createBoundUdpSocket(preferredPort, kClientUdpRcvBufBytes, 64 * 1024, boundPort);
    if (udpFd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to bind Client UDP socket (pref=%d, errno=%d)", preferredPort, errno);
        return -1;
    }

    clientUdpFd_ = udpFd;
    clientUdpPort_ = boundPort;
    __android_log_print(ANDROID_LOG_INFO, kTag, "Client UDP bound on 0.0.0.0:%d", boundPort);
    return boundPort;
}

int32_t AudioEngine::getClientUdpFd() const {
    std::lock_guard<std::mutex> lock(clientUdpMutex_);
    return clientUdpFd_;
}

bool AudioEngine::startClientUdpSession(const char* hostIp, int hostUdpPort) {
    if (hostIp == nullptr || hostUdpPort <= 0 || hostUdpPort > 65535) {
        return false;
    }

    sockaddr_in hostAddr{};
    hostAddr.sin_family = AF_INET;
    hostAddr.sin_port = htons(static_cast<uint16_t>(hostUdpPort));
    if (::inet_pton(AF_INET, hostIp, &hostAddr.sin_addr) != 1) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Invalid Host IPv4: %s", hostIp);
        return false;
    }

    stopClientUdpSessionInternal();

    std::lock_guard<std::mutex> lock(clientUdpMutex_);
    if (clientUdpFd_ < 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "startClientUdpSession called before prepareClientUdp");
        return false;
    }

    const int stopEventFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (stopEventFd < 0) {
        return false;
    }

    drainUdpSocket(clientUdpFd_);
    clockSync_.reset();
    clientUdpStopEventFd_ = stopEventFd;
    clientUdpRunning_.store(true, std::memory_order_release);
    clientUdpThread_ = std::thread(&AudioEngine::clientUdpLoop, this, clientUdpFd_, stopEventFd, hostAddr);
    __android_log_print(ANDROID_LOG_INFO, kTag, "Client UDP/PTP-Lite session started -> %s:%d", hostIp, hostUdpPort);
    return true;
}

void AudioEngine::stopClientUdpSession() {
    stopClientPlayback();
    stopClientUdpSessionInternal();
}

void AudioEngine::stopClientUdpSessionInternal() {
    std::thread threadToJoin;
    int stopFdToClose = -1;

    {
        std::lock_guard<std::mutex> lock(clientUdpMutex_);
        clientUdpRunning_.store(false, std::memory_order_release);
        if (clientUdpStopEventFd_ >= 0) {
            const uint64_t wake = 1;
            const ssize_t ignored = ::write(clientUdpStopEventFd_, &wake, sizeof(wake));
            (void)ignored;
        }
        threadToJoin = std::move(clientUdpThread_);
        stopFdToClose = clientUdpStopEventFd_;
        clientUdpStopEventFd_ = -1;
    }

    if (threadToJoin.joinable()) {
        threadToJoin.join();
    }
    if (stopFdToClose >= 0) {
        ::close(stopFdToClose);
    }

    {
        std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
        clientAudioActive_ = false;
        clientAudioSessionId_ = 0;
        jitterBuffer_.reset(0);
        clientPlayoutQueue_.reset();
    }
    jitterHeldPackets_.store(0, std::memory_order_relaxed);
    clockSync_.reset();
}

int32_t AudioEngine::startClientPlayback(const char* hostIp, int hostUdpPort, uint32_t sessionId) {
    // Ensure connection-scoped UDP/PTP-Lite loop is running before locking lifecycleMutex_.
    bool udpRunning = false;
    {
        std::lock_guard<std::mutex> udpLock(clientUdpMutex_);
        udpRunning = clientUdpRunning_.load(std::memory_order_acquire) && clientUdpThread_.joinable();
    }
    if (!udpRunning) {
        if (!startClientUdpSession(hostIp, hostUdpPort)) {
            return static_cast<int32_t>(oboe::Result::ErrorInvalidHandle);
        }
    }

    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    // Step 1: Stop and close any prior Oboe stream BEFORE resetting queue/playout state.
    stopInternal();

    // Step 2: Synchronize audio flag + queue/jitter resets against clientUdpLoop ONLY.
    {
        std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
        clientAudioActive_ = false;
        clientAudioSessionId_ = sessionId;
        jitterBuffer_.reset(sessionId);
        clientPlayoutQueue_.reset();
        resetNetworkTelemetry();
        clientAudioActive_ = true;
    }

    clientDacTs_.reset(kTargetSampleRate);
    clientDacTsValid_.store(false, std::memory_order_relaxed);
    clientPlayout_.reset();
    resetTelemetry();
    activeSessionId_.store(static_cast<int64_t>(sessionId), std::memory_order_relaxed);
    mode_.store(static_cast<int32_t>(Mode::ClientReceive), std::memory_order_release);

    // Step 3: Open Oboe AFTER resetting clientPlayoutQueue_ and clientPlayout_.
    const int32_t openResult = openAndStartStream();
    if (openResult != static_cast<int32_t>(oboe::Result::OK)) {
        mode_.store(static_cast<int32_t>(Mode::Idle), std::memory_order_release);
        activeSessionId_.store(0, std::memory_order_relaxed);
        std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
        clientAudioActive_ = false;
        clientAudioSessionId_ = 0;
        jitterBuffer_.reset(0);
        clientPlayoutQueue_.reset();
        return openResult;
    }

    return static_cast<int32_t>(oboe::Result::OK);
}

void AudioEngine::stopClientPlayback() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    // Stop Oboe FIRST so onAudioReady cannot touch clientPlayoutQueue_ or clientPlayout_.
    stopInternal();

    {
        std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
        clientAudioActive_ = false;
        clientAudioSessionId_ = 0;
        jitterBuffer_.reset(0);
        clientPlayoutQueue_.reset();
    }
    clientPlayout_.reset();
    clientDacTs_.reset(kTargetSampleRate);
    clientDacTsValid_.store(false, std::memory_order_relaxed);
    jitterHeldPackets_.store(0, std::memory_order_relaxed);
    activeSessionId_.store(0, std::memory_order_relaxed);
}

void AudioEngine::closeClientUdp() {
    stopClientPlayback();
    stopClientUdpSessionInternal();
    closeClientUdpInternal();
}

void AudioEngine::closeClientUdpInternal() {
    std::lock_guard<std::mutex> lock(clientUdpMutex_);
    if (clientUdpFd_ >= 0) {
        ::close(clientUdpFd_);
        clientUdpFd_ = -1;
    }
    clientUdpPort_ = 0;
    activeSessionId_.store(0, std::memory_order_relaxed);
}

void AudioEngine::setManualOffsetMs(float offsetMs) {
    const float clamped = std::clamp(offsetMs, kMinManualOffsetMs, kMaxManualOffsetMs);
    const int64_t ns = static_cast<int64_t>(std::llround(static_cast<double>(clamped) * 1000000.0));
    manualOffsetNs_.store(ns, std::memory_order_relaxed);
}

int32_t AudioEngine::openAndStartStream() {
    oboe::AudioStreamBuilder builder;
    builder.setAudioApi(oboe::AudioApi::AAudio)
        ->setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setFormat(oboe::AudioFormat::I16)
        ->setSampleRate(kTargetSampleRate)
        ->setChannelCount(oboe::ChannelCount::Stereo)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setSpatializationBehavior(oboe::SpatializationBehavior::Never)
        ->setDataCallback(dataCallback_)
        ->setErrorCallback(errorCallback_);

    std::shared_ptr<oboe::AudioStream> newStream;
    const oboe::Result openRes = builder.openStream(newStream);
    if (openRes != oboe::Result::OK || !newStream) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kTag,
            "openStream failed: %s (%d)",
            oboe::convertToText(openRes),
            static_cast<int>(openRes));
        lastErrorCode_.store(static_cast<int64_t>(openRes), std::memory_order_relaxed);
        return static_cast<int32_t>(openRes);
    }

    const int32_t sampleRate = newStream->getSampleRate();
    const int32_t framesPerBurst = newStream->getFramesPerBurst();
    const int32_t capacity = newStream->getBufferCapacityInFrames();
    if (framesPerBurst > 0) {
        const int32_t desired = framesPerBurst * 2;
        const int32_t clamped = capacity > 0 ? std::min(desired, capacity) : desired;
        newStream->setBufferSizeInFrames(clamped);
    }

    hostDacTs_.reset(sampleRate);
    clientDacTs_.reset(sampleRate);
    actualSampleRate_.store(sampleRate, std::memory_order_relaxed);
    framesPerBurst_.store(framesPerBurst, std::memory_order_relaxed);

    {
        std::ostringstream oss;
        oss << oboe::convertToText(newStream->getAudioApi())
            << " | " << oboe::convertToText(newStream->getSharingMode())
            << " | " << oboe::convertToText(newStream->getPerformanceMode())
            << " | " << sampleRate << " Hz"
            << " | burst=" << framesPerBurst
            << " | cap=" << capacity
            << " | buf=" << newStream->getBufferSizeInFrames()
            << " | " << oboe::convertToText(newStream->getFormat())
            << " ch=" << newStream->getChannelCount()
            << " | spatial=Never";
        std::lock_guard<std::mutex> infoLock(infoMutex_);
        streamInfo_ = oss.str();
        __android_log_print(ANDROID_LOG_INFO, kTag, "Opened Oboe stream: %s", streamInfo_.c_str());
    }

    stream_ = newStream;
    const oboe::Result startRes = stream_->requestStart();
    if (startRes != oboe::Result::OK) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kTag,
            "requestStart failed: %s (%d)",
            oboe::convertToText(startRes),
            static_cast<int>(startRes));
        lastErrorCode_.store(static_cast<int64_t>(startRes), std::memory_order_relaxed);
        stream_->close();
        stream_.reset();
        return static_cast<int32_t>(startRes);
    }

    return static_cast<int32_t>(oboe::Result::OK);
}

void AudioEngine::emitHostChunk(const int16_t* stereoSamples, int32_t frames) {
    if (stereoSamples == nullptr || frames <= 0) return;

    updatePcmTelemetry(stereoSamples, frames);

    const uint32_t epoch = hostTimelineEpoch_.load(std::memory_order_acquire);
    if (epoch != producerTimelineEpoch_) {
        producerTimelineEpoch_ = epoch;
        hasSmoothedHostPlay_ = false;
        smoothedHostPlayNs_ = 0.0;
    }

    const uint64_t chunkRingStart = ringBuffer_.writePosProducer();
    const size_t written = ringBuffer_.write(stereoSamples, static_cast<size_t>(frames));
    if (written < static_cast<size_t>(frames)) {
        overflowDroppedFrames_.fetch_add(
            static_cast<int64_t>(frames) - static_cast<int64_t>(written),
            std::memory_order_relaxed);
        return;
    }

    if (frames != static_cast<int32_t>(kAudioFrameCount)) return;

    // Compute exact Host speaker DAC playout time for frame 0 of this chunk.
    DacAnchor anchor;
    double rawHostPlayNs = 0.0;
    if (hostDacAnchor_.load(anchor) && anchor.valid) {
        const double nsPerFrame = 1000000000.0 / static_cast<double>(anchor.sampleRate > 0 ? anchor.sampleRate : 48000);
        const int64_t queuedDelta = static_cast<int64_t>(chunkRingStart) - static_cast<int64_t>(anchor.ringFramePos);
        rawHostPlayNs = static_cast<double>(anchor.dacMonoNs) + static_cast<double>(queuedDelta) * nsPerFrame;
    } else {
        // Fallback while Host DelayController is still priming its initial 180 ms buffer.
        const double nowNs = static_cast<double>(monotonicNowNs());
        rawHostPlayNs = nowNs + static_cast<double>(DelayController::kTargetDelayFrames + 192) * kNsPerFrame48k;
    }

    if (!hasSmoothedHostPlay_) {
        smoothedHostPlayNs_ = rawHostPlayNs;
        hasSmoothedHostPlay_ = true;
    } else {
        const double predicted = smoothedHostPlayNs_ + static_cast<double>(kChunkDurationNs);
        const double diff = rawHostPlayNs - predicted;
        if (std::fabs(diff) >= kHostPlaySnapThresholdNs) {
            smoothedHostPlayNs_ = rawHostPlayNs;
        } else {
            smoothedHostPlayNs_ = predicted + kHostPlaySmoothAlpha * diff;
        }
    }
    const uint64_t hostPlayMonoNs = static_cast<uint64_t>(std::max<int64_t>(
        0,
        static_cast<int64_t>(std::llround(smoothedHostPlayNs_))));

    uint8_t packet[kAudioPacketBytes];
    int sendFd = -1;
    bool shouldSend = false;
    sockaddr_in target{};
    uint32_t sessionId = 0;
    uint32_t seq = 0;

    {
        std::lock_guard<std::mutex> lock(hostUdpMutex_);
        sessionId = hostSessionId_;
        if (sessionId == 0) {
            return;
        }
        seq = hostSeq_++;
        const size_t encodedLen = encodeAudioPacket(
            packet,
            sizeof(packet),
            seq,
            sessionId,
            hostPlayMonoNs,
            stereoSamples,
            kAudioFrameCount,
            0);
        if (encodedLen != kAudioPacketBytes) return;

        packetHistory_.store(sessionId, seq, packet, encodedLen);

        if (hasClientTarget_ && hostUdpFd_ >= 0) {
            sendFd = hostUdpFd_;
            target = clientAddr_;
            shouldSend = true;
        }
    }

    if (shouldSend) {
        const ssize_t sent = ::sendto(
            sendFd,
            packet,
            kAudioPacketBytes,
            MSG_DONTWAIT,
            reinterpret_cast<const sockaddr*>(&target),
            sizeof(target));
        if (sent == static_cast<ssize_t>(kAudioPacketBytes)) {
            packetsSent_.fetch_add(1, std::memory_order_relaxed);
        } else {
            udpSendErrors_.fetch_add(1, std::memory_order_relaxed);
        }
    }
}

void AudioEngine::pipeReaderLoop(int pipeReadFd, int stopEventFd) {
    static_assert(kChunkBytes == 960 && (kChunkBytes % 4) == 0, "PCM chunk must be 960 bytes (4-byte stereo aligned)");
    setpriority(PRIO_PROCESS, 0, -16);

    alignas(int16_t) uint8_t chunkBuf[kChunkBytes];
    size_t carryBytes = 0;

    // Drain stale pipe backlog accumulated during route-settle + Oboe open (~290-340 ms).
    // Read through the same chunkBuf/carryBytes accumulator so 960-byte chunk boundaries
    // and 4-byte stereo frame alignment (L/R channels) are strictly preserved.
    constexpr size_t kMaxStartupDrainChunks = 128; // ~640 ms safety cap
    size_t drainedChunks = 0;
    while (workerRunning_.load(std::memory_order_acquire) && drainedChunks < kMaxStartupDrainChunks) {
        const ssize_t n = ::read(
            pipeReadFd,
            chunkBuf + carryBytes,
            kChunkBytes - carryBytes);
        if (n > 0) {
            carryBytes += static_cast<size_t>(n);
            if (carryBytes == kChunkBytes) {
                carryBytes = 0;
                drainedChunks += 1;
            }
            continue;
        }
        if (n == 0) {
            __android_log_print(ANDROID_LOG_INFO, kTag, "PCM pipe reached EOF during startup drain");
            pipeEnded_.store(true, std::memory_order_release);
            workerRunning_.store(false, std::memory_order_release);
            return;
        }
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            break;
        }
        if (errno == EINTR) {
            continue;
        }
        __android_log_print(ANDROID_LOG_WARN, kTag, "PCM pipe read error during startup drain: errno=%d", errno);
        pipeEnded_.store(true, std::memory_order_release);
        workerRunning_.store(false, std::memory_order_release);
        return;
    }
    if (drainedChunks > 0 || carryBytes > 0) {
        __android_log_print(
            ANDROID_LOG_INFO,
            kTag,
            "Startup pipe drain: discarded %zu chunks (%zu bytes, ~%zu ms, carry=%zu B)",
            drainedChunks,
            drainedChunks * kChunkBytes,
            drainedChunks * 5,
            carryBytes);
    }

    struct pollfd fds[2];
    fds[0].fd = pipeReadFd;
    fds[0].events = POLLIN;
    fds[1].fd = stopEventFd;
    fds[1].events = POLLIN;

    while (workerRunning_.load(std::memory_order_acquire)) {
        const int ready = ::poll(fds, 2, 200);
        if (ready < 0) {
            if (errno == EINTR) continue;
            __android_log_print(ANDROID_LOG_WARN, kTag, "poll() error: errno=%d", errno);
            pipeEnded_.store(true, std::memory_order_release);
            break;
        }
        if (ready == 0) continue;

        if ((fds[1].revents & POLLIN) != 0) {
            break;
        }

        if ((fds[0].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            while (workerRunning_.load(std::memory_order_acquire)) {
                const ssize_t n = ::read(
                    pipeReadFd,
                    chunkBuf + carryBytes,
                    kChunkBytes - carryBytes);
                if (n > 0) {
                    carryBytes += static_cast<size_t>(n);
                    if (carryBytes == kChunkBytes) {
                        const auto* samples = reinterpret_cast<const int16_t*>(chunkBuf);
                        emitHostChunk(samples, static_cast<int32_t>(kAudioFrameCount));
                        carryBytes = 0;
                    }
                    continue;
                }

                if (n == 0) {
                    __android_log_print(ANDROID_LOG_INFO, kTag, "PCM pipe reached EOF");
                    pipeEnded_.store(true, std::memory_order_release);
                    workerRunning_.store(false, std::memory_order_release);
                    break;
                }

                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    break;
                }
                if (errno == EINTR) {
                    continue;
                }

                __android_log_print(ANDROID_LOG_WARN, kTag, "PCM pipe read error: errno=%d", errno);
                pipeEnded_.store(true, std::memory_order_release);
                workerRunning_.store(false, std::memory_order_release);
                break;
            }
        }
    }
}

void AudioEngine::testBeatLoop(int /*stopEventFd*/) {
    setpriority(PRIO_PROCESS, 0, -16);

    int16_t chunk[static_cast<size_t>(kAudioFrameCount) * kChannelCount];
    int64_t nextNs = monotonicNowNs() + kChunkDurationNs;

    while (workerRunning_.load(std::memory_order_acquire)) {
        struct timespec ts{};
        ts.tv_sec = nextNs / 1000000000LL;
        ts.tv_nsec = nextNs % 1000000000LL;
        const int rc = ::clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr);
        if (rc == EINTR) {
            continue;
        }
        if (!workerRunning_.load(std::memory_order_acquire)) {
            break;
        }

        testBeat_.render(chunk, static_cast<int32_t>(kAudioFrameCount));
        emitHostChunk(chunk, static_cast<int32_t>(kAudioFrameCount));

        nextNs += kChunkDurationNs;
        const int64_t nowNs = monotonicNowNs();
        if (nowNs > nextNs + kMaxTestBeatLagNs) {
            nextNs = nowNs + kChunkDurationNs;
        }
    }
}

void AudioEngine::nackListenerLoop(int udpFd, int stopEventFd) {
    setpriority(PRIO_PROCESS, 0, -16);

    uint8_t rxBuf[kMaxNackPacketBytes];
    uint8_t txBuf[kAudioPacketBytes];
    uint8_t syncRespBuf[kSyncRespPacketBytes];
    uint32_t requestedSeqs[kMaxNackSeqs];

    struct pollfd fds[2];
    fds[0].fd = udpFd;
    fds[0].events = POLLIN;
    fds[1].fd = stopEventFd;
    fds[1].events = POLLIN;

    while (nackListenerRunning_.load(std::memory_order_acquire)) {
        const int ready = ::poll(fds, 2, 200);
        if (ready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ready == 0) continue;
        if ((fds[1].revents & POLLIN) != 0) break;

        if ((fds[0].revents & POLLIN) != 0) {
            while (nackListenerRunning_.load(std::memory_order_acquire)) {
                sockaddr_in fromAddr{};
                socklen_t fromLen = sizeof(fromAddr);
                const ssize_t n = ::recvfrom(
                    udpFd,
                    rxBuf,
                    sizeof(rxBuf),
                    MSG_DONTWAIT,
                    reinterpret_cast<sockaddr*>(&fromAddr),
                    &fromLen);
                if (n < 0) {
                    if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                    if (errno == EINTR) continue;
                    break;
                }
                const uint64_t t2HostRecvNs = static_cast<uint64_t>(monotonicNowNs());
                if (n < static_cast<ssize_t>(kPacketHeaderBytes)) continue;

                PacketHeader hdr{};
                if (!decodeHeader(rxBuf, static_cast<size_t>(n), hdr)) continue;

                if (hdr.packetType == kPacketTypeSyncReq) {
                    uint64_t t1ClientSendNs = 0;
                    if (!decodeSyncReqPacket(rxBuf, static_cast<size_t>(n), hdr, t1ClientSendNs)) {
                        continue;
                    }

                    // Gate SYNC_REQ on connected TCP peer IP ONLY (works even while Host audio is idle).
                    bool allowedPeer = false;
                    {
                        std::lock_guard<std::mutex> lock(hostUdpMutex_);
                        allowedPeer = hasPeerClient_ && (fromAddr.sin_addr.s_addr == peerClientIp_);
                    }
                    if (!allowedPeer) continue;

                    const uint64_t t3HostSendNs = static_cast<uint64_t>(monotonicNowNs());
                    const size_t respLen = encodeSyncRespPacket(
                        syncRespBuf,
                        sizeof(syncRespBuf),
                        hdr.seq,
                        hdr.sessionId,
                        t1ClientSendNs,
                        t2HostRecvNs,
                        t3HostSendNs);
                    if (respLen == kSyncRespPacketBytes) {
                        const ssize_t sent = ::sendto(
                            udpFd,
                            syncRespBuf,
                            respLen,
                            MSG_DONTWAIT,
                            reinterpret_cast<const sockaddr*>(&fromAddr),
                            fromLen);
                        if (sent == static_cast<ssize_t>(respLen)) {
                            syncResponsesSent_.fetch_add(1, std::memory_order_relaxed);
                        }
                    }
                    continue;
                }

                if (hdr.packetType != kPacketTypeNack) continue;
                const size_t count = decodeNackPacket(
                    rxBuf,
                    static_cast<size_t>(n),
                    hdr,
                    requestedSeqs,
                    kMaxNackSeqs);
                if (count == 0) continue;

                uint32_t activeSession = 0;
                sockaddr_in clientTarget{};
                bool validSource = false;
                {
                    std::lock_guard<std::mutex> lock(hostUdpMutex_);
                    if (hasClientTarget_ &&
                        hostSessionId_ != 0 &&
                        hdr.sessionId == hostSessionId_ &&
                        fromAddr.sin_addr.s_addr == clientAddr_.sin_addr.s_addr) {
                        activeSession = hostSessionId_;
                        clientTarget = clientAddr_;
                        validSource = true;
                    }
                }
                if (!validSource) continue;

                nackRequestsReceived_.fetch_add(1, std::memory_order_relaxed);
                for (size_t i = 0; i < count; ++i) {
                    size_t retransmitLen = 0;
                    bool found = false;
                    {
                        std::lock_guard<std::mutex> lock(hostUdpMutex_);
                        found = packetHistory_.copyForRetransmit(
                            activeSession,
                            requestedSeqs[i],
                            txBuf,
                            sizeof(txBuf),
                            retransmitLen);
                    }
                    if (found && retransmitLen == kAudioPacketBytes) {
                        const ssize_t sent = ::sendto(
                            udpFd,
                            txBuf,
                            retransmitLen,
                            MSG_DONTWAIT,
                            reinterpret_cast<const sockaddr*>(&clientTarget),
                            sizeof(clientTarget));
                        if (sent == static_cast<ssize_t>(retransmitLen)) {
                            nackPacketsResent_.fetch_add(1, std::memory_order_relaxed);
                        } else {
                            udpSendErrors_.fetch_add(1, std::memory_order_relaxed);
                        }
                    }
                }
            }
        }
    }
}

void AudioEngine::drainUdpSocket(int udpFd) {
    uint8_t discardBuf[kAudioPacketBytes];
    for (int i = 0; i < kMaxDrainDatagrams; ++i) {
        const ssize_t n = ::recvfrom(udpFd, discardBuf, sizeof(discardBuf), MSG_DONTWAIT, nullptr, nullptr);
        if (n <= 0) break;
    }
}

void AudioEngine::sendSyncReq(int udpFd, const sockaddr_in& hostAddr, uint32_t sessionId) {
    uint8_t reqBuf[kSyncReqPacketBytes];
    const uint64_t t1 = static_cast<uint64_t>(monotonicNowNs());
    const uint32_t syncSeq = clockSync_.recordSent(t1);
    const size_t len = encodeSyncReqPacket(reqBuf, sizeof(reqBuf), syncSeq, sessionId, t1);
    if (len != kSyncReqPacketBytes) return;

    const ssize_t ignored = ::sendto(
        udpFd,
        reqBuf,
        len,
        MSG_DONTWAIT,
        reinterpret_cast<const sockaddr*>(&hostAddr),
        sizeof(hostAddr));
    (void)ignored;
}

void AudioEngine::sendNackBatch(
    int udpFd,
    const sockaddr_in& hostAddr,
    uint32_t sessionId,
    const std::vector<uint32_t>& seqs) {
    if (seqs.empty()) return;
    uint8_t nackBuf[kMaxNackPacketBytes];
    const size_t len = encodeNackPacket(nackBuf, sizeof(nackBuf), sessionId, seqs.data(), seqs.size());
    if (len == 0) return;

    const ssize_t sent = ::sendto(
        udpFd,
        nackBuf,
        len,
        MSG_DONTWAIT,
        reinterpret_cast<const sockaddr*>(&hostAddr),
        sizeof(hostAddr));
    if (sent == static_cast<ssize_t>(len)) {
        std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
        if (clientAudioActive_ && clientAudioSessionId_ == sessionId) {
            jitterBuffer_.recordNackBatchSent();
        }
    }
}

void AudioEngine::publishJitterStats() {
    const auto& s = jitterBuffer_.stats();
    packetsReceived_.store(s.packetsReceived, std::memory_order_relaxed);
    packetsMissingDetected_.store(s.packetsMissingDetected, std::memory_order_relaxed);
    packetsRecoveredNack_.store(s.packetsRecoveredNack, std::memory_order_relaxed);
    packetsUnrecoveredDropped_.store(s.packetsUnrecoveredDropped, std::memory_order_relaxed);
    nackRequestsSent_.store(s.nackRequestsSent, std::memory_order_relaxed);
    outOfOrderPackets_.store(s.outOfOrderPackets, std::memory_order_relaxed);
    lateOrDuplicatePackets_.store(s.latePackets + s.duplicatePackets, std::memory_order_relaxed);
    jitterHeldPackets_.store(s.heldPackets, std::memory_order_relaxed);
}

void AudioEngine::clientUdpLoop(int udpFd, int stopEventFd, sockaddr_in hostAddr) {
    setpriority(PRIO_PROCESS, 0, -16);

    uint8_t rxBuf[kAudioPacketBytes + 64];
    int16_t pcmBuf[static_cast<size_t>(kAudioFrameCount) * kChannelCount];
    std::vector<uint32_t> nackSeqs;
    nackSeqs.reserve(kMaxNackSeqs);

    auto emitChunk = [this](const int16_t* stereoSamples, int32_t frames, uint64_t hostPlayMonoNs) {
        updatePcmTelemetry(stereoSamples, frames);
        if (frames == static_cast<int32_t>(kAudioFrameCount)) {
            if (!clientPlayoutQueue_.writeChunk(stereoSamples, hostPlayMonoNs)) {
                overflowDroppedFrames_.fetch_add(frames, std::memory_order_relaxed);
            }
        }
    };

    struct pollfd fds[2];
    fds[0].fd = udpFd;
    fds[0].events = POLLIN;
    fds[1].fd = stopEventFd;
    fds[1].events = POLLIN;

    int64_t nextSyncSendNs = monotonicNowNs();

    while (clientUdpRunning_.load(std::memory_order_acquire)) {
        const int64_t nowBeforePollNs = monotonicNowNs();
        if (nowBeforePollNs >= nextSyncSendNs) {
            const uint32_t sid = static_cast<uint32_t>(activeSessionId_.load(std::memory_order_relaxed));
            sendSyncReq(udpFd, hostAddr, sid);
            nextSyncSendNs = monotonicNowNs() + clockSync_.nextPingIntervalNs();
        }

        const int64_t syncWaitMs = std::max<int64_t>(1, (nextSyncSendNs - monotonicNowNs() + 999999LL) / 1000000LL);
        int gapWaitMs = 200;
        {
            std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
            if (clientAudioActive_ && jitterBuffer_.hasPendingGap()) {
                gapWaitMs = 5;
            }
        }
        const int timeoutMs = static_cast<int>(std::min<int64_t>({syncWaitMs, gapWaitMs, 200}));

        const int ready = ::poll(fds, 2, timeoutMs);
        if (ready < 0) {
            if (errno == EINTR) continue;
            __android_log_print(ANDROID_LOG_WARN, kTag, "Client UDP poll() error: errno=%d", errno);
            break;
        }
        if ((fds[1].revents & POLLIN) != 0) {
            break;
        }

        if (ready > 0 && (fds[0].revents & POLLIN) != 0) {
            while (clientUdpRunning_.load(std::memory_order_acquire)) {
                sockaddr_in fromAddr{};
                socklen_t fromLen = sizeof(fromAddr);
                const ssize_t n = ::recvfrom(
                    udpFd,
                    rxBuf,
                    sizeof(rxBuf),
                    MSG_DONTWAIT,
                    reinterpret_cast<sockaddr*>(&fromAddr),
                    &fromLen);
                if (n < 0) {
                    if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                    if (errno == EINTR) continue;
                    break;
                }
                const uint64_t t4ClientRecvNs = static_cast<uint64_t>(monotonicNowNs());
                if (fromAddr.sin_addr.s_addr != hostAddr.sin_addr.s_addr) {
                    continue;
                }
                if (n < static_cast<ssize_t>(kPacketHeaderBytes)) continue;

                PacketHeader hdr{};
                if (!decodeHeader(rxBuf, static_cast<size_t>(n), hdr)) continue;

                if (hdr.packetType == kPacketTypeSyncResp) {
                    uint64_t t1 = 0, t2 = 0, t3 = 0;
                    if (decodeSyncRespPacket(rxBuf, static_cast<size_t>(n), hdr, t1, t2, t3)) {
                        clockSync_.onSyncResponse(hdr.seq, t1, t2, t3, t4ClientRecvNs);
                    }
                    continue;
                }

                if (hdr.packetType != kPacketTypeAudio) continue;
                if (!decodeAudioPacket(rxBuf, static_cast<size_t>(n), hdr, pcmBuf)) {
                    continue;
                }

                uint32_t activeSid = 0;
                nackSeqs.clear();
                {
                    std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
                    if (clientAudioActive_) {
                        activeSid = clientAudioSessionId_;
                        jitterBuffer_.onPacket(hdr, pcmBuf, t4ClientRecvNs, emitChunk, nackSeqs);
                        publishJitterStats();
                    }
                }
                if (!nackSeqs.empty() && activeSid != 0) {
                    sendNackBatch(udpFd, hostAddr, activeSid, nackSeqs);
                }
            }
        }

        uint32_t tickSid = 0;
        nackSeqs.clear();
        {
            std::lock_guard<std::mutex> stateLock(clientUdpStateMutex_);
            if (clientAudioActive_) {
                tickSid = clientAudioSessionId_;
                jitterBuffer_.tick(static_cast<uint64_t>(monotonicNowNs()), emitChunk, nackSeqs);
                publishJitterStats();
            }
        }
        if (!nackSeqs.empty() && tickSid != 0) {
            sendNackBatch(udpFd, hostAddr, tickSid, nackSeqs);
        }
    }
}

void AudioEngine::updatePcmTelemetry(const int16_t* stereoSamples, int32_t frames) {
    if (frames <= 0 || stereoSamples == nullptr) return;

    double sumSquares = 0.0;
    int64_t nonZero = 0;
    for (int32_t i = 0; i < frames; ++i) {
        const int16_t l = stereoSamples[i * 2];
        const int16_t r = stereoSamples[i * 2 + 1];
        if (l != 0 || r != 0) {
            nonZero += 1;
        }
        const double nl = static_cast<double>(l) / kFullScale;
        const double nr = static_cast<double>(r) / kFullScale;
        sumSquares += nl * nl + nr * nr;
    }

    const double rms = std::sqrt(sumSquares / static_cast<double>(frames * 2));
    const double db = std::max(20.0 * std::log10(std::max(rms, 1e-6)), kDbFloor);
    rmsAmplitude_.store(rms, std::memory_order_relaxed);
    rmsDb_.store(db, std::memory_order_relaxed);
    totalFrames_.fetch_add(frames, std::memory_order_relaxed);
    if (nonZero > 0) {
        nonZeroFrames_.fetch_add(nonZero, std::memory_order_relaxed);
    }
}

oboe::DataCallbackResult AudioEngine::DataCallback::onAudioReady(
    oboe::AudioStream* oboeStream,
    void* audioData,
    int32_t numFrames) {
    auto* out = static_cast<int16_t*>(audioData);
    const auto currentMode = static_cast<Mode>(engine_.mode_.load(std::memory_order_relaxed));
    const int64_t nowNs = monotonicNowNs();
    const int64_t streamPos = oboeStream != nullptr ? oboeStream->getFramesWritten() : 0;
    const int32_t burst = static_cast<int32_t>(engine_.framesPerBurst_.load(std::memory_order_relaxed));

    if (currentMode == Mode::Capture || currentMode == Mode::TestBeat) {
        if (oboeStream != nullptr && engine_.hostDacTs_.shouldQuery(nowNs)) {
            engine_.hostDacTs_.recordQueryAttempt(nowNs);
            int64_t hwPos = 0;
            int64_t hwTimeNs = 0;
            const oboe::Result tsRes = oboeStream->getTimestamp(CLOCK_MONOTONIC, &hwPos, &hwTimeNs);
            if (tsRes == oboe::Result::OK) {
                if (engine_.hostDacTs_.ingestHwTimestamp(nowNs, streamPos, hwPos, hwTimeNs)) {
                    engine_.hostDacTsValid_.store(true, std::memory_order_relaxed);
                }
            }
        }
        const int64_t out0DacNs = engine_.hostDacTs_.estimateOut0DacNs(nowNs, streamPos, burst);

        DelayController::RenderMap renderMap{};
        engine_.delayController_.render(engine_.ringBuffer_, out, numFrames, &renderMap);
        if (renderMap.hasMapping) {
            const int32_t sr = static_cast<int32_t>(engine_.actualSampleRate_.load(std::memory_order_relaxed));
            const int32_t effSr = sr > 0 ? sr : kTargetSampleRate;
            const double nsPerFrame = 1000000000.0 / static_cast<double>(effSr);
            DacAnchor anchor;
            anchor.ringFramePos = renderMap.ringPos;
            anchor.dacMonoNs = out0DacNs +
                static_cast<int64_t>(std::llround(static_cast<double>(renderMap.outFrameOffset) * nsPerFrame));
            anchor.sampleRate = effSr;
            anchor.updateMonoNs = nowNs;
            anchor.valid = true;
            anchor.hwTimestamped = engine_.hostDacTs_.hasHwTimestamp;
            engine_.hostDacAnchor_.store(anchor);
        }
    } else if (currentMode == Mode::ClientReceive) {
        if (oboeStream != nullptr && engine_.clientDacTs_.shouldQuery(nowNs)) {
            engine_.clientDacTs_.recordQueryAttempt(nowNs);
            int64_t hwPos = 0;
            int64_t hwTimeNs = 0;
            const oboe::Result tsRes = oboeStream->getTimestamp(CLOCK_MONOTONIC, &hwPos, &hwTimeNs);
            if (tsRes == oboe::Result::OK) {
                if (engine_.clientDacTs_.ingestHwTimestamp(nowNs, streamPos, hwPos, hwTimeNs)) {
                    engine_.clientDacTsValid_.store(true, std::memory_order_relaxed);
                }
            }
        }
        const int64_t out0DacNs = engine_.clientDacTs_.estimateOut0DacNs(nowNs, streamPos, burst);
        int64_t clockOffsetNs = 0;
        bool clockLocked = false;
        const bool hasEstimate = engine_.clockSync_.estimateOffsetNs(out0DacNs, clockOffsetNs, clockLocked);
        const int64_t manualOffsetNs = engine_.manualOffsetNs_.load(std::memory_order_relaxed);

        engine_.clientPlayout_.render(
            engine_.clientPlayoutQueue_,
            out,
            numFrames,
            nowNs,
            out0DacNs,
            hasEstimate,
            clockLocked,
            clockOffsetNs,
            manualOffsetNs);
    } else {
        std::memset(out, 0, static_cast<size_t>(numFrames) * kChannelCount * sizeof(int16_t));
    }

    if (oboeStream != nullptr) {
        const auto xrun = oboeStream->getXRunCount();
        if (xrun == oboe::Result::OK) {
            engine_.lastXRunCount_.store(xrun.value(), std::memory_order_relaxed);
        }
    }

    return oboe::DataCallbackResult::Continue;
}

void AudioEngine::ErrorCallback::onErrorAfterClose(
    oboe::AudioStream* /*oboeStream*/,
    oboe::Result error) {
    __android_log_print(
        ANDROID_LOG_WARN,
        kTag,
        "Oboe stream error/disconnect: %s (%d)",
        oboe::convertToText(error),
        static_cast<int>(error));
    engine_.lastErrorCode_.store(static_cast<int64_t>(error), std::memory_order_relaxed);
    engine_.streamDisconnected_.store(true, std::memory_order_release);
}

std::string AudioEngine::getStreamInfo() const {
    std::lock_guard<std::mutex> infoLock(infoMutex_);
    return streamInfo_;
}

int32_t AudioEngine::getTelemetry(double* outDoubles, int64_t* outLongs) const {
    const int64_t nowNs = monotonicNowNs();
    const int64_t startNs = startMonotonicNs_.load(std::memory_order_relaxed);
    const int64_t elapsedMs = startNs > 0
        ? std::max<int64_t>(0, (nowNs - startNs) / 1000000LL)
        : 0;
    const auto currentMode = static_cast<Mode>(mode_.load(std::memory_order_relaxed));
    const bool isClientMode = currentMode == Mode::ClientReceive;
    const int64_t heldPkts = isClientMode
        ? jitterHeldPackets_.load(std::memory_order_relaxed)
        : 0;
    const int64_t queueFrames = isClientMode
        ? static_cast<int64_t>(clientPlayoutQueue_.availableFramesApprox())
        : static_cast<int64_t>(ringBuffer_.availableToReadApprox());
    const int64_t totalFillFrames = queueFrames + heldPkts * static_cast<int64_t>(kAudioFrameCount);

    ClockSyncEstimator::Snapshot syncSnap;
    clockSync_.loadSnapshot(syncSnap);
    const int64_t clockOffsetNowNs = syncSnap.hasEstimate
        ? ClockSyncEstimator::estimateOffsetAt(syncSnap, nowNs)
        : 0;
    const double manualOffsetMs = static_cast<double>(manualOffsetNs_.load(std::memory_order_relaxed)) / 1e6;

    if (outDoubles != nullptr) {
        outDoubles[0] = rmsAmplitude_.load(std::memory_order_relaxed);
        outDoubles[1] = rmsDb_.load(std::memory_order_relaxed);
        outDoubles[2] = syncSnap.minRttMs;
        outDoubles[3] = syncSnap.skewPpm;
        outDoubles[4] = isClientMode ? clientPlayout_.syncErrorMs() : 0.0;
        outDoubles[5] = isClientMode ? clientPlayout_.resampleRatio() : 1.0;
        outDoubles[6] = manualOffsetMs;
    }
    if (outLongs != nullptr) {
        outLongs[0] = totalFrames_.load(std::memory_order_relaxed);
        outLongs[1] = nonZeroFrames_.load(std::memory_order_relaxed);
        outLongs[2] = elapsedMs;
        outLongs[3] = totalFillFrames;
        outLongs[4] = lastXRunCount_.load(std::memory_order_relaxed);
        outLongs[5] = actualSampleRate_.load(std::memory_order_relaxed);
        outLongs[6] = framesPerBurst_.load(std::memory_order_relaxed);
        outLongs[7] = overflowDroppedFrames_.load(std::memory_order_relaxed);
        outLongs[8] = isClientMode ? clientPlayout_.reprimeCount() : delayController_.reprimeCount();
        outLongs[9] = isClientMode ? 0 : delayController_.trimCount();
        outLongs[10] = lastErrorCode_.load(std::memory_order_relaxed);
        outLongs[11] = packetsSent_.load(std::memory_order_relaxed);
        outLongs[12] = packetsReceived_.load(std::memory_order_relaxed);
        outLongs[13] = packetsMissingDetected_.load(std::memory_order_relaxed);
        outLongs[14] = packetsRecoveredNack_.load(std::memory_order_relaxed);
        outLongs[15] = packetsUnrecoveredDropped_.load(std::memory_order_relaxed);
        outLongs[16] = isClientMode
            ? nackRequestsSent_.load(std::memory_order_relaxed)
            : nackRequestsReceived_.load(std::memory_order_relaxed);
        outLongs[17] = nackPacketsResent_.load(std::memory_order_relaxed);
        outLongs[18] = outOfOrderPackets_.load(std::memory_order_relaxed);
        outLongs[19] = lateOrDuplicatePackets_.load(std::memory_order_relaxed);
        outLongs[20] = isClientMode
            ? heldPkts
            : udpSendErrors_.load(std::memory_order_relaxed);
        outLongs[21] = activeSessionId_.load(std::memory_order_relaxed);
        outLongs[22] = clockOffsetNowNs;
        outLongs[23] = syncSnap.totalValidSamples;
        outLongs[24] = isClientMode ? clientPlayout_.coarseSnapCount() : 0;
        outLongs[25] = isClientMode
            ? (clientDacTsValid_.load(std::memory_order_relaxed) ? 1 : 0)
            : (hostDacTsValid_.load(std::memory_order_relaxed) ? 1 : 0);
        outLongs[26] = syncResponsesSent_.load(std::memory_order_relaxed);
    }

    int32_t flags = 0;
    const bool primed = isClientMode ? clientPlayout_.isPrimed() : delayController_.isPrimed();
    if (primed) flags |= kFlagPrimed;
    if (pipeEnded_.load(std::memory_order_acquire)) flags |= kFlagPipeEnded;
    if (streamDisconnected_.load(std::memory_order_acquire)) flags |= kFlagStreamDisconnected;
    if (syncSnap.locked) flags |= kFlagClockLocked;
    return flags;
}

} // namespace syncbeat
