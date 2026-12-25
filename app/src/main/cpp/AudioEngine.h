#pragma once

#include "AudioDsp.h"
#include "SpscRingBuffer.h"

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include <oboe/Oboe.h>

namespace syncbeat {

class AudioEngine {
public:
    static constexpr int32_t kTargetSampleRate = 48000;
    static constexpr int32_t kChannelCount = 2;
    static constexpr size_t kChunkBytes = 960; // 240 stereo frames * 4 bytes (5 ms)

    static constexpr int32_t kFlagPrimed = 1 << 0;
    static constexpr int32_t kFlagPipeEnded = 1 << 1;
    static constexpr int32_t kFlagStreamDisconnected = 1 << 2;

    enum class Mode : int32_t {
        Idle = 0,
        Capture = 1,
        TestBeat = 2,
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

    std::string getStreamInfo() const;

    // outDoubles length >= 2: [rmsAmplitude, rmsDb]
    // outLongs length >= 11: [totalFrames, nonZeroFrames, elapsedMs, bufferFillFrames,
    //                         xRunCount, sampleRate, framesPerBurst, overflowDroppedFrames,
    //                         reprimeCount, trimCount, lastErrorCode]
    // Returns flags bitmask (kFlagPrimed | kFlagPipeEnded | kFlagStreamDisconnected).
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
    void pipeReaderLoop(int pipeReadFd, int stopEventFd);
    void updatePcmTelemetry(const int16_t* stereoSamples, int32_t frames);
    void resetTelemetry();
    static int64_t monotonicNowNs();

    std::mutex lifecycleMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::shared_ptr<DataCallback> dataCallback_;
    std::shared_ptr<ErrorCallback> errorCallback_;

    std::thread pipeReaderThread_;
    int pipeReadFd_ = -1;
    int stopEventFd_ = -1;
    std::atomic<bool> readerRunning_{false};

    SpscRingBuffer ringBuffer_;
    DelayController delayController_;
    TestBeatGenerator testBeat_;

    std::atomic<int32_t> mode_{static_cast<int32_t>(Mode::Idle)};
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

    mutable std::mutex infoMutex_;
    std::string streamInfo_ = "Idle";
};

} // namespace syncbeat
