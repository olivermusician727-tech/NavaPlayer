// JNI wrapper around Signalsmith Stretch. The Kotlin names still say "RubberBand" so that no
// Kotlin code has to change. Calls on one handle are serialised by the Kotlin class.
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <vector>
#include "signalsmith-stretch.h"

namespace {
constexpr int kBlock = 1024;

struct Engine {
    const int channels;
    signalsmith::stretch::SignalsmithStretch<float> stretch{1L};
    std::vector<std::vector<float>> queue, out; // planar: waiting input, one block of output
    std::vector<const float*> inPtrs;
    std::vector<float*> outPtrs;
    std::vector<float> in, fifo; // interleaved
    size_t fifoRead = 0;
    double ratio = 1.0; // output frames per input frame (1 / speed)
    double due = 0.0;   // output frames owed for all input seen
    double lead = 0.0;  // the part of due that is still inside the stretcher as look-ahead
    long long made = 0; // output frames produced
    bool primed = false, finished = false;
    bool preserveFormants = false;

    Engine(int rate, int ch)
        : channels(ch), queue(ch), out(ch), inPtrs(ch), outPtrs(ch) {
        // 120 ms blocks, 30 ms interval, no split computation.
        stretch.presetDefault(ch, static_cast<float>(rate), false);
        fifo.reserve(static_cast<size_t>(ch) * 32768);
    }

    void setPitch(double scale) {
        stretch.setTransposeSemitones(static_cast<float>(12.0 * std::log2(scale)));
    }

    // Off is the clean default: automatic formant detection turns mixed speech and music raspy.
    void setFormants(bool enable) {
        preserveFormants = enable;
        stretch.setFormantFactor(1.f, enable);
        if (enable) stretch.setFormantBase(0.f); // detect the fundamental
    }

    float** outputFor(int frames) {
        for (int c = 0; c < channels; c++) {
            out[c].resize(std::max(frames, 1));
            outPtrs[c] = out[c].data();
        }
        return outPtrs.data();
    }

    void keep(int frames) {
        for (int f = 0; f < frames; f++)
            for (int c = 0; c < channels; c++) fifo.push_back(out[c][f]);
        made += frames;
    }

    // Look-ahead needed before the first output lines up with the first input frame.
    int lookAhead() const { return stretch.outputSeekLength(static_cast<float>(1.0 / ratio)); }

    void prime(int frames) {
        stretch.outputSeek(queue, frames);
        for (auto& q : queue) q.erase(q.begin(), q.begin() + frames);
        primed = true;
    }

    // Runs everything queued through the stretcher, once there is enough to start.
    void run() {
        if (!primed) {
            const int need = lookAhead();
            if (static_cast<int>(queue[0].size()) < need) return;
            prime(need);
            lead = need * ratio;
            due = lead;
        }
        const int total = static_cast<int>(queue[0].size());
        for (int done = 0; done < total;) {
            const int n = std::min(total - done, kBlock);
            for (int c = 0; c < channels; c++) inPtrs[c] = queue[c].data() + done;
            due += n * ratio;
            const int m = static_cast<int>(std::max(0LL, std::llround(due - lead) - made));
            stretch.process(inPtrs.data(), n, outputFor(m), m);
            keep(m);
            done += n;
        }
        for (auto& q : queue) q.clear();
    }

    void add(const float* source, int frames) {
        for (int c = 0; c < channels; c++)
            for (int f = 0; f < frames; f++) queue[c].push_back(source[f * channels + c]);
        run();
    }

    // End of stream: everything still owed comes out.
    void finish() {
        finished = true;
        if (!primed) {
            const int have = static_cast<int>(queue[0].size());
            if (have == 0) return;
            // Shorter than the look-ahead: pad with silence, but owe only the real input.
            const int need = std::max(lookAhead(), have);
            for (auto& q : queue) q.resize(need, 0.f);
            prime(need);
            for (auto& q : queue) q.clear();
            due = have * ratio;
        }
        const int rest = static_cast<int>(std::max(0LL, std::llround(due) - made));
        if (rest > 0) {
            stretch.flush(outputFor(rest), rest, static_cast<float>(1.0 / ratio));
            keep(rest);
        }
    }

    void reset() {
        stretch.reset();
        for (auto& q : queue) q.clear();
        fifo.clear();
        fifoRead = 0;
        due = lead = 0.0;
        made = 0;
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

// Speed only. The ratio is output length / input length.
JNI_FN(void, setTimeRatio)(JNIEnv*, jobject, jlong handle, jdouble ratio) {
    if (handle && ratio > 0) engine(handle)->ratio = std::min(std::max<double>(ratio, 0.1), 10.0);
}

// Pitch only.
JNI_FN(void, setPitchScale)(JNIEnv*, jobject, jlong handle, jdouble scale) {
    if (!handle || !(scale > 0)) return;
    try { engine(handle)->setPitch(scale); }
    catch (...) {}
}

// The pitch setting is separate inside the library and stays as it is.
JNI_FN(void, setFormantPreservation)(JNIEnv*, jobject, jlong handle, jboolean enable) {
    if (!handle) return;
    try { engine(handle)->setFormants(enable); }
    catch (...) {}
}

// Returns frames written, or -1 on error. A full output means more may be waiting: call with 0 frames.
JNI_FN(jint, process)(JNIEnv* env, jobject, jlong handle, jfloatArray input, jint frames,
                      jfloatArray output, jint maxFrames, jboolean final) {
    Engine* e = engine(handle);
    if (!e || !input || !output || frames < 0 || maxFrames <= 0) return -1;
    const jlong ch = e->channels;
    if (frames * ch > env->GetArrayLength(input) || maxFrames * ch > env->GetArrayLength(output)) return -1;
    try {
        if (!e->finished) {
            if (frames > 0) {
                e->in.resize(frames * ch);
                env->GetFloatArrayRegion(input, 0, static_cast<jsize>(frames * ch), e->in.data());
                e->add(e->in.data(), frames);
            }
            if (final) e->finish();
        }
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
    if (!handle) return;
    try { engine(handle)->reset(); }
    catch (...) {}
}

JNI_FN(void, destroy)(JNIEnv*, jobject, jlong handle) {
    delete engine(handle);
}
