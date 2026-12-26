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
constexpr int64_t kMaxTestBeatLagNs = 25000000LL; // 25 ms
constexpr int kHostUdpSndBufBytes = 128 * 1024;
constexpr int kClientUdpRcvBufBytes = 256 * 1024;
constexpr int kMaxDrainDatagrams = 512;
} // namespace

AudioEngine::AudioEngine()
    : dataCallback_(std::make_shared<DataCallback>(*this)),
      errorCallback_(std::make_shared<ErrorCallback>(*this)) {
    testBeat_.configure(kTargetSampleRate);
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

    // Clear stale disconnect flag before opening replacement stream; keep worker thread,
    // ring buffer, and cumulative telemetry intact.
    streamDisconnected_.store(false, std::memory_order_release);
    lastErrorCode_.store(0, std::memory_order_relaxed);
    lastXRunCount_.store(0, std::memory_order_relaxed);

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
    // Signal and join the active worker thread first so its fds are closed cleanly.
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
    jitterHeldPackets_.store(0, std::memory_order_relaxed);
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
    clientAddr_ = addr;
    hasClientTarget_ = true;
    __android_log_print(ANDROID_LOG_INFO, kTag, "Host UDP target set: %s:%d (session=%u)", clientIp, clientUdpPort, hostSessionId_);
    return true;
}

void AudioEngine::clearHostUdpTarget() {
    std::lock_guard<std::mutex> lock(hostUdpMutex_);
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

int32_t AudioEngine::startClientPlayback(const char* hostIp, int hostUdpPort, uint32_t sessionId) {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    stopInternal();

    if (hostIp == nullptr || hostUdpPort <= 0 || hostUdpPort > 65535) {
        return static_cast<int32_t>(oboe::Result::ErrorIllegalArgument);
    }

    sockaddr_in hostAddr{};
    hostAddr.sin_family = AF_INET;
    hostAddr.sin_port = htons(static_cast<uint16_t>(hostUdpPort));
    if (::inet_pton(AF_INET, hostIp, &hostAddr.sin_addr) != 1) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Invalid Host IPv4: %s", hostIp);
        return static_cast<int32_t>(oboe::Result::ErrorIllegalArgument);
    }

    int udpFd = -1;
    {
        std::lock_guard<std::mutex> udpLock(clientUdpMutex_);
        udpFd = clientUdpFd_;
    }
    if (udpFd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "startClientPlayback called before prepareClientUdp");
        return static_cast<int32_t>(oboe::Result::ErrorInvalidHandle);
    }

    const int stopEventFd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (stopEventFd < 0) {
        return static_cast<int32_t>(oboe::Result::ErrorInternal);
    }

    drainUdpSocket(udpFd);
    ringBuffer_.reset();
    delayController_.configure(DelayController::kTargetDelayFrames, DelayController::kClientMaxBufferFrames);
    delayController_.reset();
    jitterBuffer_.reset(sessionId);
    resetTelemetry();
    resetNetworkTelemetry();
    activeSessionId_.store(static_cast<int64_t>(sessionId), std::memory_order_relaxed);
    mode_.store(static_cast<int32_t>(Mode::ClientReceive), std::memory_order_release);

    const int32_t openResult = openAndStartStream();
    if (openResult != static_cast<int32_t>(oboe::Result::OK)) {
        mode_.store(static_cast<int32_t>(Mode::Idle), std::memory_order_release);
        activeSessionId_.store(0, std::memory_order_relaxed);
        ::close(stopEventFd);
        return openResult;
    }

    stopEventFd_ = stopEventFd;
    workerRunning_.store(true, std::memory_order_release);
    workerThread_ = std::thread(
        &AudioEngine::clientUdpReceiverLoop,
        this,
        udpFd,
        stopEventFd_,
        hostAddr,
        sessionId);
    return static_cast<int32_t>(oboe::Result::OK);
}

void AudioEngine::stopClientPlayback() {
    stop();
    activeSessionId_.store(0, std::memory_order_relaxed);
}

