#include "AudioEngine.h"

#include <android/log.h>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sstream>
#include <sys/eventfd.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

namespace syncbeat {

namespace {
constexpr const char* kTag = "SyncBeatNative";
constexpr double kFullScale = 32768.0;
constexpr double kDbFloor = -96.0;
} // namespace

AudioEngine::AudioEngine()
    : dataCallback_(std::make_shared<DataCallback>(*this)),
      errorCallback_(std::make_shared<ErrorCallback>(*this)) {
    testBeat_.configure(kTargetSampleRate);
}

AudioEngine::~AudioEngine() {
    stop();
}

int64_t AudioEngine::monotonicNowNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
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
    delayController_.reset();
    resetTelemetry();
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
    readerRunning_.store(true, std::memory_order_release);
    pipeReaderThread_ = std::thread(&AudioEngine::pipeReaderLoop, this, pipeReadFd_, stopEventFd_);
    return static_cast<int32_t>(oboe::Result::OK);
}

int32_t AudioEngine::reopenOutputStream() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    if (static_cast<Mode>(mode_.load(std::memory_order_acquire)) != Mode::Capture) {
        return static_cast<int32_t>(oboe::Result::ErrorInvalidState);
    }

    if (stream_) {
        stream_->stop();
        stream_->close();
        stream_.reset();
    }

    // Clear stale disconnect flag before opening replacement stream; keep pipe reader,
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

    ringBuffer_.reset();
    delayController_.reset();
    resetTelemetry();
    mode_.store(static_cast<int32_t>(Mode::TestBeat), std::memory_order_release);

    const int32_t openResult = openAndStartStream();
    if (openResult != static_cast<int32_t>(oboe::Result::OK)) {
        mode_.store(static_cast<int32_t>(Mode::Idle), std::memory_order_release);
        return openResult;
    }
    return static_cast<int32_t>(oboe::Result::OK);
}

void AudioEngine::stop() {
    std::lock_guard<std::mutex> lock(lifecycleMutex_);
    stopInternal();
}

void AudioEngine::stopInternal() {
    // Signal and join the pipe reader thread first so its fds are closed cleanly.
    readerRunning_.store(false, std::memory_order_release);
    if (stopEventFd_ >= 0) {
        const uint64_t wake = 1;
        const ssize_t ignored = ::write(stopEventFd_, &wake, sizeof(wake));
        (void)ignored;
    }
    if (pipeReaderThread_.joinable()) {
        pipeReaderThread_.join();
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
    actualSampleRate_.store(0, std::memory_order_relaxed);
    framesPerBurst_.store(0, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> infoLock(infoMutex_);
        streamInfo_ = "Idle";
    }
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

    // Recompute the test click table for the actual stream sample rate.
    testBeat_.configure(sampleRate);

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

void AudioEngine::pipeReaderLoop(int pipeReadFd, int stopEventFd) {
    // Best-effort elevated priority matching Android THREAD_PRIORITY_AUDIO (-16).
    setpriority(PRIO_PROCESS, 0, -16);

    uint8_t chunkBuf[kChunkBytes];
    size_t carryBytes = 0;

    struct pollfd fds[2];
    fds[0].fd = pipeReadFd;
    fds[0].events = POLLIN;
    fds[1].fd = stopEventFd;
    fds[1].events = POLLIN;

    while (readerRunning_.load(std::memory_order_acquire)) {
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
            while (readerRunning_.load(std::memory_order_acquire)) {
                const ssize_t n = ::read(
                    pipeReadFd,
                    chunkBuf + carryBytes,
                    kChunkBytes - carryBytes);
                if (n > 0) {
                    const size_t totalBytes = carryBytes + static_cast<size_t>(n);
                    const size_t alignedBytes = totalBytes & ~size_t(3);
                    const size_t remainder = totalBytes - alignedBytes;

                    if (alignedBytes > 0) {
                        const int32_t framesRead = static_cast<int32_t>(alignedBytes / 4);
                        const auto* samples = reinterpret_cast<const int16_t*>(chunkBuf);
                        updatePcmTelemetry(samples, framesRead);

                        const size_t written = ringBuffer_.write(samples, static_cast<size_t>(framesRead));
                        if (written < static_cast<size_t>(framesRead)) {
                            overflowDroppedFrames_.fetch_add(
                                static_cast<int64_t>(framesRead - written),
                                std::memory_order_relaxed);
                        }
                    }

                    if (remainder > 0) {
                        std::memmove(chunkBuf, chunkBuf + alignedBytes, remainder);
                    }
                    carryBytes = remainder;
                    continue;
                }

                if (n == 0) {
                    __android_log_print(ANDROID_LOG_INFO, kTag, "PCM pipe reached EOF");
                    pipeEnded_.store(true, std::memory_order_release);
                    readerRunning_.store(false, std::memory_order_release);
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
                readerRunning_.store(false, std::memory_order_release);
                break;
            }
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

    if (currentMode == Mode::Capture) {
        engine_.delayController_.render(engine_.ringBuffer_, out, numFrames);
    } else if (currentMode == Mode::TestBeat) {
        engine_.testBeat_.render(out, numFrames);
        engine_.updatePcmTelemetry(out, numFrames);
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

    if (outDoubles != nullptr) {
        outDoubles[0] = rmsAmplitude_.load(std::memory_order_relaxed);
        outDoubles[1] = rmsDb_.load(std::memory_order_relaxed);
    }
    if (outLongs != nullptr) {
        outLongs[0] = totalFrames_.load(std::memory_order_relaxed);
        outLongs[1] = nonZeroFrames_.load(std::memory_order_relaxed);
        outLongs[2] = elapsedMs;
        outLongs[3] = static_cast<int64_t>(ringBuffer_.availableToReadApprox());
        outLongs[4] = lastXRunCount_.load(std::memory_order_relaxed);
        outLongs[5] = actualSampleRate_.load(std::memory_order_relaxed);
        outLongs[6] = framesPerBurst_.load(std::memory_order_relaxed);
        outLongs[7] = overflowDroppedFrames_.load(std::memory_order_relaxed);
        outLongs[8] = delayController_.reprimeCount();
        outLongs[9] = delayController_.trimCount();
        outLongs[10] = lastErrorCode_.load(std::memory_order_relaxed);
    }

    int32_t flags = 0;
    if (delayController_.isPrimed()) flags |= kFlagPrimed;
    if (pipeEnded_.load(std::memory_order_acquire)) flags |= kFlagPipeEnded;
    if (streamDisconnected_.load(std::memory_order_acquire)) flags |= kFlagStreamDisconnected;
    return flags;
}

} // namespace syncbeat
