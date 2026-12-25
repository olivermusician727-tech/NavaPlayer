// JNI wrapper around Rubber Band. Calls on one handle are serialised by the Kotlin class.
#include <jni.h>
#include <algorithm>
#include <memory>
#include <vector>
#include "rubberband/RubberBandStretcher.h"

using RubberBand::RubberBandStretcher;

namespace {
constexpr int kBlock = 1024;

struct Engine {
    const int channels;
    RubberBandStretcher stretcher;
    std::vector<std::vector<float>> planar;
    std::vector<float*> ptrs;
    std::vector<float> in, fifo;   // interleaved
    size_t fifoRead = 0, discard = 0;
    bool primed = false, finished = false;

    Engine(int rate, int ch)
        : channels(ch),
          stretcher(rate, ch,
                    RubberBandStretcher::OptionProcessRealTime |
                    RubberBandStretcher::OptionEngineFiner |
                    RubberBandStretcher::OptionFormantPreserved |
                    RubberBandStretcher::OptionPitchHighQuality |
                    RubberBandStretcher::OptionTransientsMixed |
                    RubberBandStretcher::OptionChannelsTogether),
          planar(ch, std::vector<float>(kBlock)), ptrs(ch) {
        for (int c = 0; c < ch; c++) ptrs[c] = planar[c].data();
        stretcher.setMaxProcessSize(kBlock);
        fifo.reserve(static_cast<size_t>(ch) * 32768);
    }

    void drain() {
        int available;
        while ((available = stretcher.available()) > 0) {
            size_t got = stretcher.retrieve(ptrs.data(), std::min(available, kBlock));
            if (got == 0) break;
            size_t skip = std::min(discard, got);
            discard -= skip;
            for (size_t f = skip; f < got; f++)
                for (int c = 0; c < channels; c++) fifo.push_back(planar[c][f]);
        }
    }

    // source == nullptr feeds silence.
    void feed(const float* source, int frames, bool final) {
        int done = 0;
        do {
            int n = std::min(frames - done, kBlock);
            for (int c = 0; c < channels; c++)
                for (int f = 0; f < n; f++)
                    planar[c][f] = source ? source[(done + f) * channels + c] : 0.f;
            done += n;
            stretcher.process(ptrs.data(), n, final && done == frames);
            drain();
        } while (done < frames);
    }

    // Start padding and delay trimming, so output lines up with input. Ratios must be set first.
    void prime() {
        primed = true;
        int pad = static_cast<int>(stretcher.getPreferredStartPad());
        discard = stretcher.getStartDelay();
        if (pad > 0) feed(nullptr, pad, false);
    }

    void reset() {
        stretcher.reset();
        fifo.clear();
        fifoRead = discard = 0;
        primed = finished = false;
    }
};

Engine* engine(jlong handle) { return reinterpret_cast<Engine*>(handle); }
}  // namespace

#define JNI_FN(type, name) extern "C" JNIEXPORT type JNICALL Java_com_example_player_RubberBandNative_##name

JNI_FN(jlong, create)(JNIEnv*, jobject, jint sampleRate, jint channels) {
    if (sampleRate <= 0 || channels <= 0 || channels > 8) return 0;
    try { return reinterpret_cast<jlong>(new Engine(sampleRate, channels)); }
    catch (...) { return 0; }
}

JNI_FN(void, setTimeRatio)(JNIEnv*, jobject, jlong handle, jdouble ratio) {
    if (handle && ratio > 0) engine(handle)->stretcher.setTimeRatio(ratio);
}

JNI_FN(void, setPitchScale)(JNIEnv*, jobject, jlong handle, jdouble scale) {
    if (handle && scale > 0) engine(handle)->stretcher.setPitchScale(scale);
}

// Returns frames written, or -1 on error. A full output means more may be waiting: call with 0 frames.
JNI_FN(jint, process)(JNIEnv* env, jobject, jlong handle, jfloatArray input, jint frames,
                      jfloatArray output, jint maxFrames, jboolean final) {
    Engine* e = engine(handle);
    if (!e || !input || !output || frames < 0 || maxFrames <= 0) return -1;
    const jlong ch = e->channels;
    if (frames * ch > env->GetArrayLength(input) || maxFrames * ch > env->GetArrayLength(output)) return -1;
    try {
        if (!e->finished && (frames > 0 || final)) {
            if (!e->primed) e->prime();
            e->in.resize(frames * ch);
            if (frames > 0) env->GetFloatArrayRegion(input, 0, static_cast<jsize>(frames * ch), e->in.data());
            e->feed(e->in.data(), frames, final);
            if (final) e->finished = true;
        }
        if (e->finished) e->drain();
        size_t n = std::min<size_t>(maxFrames, (e->fifo.size() - e->fifoRead) / ch);
        if (n > 0) env->SetFloatArrayRegion(output, 0, static_cast<jsize>(n * ch), e->fifo.data() + e->fifoRead);
        e->fifoRead += n * ch;
        if (e->fifoRead == e->fifo.size()) {
            e->fifo.clear();
            e->fifoRead = 0;
        } else if (e->fifoRead > static_cast<size_t>(16384) * ch) {
            // A tail is still unread: drop the consumed prefix so long tracks don't grow the buffer.
            e->fifo.erase(e->fifo.begin(), e->fifo.begin() + e->fifoRead);
            e->fifoRead = 0;
        }
        return static_cast<jint>(n);
    } catch (...) {
        return -1;
    }
}

JNI_FN(void, reset)(JNIEnv*, jobject, jlong handle) {
    if (handle) engine(handle)->reset();
}

JNI_FN(void, destroy)(JNIEnv*, jobject, jlong handle) {
    delete engine(handle);
}