void AudioEngine::closeClientUdp() {
    stop();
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

void AudioEngine::emitHostChunk(const int16_t* stereoSamples, int32_t frames, uint64_t captureMonoNs) {
    if (stereoSamples == nullptr || frames <= 0) return;

    updatePcmTelemetry(stereoSamples, frames);

    const size_t written = ringBuffer_.write(stereoSamples, static_cast<size_t>(frames));
    if (written < static_cast<size_t>(frames)) {
        overflowDroppedFrames_.fetch_add(
            static_cast<int64_t>(frames) - static_cast<int64_t>(written),
            std::memory_order_relaxed);
    }

    if (frames != static_cast<int32_t>(kAudioFrameCount)) return;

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
            captureMonoNs,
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
    // Best-effort elevated priority matching Android THREAD_PRIORITY_AUDIO (-16).
    setpriority(PRIO_PROCESS, 0, -16);

    alignas(int16_t) uint8_t chunkBuf[kChunkBytes];
    size_t carryBytes = 0;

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
                        emitHostChunk(
                            samples,
                            static_cast<int32_t>(kAudioFrameCount),
                            static_cast<uint64_t>(monotonicNowNs()));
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
        emitHostChunk(chunk, static_cast<int32_t>(kAudioFrameCount), static_cast<uint64_t>(nextNs));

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
                if (n < static_cast<ssize_t>(kPacketHeaderBytes)) continue;

                PacketHeader hdr{};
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
        jitterBuffer_.recordNackBatchSent();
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

void AudioEngine::clientUdpReceiverLoop(
    int udpFd,
    int stopEventFd,
    sockaddr_in hostAddr,
    uint32_t sessionId) {
    setpriority(PRIO_PROCESS, 0, -16);

    uint8_t rxBuf[kAudioPacketBytes + 64];
    int16_t pcmBuf[static_cast<size_t>(kAudioFrameCount) * kChannelCount];
    std::vector<uint32_t> nackSeqs;
    nackSeqs.reserve(kMaxNackSeqs);

    auto emitChunk = [this](const int16_t* stereoSamples, int32_t frames) {
        updatePcmTelemetry(stereoSamples, frames);
        const size_t written = ringBuffer_.write(stereoSamples, static_cast<size_t>(frames));
        if (written < static_cast<size_t>(frames)) {
            overflowDroppedFrames_.fetch_add(
                static_cast<int64_t>(frames) - static_cast<int64_t>(written),
                std::memory_order_relaxed);
        }
    };

    struct pollfd fds[2];
    fds[0].fd = udpFd;
    fds[0].events = POLLIN;
    fds[1].fd = stopEventFd;
    fds[1].events = POLLIN;

    while (workerRunning_.load(std::memory_order_acquire)) {
        const int timeoutMs = jitterBuffer_.hasPendingGap() ? 5 : 200;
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
            while (workerRunning_.load(std::memory_order_acquire)) {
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
                if (fromAddr.sin_addr.s_addr != hostAddr.sin_addr.s_addr) {
                    continue;
                }

                PacketHeader hdr{};
                if (!decodeAudioPacket(rxBuf, static_cast<size_t>(n), hdr, pcmBuf)) {
                    continue;
                }

                nackSeqs.clear();
                jitterBuffer_.onPacket(
                    hdr,
                    pcmBuf,
                    static_cast<uint64_t>(monotonicNowNs()),
                    emitChunk,
                    nackSeqs);
                if (!nackSeqs.empty()) {
                    sendNackBatch(udpFd, hostAddr, sessionId, nackSeqs);
                }
            }
        }

        nackSeqs.clear();
        jitterBuffer_.tick(static_cast<uint64_t>(monotonicNowNs()), emitChunk, nackSeqs);
        if (!nackSeqs.empty()) {
            sendNackBatch(udpFd, hostAddr, sessionId, nackSeqs);
        }
        publishJitterStats();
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

    if (currentMode == Mode::Capture ||
        currentMode == Mode::TestBeat ||
        currentMode == Mode::ClientReceive) {
        engine_.delayController_.render(engine_.ringBuffer_, out, numFrames);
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
    const int64_t startNs = startMonotonicNs_.load(std::memory_order_relaxed);
    const int64_t elapsedMs = startNs > 0
        ? std::max<int64_t>(0, (monotonicNowNs() - startNs) / 1000000LL)
        : 0;
    const auto currentMode = static_cast<Mode>(mode_.load(std::memory_order_relaxed));
    const int64_t heldPkts = currentMode == Mode::ClientReceive
        ? jitterHeldPackets_.load(std::memory_order_relaxed)
        : 0;
    const int64_t ringFrames = static_cast<int64_t>(ringBuffer_.availableToReadApprox());
    const int64_t totalFillFrames = ringFrames + heldPkts * static_cast<int64_t>(kAudioFrameCount);

    if (outDoubles != nullptr) {
        outDoubles[0] = rmsAmplitude_.load(std::memory_order_relaxed);
        outDoubles[1] = rmsDb_.load(std::memory_order_relaxed);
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
        outLongs[8] = delayController_.reprimeCount();
        outLongs[9] = delayController_.trimCount();
        outLongs[10] = lastErrorCode_.load(std::memory_order_relaxed);
        outLongs[11] = packetsSent_.load(std::memory_order_relaxed);
        outLongs[12] = packetsReceived_.load(std::memory_order_relaxed);
        outLongs[13] = packetsMissingDetected_.load(std::memory_order_relaxed);
        outLongs[14] = packetsRecoveredNack_.load(std::memory_order_relaxed);
        outLongs[15] = packetsUnrecoveredDropped_.load(std::memory_order_relaxed);
        outLongs[16] = currentMode == Mode::ClientReceive
            ? nackRequestsSent_.load(std::memory_order_relaxed)
            : nackRequestsReceived_.load(std::memory_order_relaxed);
        outLongs[17] = nackPacketsResent_.load(std::memory_order_relaxed);
        outLongs[18] = outOfOrderPackets_.load(std::memory_order_relaxed);
        outLongs[19] = lateOrDuplicatePackets_.load(std::memory_order_relaxed);
        outLongs[20] = currentMode == Mode::ClientReceive
            ? heldPkts
            : udpSendErrors_.load(std::memory_order_relaxed);
        outLongs[21] = activeSessionId_.load(std::memory_order_relaxed);
    }

    int32_t flags = 0;
    if (delayController_.isPrimed()) flags |= kFlagPrimed;
    if (pipeEnded_.load(std::memory_order_acquire)) flags |= kFlagPipeEnded;
    if (streamDisconnected_.load(std::memory_order_acquire)) flags |= kFlagStreamDisconnected;
    return flags;
}

} // namespace syncbeat
