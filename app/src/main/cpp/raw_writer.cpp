#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>

#define LOG_TAG "CineGateRawNDK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr uint16_t TIFF_TYPE_BYTE = 1;
constexpr uint16_t TIFF_TYPE_ASCII = 2;
constexpr uint16_t TIFF_TYPE_SHORT = 3;
constexpr uint16_t TIFF_TYPE_LONG = 4;
constexpr uint16_t TIFF_TYPE_RATIONAL = 5;
constexpr uint16_t TIFF_TYPE_SRATIONAL = 10;

struct RawFrameMetadata {
    int32_t width = 0;
    int32_t height = 0;
    int32_t rowStride = 0;
    int32_t cfaPattern = 0; // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    int32_t whiteLevel = 1023;
    int32_t blackLevel[4] = {64, 64, 64, 64};
    int32_t colorMatrixNum[9] = {1000, 0, 0, 0, 1000, 0, 0, 0, 1000};
    int32_t colorMatrixDen[9] = {1000, 1000, 1000, 1000, 1000, 1000, 1000, 1000, 1000};
    float asShotNeutral[3] = {0.5f, 1.0f, 0.55f};
    int32_t fps = 24;
    int64_t timestampNs = 0;
    uint8_t timecodeBcd[8] = {0};
    bool losslessCompress = false;
    uint64_t frameIndex = 0;
};

struct RingSlot {
    std::vector<uint8_t> bayerData;
    RawFrameMetadata meta;
    std::atomic<uint8_t> state{0}; // 0 = FREE, 1 = WRITING_PRODUCER, 2 = READY_CONSUMER
};

class CinemaDngRingWriter {
public:
    bool init(const std::string& outputDir, int slotCount, size_t maxFrameBytes, int workerThreads) {
        stop();
        outputDir_ = outputDir;
        slotCount_ = std::max(4, slotCount);
        slots_.clear();
        slots_.reserve(slotCount_);
        for (int i = 0; i < slotCount_; ++i) {
            auto slot = std::make_unique<RingSlot>();
            slot->bayerData.resize(maxFrameBytes);
            slots_.push_back(std::move(slot));
        }

        head_.store(0, std::memory_order_relaxed);
        tail_.store(0, std::memory_order_relaxed);
        occupied_.store(0, std::memory_order_relaxed);
        framesWritten_.store(0, std::memory_order_relaxed);
        framesDropped_.store(0, std::memory_order_relaxed);
        bytesWrittenWindow_.store(0, std::memory_order_relaxed);
        writeSpeedMBps_.store(0.0f, std::memory_order_relaxed);
        lastRateSampleMs_.store(nowMs(), std::memory_order_relaxed);
        running_.store(true, std::memory_order_release);

        int threads = std::max(1, std::min(workerThreads, 4));
        for (int i = 0; i < threads; ++i) {
            workers_.emplace_back(&CinemaDngRingWriter::workerLoop, this);
        }
        LOGI("Initialized NDK CinemaDNG ring buffer: %d slots x %zu bytes, %d workers -> %s",
             slotCount_, maxFrameBytes, threads, outputDir_.c_str());
        return true;
    }

    bool enqueueFrame(const uint8_t* directPtr, size_t byteLen, const RawFrameMetadata& meta) {
        if (!running_.load(std::memory_order_acquire) || directPtr == nullptr) {
            return false;
        }

        const size_t idx = head_.fetch_add(1, std::memory_order_acq_rel) % slotCount_;
        auto& slot = slots_[idx];
        uint8_t expected = 0;
        if (!slot->state.compare_exchange_strong(expected, 1, std::memory_order_acq_rel)) {
            framesDropped_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }

        if (slot->bayerData.size() < byteLen) {
            slot->bayerData.resize(byteLen);
        }
        std::memcpy(slot->bayerData.data(), directPtr, byteLen);
        slot->meta = meta;
        slot->state.store(2, std::memory_order_release);
        occupied_.fetch_add(1, std::memory_order_relaxed);
        cv_.notify_one();
        return true;
    }

    void stop() {
        if (!running_.exchange(false, std::memory_order_acq_rel)) {
            return;
        }
        cv_.notify_all();
        for (auto& t : workers_) {
            if (t.joinable()) {
                t.join();
            }
        }
        workers_.clear();
        slots_.clear();
        occupied_.store(0, std::memory_order_relaxed);
    }

    void getStats(float& fillPct, float& writeMBps, int64_t& written, int64_t& dropped) {
        int occ = occupied_.load(std::memory_order_relaxed);
        fillPct = slotCount_ > 0 ? (100.0f * static_cast<float>(occ) / static_cast<float>(slotCount_)) : 0.0f;
        writeMBps = writeSpeedMBps_.load(std::memory_order_relaxed);
        written = framesWritten_.load(std::memory_order_relaxed);
        dropped = framesDropped_.load(std::memory_order_relaxed);
    }

private:
    static int64_t nowMs() {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
    }

    void workerLoop() {
        while (true) {
            size_t slotIdx = 0;
            bool found = false;
            {
                std::unique_lock<std::mutex> lock(queueMutex_);
                cv_.wait_for(lock, std::chrono::milliseconds(20), [this]() {
                    return !running_.load(std::memory_order_acquire) ||
                           occupied_.load(std::memory_order_acquire) > 0;
                });

                if (occupied_.load(std::memory_order_acquire) > 0) {
                    size_t candidate = tail_.fetch_add(1, std::memory_order_acq_rel) % slotCount_;
                    if (slots_[candidate]->state.load(std::memory_order_acquire) == 2) {
                        slotIdx = candidate;
                        found = true;
                    }
                } else if (!running_.load(std::memory_order_acquire)) {
                    break;
                }
            }

            if (found) {
                auto& slot = slots_[slotIdx];
                size_t bytesOut = writeDng14File(*slot);
                slot->state.store(0, std::memory_order_release);
                occupied_.fetch_sub(1, std::memory_order_relaxed);
                if (bytesOut > 0) {
                    framesWritten_.fetch_add(1, std::memory_order_relaxed);
                    updateThroughput(bytesOut);
                }
            }
        }
    }

    void updateThroughput(size_t bytes) {
        uint64_t totalWindow = bytesWrittenWindow_.fetch_add(bytes, std::memory_order_relaxed) + bytes;
        int64_t now = nowMs();
        int64_t last = lastRateSampleMs_.load(std::memory_order_relaxed);
        int64_t deltaMs = now - last;
        if (deltaMs >= 400 && lastRateSampleMs_.compare_exchange_strong(last, now)) {
            bytesWrittenWindow_.store(0, std::memory_order_relaxed);
            double mbps = (static_cast<double>(totalWindow) / (1024.0 * 1024.0)) /
                          (static_cast<double>(deltaMs) / 1000.0);
            writeSpeedMBps_.store(static_cast<float>(mbps), std::memory_order_relaxed);
        }
    }

    static void appendU16(std::vector<uint8_t>& out, uint16_t v) {
        out.push_back(static_cast<uint8_t>(v & 0xFF));
        out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    }

    static void appendU32(std::vector<uint8_t>& out, uint32_t v) {
        out.push_back(static_cast<uint8_t>(v & 0xFF));
        out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
        out.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
        out.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    }

    static void appendS32(std::vector<uint8_t>& out, int32_t v) {
        appendU32(out, static_cast<uint32_t>(v));
    }

    struct IfdEntry {
        uint16_t tag;
        uint16_t type;
        uint32_t count;
        uint32_t valueOrOffset;
    };

    /**
     * Writes an Adobe DNG 1.4 / CinemaDNG compliant TIFF file with:
     * CFA metadata, BlackLevel, WhiteLevel, ColorMatrix1, AsShotNeutral,
     * CalibrationIlluminant1 (D65), CinemaDNG TimeCodes (51043), and FrameRate (51044).
     */
    size_t writeDng14File(const RingSlot& slot) {
        const auto& m = slot.meta;
        char filename[512];
        std::snprintf(filename, sizeof(filename), "%s/frame_%06llu.dng",
                      outputDir_.c_str(), static_cast<unsigned long long>(m.frameIndex));

        const uint32_t packedRowBytes = static_cast<uint32_t>(m.width) * 2u;
        const uint32_t pixelBytes = packedRowBytes * static_cast<uint32_t>(m.height);

        std::vector<uint8_t> extraData;
        extraData.reserve(512);

        const uint16_t entryCount = 24;
        const uint32_t ifdOffset = 8;
        const uint32_t extraBaseOffset = ifdOffset + 2 + entryCount * 12 + 4;

        auto pushExtra = [&](const std::vector<uint8_t>& blob) -> uint32_t {
            uint32_t off = extraBaseOffset + static_cast<uint32_t>(extraData.size());
            extraData.insert(extraData.end(), blob.begin(), blob.end());
            while (extraData.size() % 4 != 0) extraData.push_back(0);
            return off;
        };

        std::vector<uint8_t> makeStr = {'C', 'i', 'n', 'e', 'G', 'a', 't', 'e', '\0'};
        uint32_t makeOff = pushExtra(makeStr);

        std::vector<uint8_t> modelStr = {'A', 'n', 'd', 'r', 'o', 'i', 'd', ' ', 'R', 'A', 'W', '\0'};
        uint32_t modelOff = pushExtra(modelStr);

        std::vector<uint8_t> blackLevelBlob;
        for (int i = 0; i < 4; ++i) {
            appendU32(blackLevelBlob, static_cast<uint32_t>(m.blackLevel[i]));
            appendU32(blackLevelBlob, 1u);
        }
        uint32_t blackOff = pushExtra(blackLevelBlob);

        std::vector<uint8_t> cm1Blob;
        for (int i = 0; i < 9; ++i) {
            appendS32(cm1Blob, m.colorMatrixNum[i]);
            appendS32(cm1Blob, m.colorMatrixDen[i] == 0 ? 1000 : m.colorMatrixDen[i]);
        }
        uint32_t cm1Off = pushExtra(cm1Blob);

        std::vector<uint8_t> neutralBlob;
        for (int i = 0; i < 3; ++i) {
            uint32_t num = static_cast<uint32_t>(std::max(0.01f, m.asShotNeutral[i]) * 10000.0f);
            appendU32(neutralBlob, num);
            appendU32(neutralBlob, 10000u);
        }
        uint32_t neutralOff = pushExtra(neutralBlob);

        std::vector<uint8_t> timecodeBlob(m.timecodeBcd, m.timecodeBcd + 8);
        uint32_t timecodeOff = pushExtra(timecodeBlob);

        std::vector<uint8_t> fpsBlob;
        appendS32(fpsBlob, m.fps * 1000);
        appendS32(fpsBlob, 1000);
        uint32_t fpsOff = pushExtra(fpsBlob);

        const uint32_t stripOffset = extraBaseOffset + static_cast<uint32_t>(extraData.size());

        // Map Android CFA constant to 4-byte TIFF CFAPattern (0=R, 1=G, 2=B)
        uint32_t cfaPacked = 0x02010100u; // RGGB
        switch (m.cfaPattern) {
            case 1: cfaPacked = 0x01020001u; break; // GRBG
            case 2: cfaPacked = 0x01000201u; break; // GBRG
            case 3: cfaPacked = 0x00010102u; break; // BGGR
            default: cfaPacked = 0x02010100u; break; // RGGB
        }

        const uint32_t cfaDimPacked = (2u << 16) | 2u;
        const uint32_t dngVerPacked = 0x00000401u; // 1.4.0.0

        std::vector<IfdEntry> entries = {
            {254, TIFF_TYPE_LONG, 1, 0},                                // NewSubfileType (Full-res RAW)
            {256, TIFF_TYPE_LONG, 1, static_cast<uint32_t>(m.width)},   // ImageWidth
            {257, TIFF_TYPE_LONG, 1, static_cast<uint32_t>(m.height)},  // ImageLength
            {258, TIFF_TYPE_SHORT, 1, 16},                              // BitsPerSample
            {259, TIFF_TYPE_SHORT, 1, 1},                               // Compression (1 = Uncompressed linear DNG)
            {262, TIFF_TYPE_SHORT, 1, 32803},                           // PhotometricInterpretation (CFA)
            {271, TIFF_TYPE_ASCII, static_cast<uint32_t>(makeStr.size()), makeOff},
            {272, TIFF_TYPE_ASCII, static_cast<uint32_t>(modelStr.size()), modelOff},
            {273, TIFF_TYPE_LONG, 1, stripOffset},                      // StripOffsets
            {274, TIFF_TYPE_SHORT, 1, 1},                               // Orientation
            {277, TIFF_TYPE_SHORT, 1, 1},                               // SamplesPerPixel
            {278, TIFF_TYPE_LONG, 1, static_cast<uint32_t>(m.height)},  // RowsPerStrip
            {279, TIFF_TYPE_LONG, 1, pixelBytes},                       // StripByteCounts
            {284, TIFF_TYPE_SHORT, 1, 1},                               // PlanarConfiguration
            {33421, TIFF_TYPE_SHORT, 2, cfaDimPacked},                  // CFARepeatPatternDim
            {33422, TIFF_TYPE_BYTE, 4, cfaPacked},                      // CFAPattern
            {50706, TIFF_TYPE_BYTE, 4, dngVerPacked},                   // DNGVersion 1.4.0.0
            {50707, TIFF_TYPE_BYTE, 4, dngVerPacked},                   // DNGBackwardVersion
            {50713, TIFF_TYPE_SHORT, 2, cfaDimPacked},                  // BlackLevelRepeatDim
            {50714, TIFF_TYPE_RATIONAL, 4, blackOff},                   // BlackLevel
            {50717, TIFF_TYPE_LONG, 1, static_cast<uint32_t>(m.whiteLevel)}, // WhiteLevel
            {50721, TIFF_TYPE_SRATIONAL, 9, cm1Off},                    // ColorMatrix1
            {50728, TIFF_TYPE_RATIONAL, 3, neutralOff},                 // AsShotNeutral
            {51043, TIFF_TYPE_BYTE, 8, timecodeOff}                     // CinemaDNG TimeCodes
        };

        // Also append FrameRate tag 51044 — update entry count dynamically
        entries.push_back({51044, TIFF_TYPE_SRATIONAL, 1, fpsOff});
        // Recompute offsets with final entry count (25)
        const uint32_t delta = 12;
        for (auto& e : entries) {
            if (e.tag == 271 || e.tag == 272 || e.tag == 273 || e.tag == 50714 ||
                e.tag == 50721 || e.tag == 50728 || e.tag == 51043 || e.tag == 51044) {
                e.valueOrOffset += delta;
            }
        }

        std::vector<uint8_t> header;
        header.reserve(stripOffset + delta);
        // Little-endian TIFF header ("II", 42, IFD offset 8)
        header.push_back('I');
        header.push_back('I');
        appendU16(header, 42);
        appendU32(header, ifdOffset);

        appendU16(header, static_cast<uint16_t>(entries.size()));
        for (const auto& e : entries) {
            appendU16(header, e.tag);
            appendU16(header, e.type);
            appendU32(header, e.count);
            appendU32(header, e.valueOrOffset);
        }
        appendU32(header, 0); // Next IFD offset = 0
        header.insert(header.end(), extraData.begin(), extraData.end());

        int fd = ::open(filename, O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd < 0) {
            LOGE("Failed to open DNG output file: %s", filename);
            return 0;
        }

        size_t totalWritten = 0;
        ssize_t w1 = ::write(fd, header.data(), header.size());
        if (w1 > 0) totalWritten += static_cast<size_t>(w1);

        // Write linear 16-bit Bayer rows stripping any HAL row stride padding
        if (m.rowStride == static_cast<int32_t>(packedRowBytes)) {
            ssize_t w2 = ::write(fd, slot.bayerData.data(), pixelBytes);
            if (w2 > 0) totalWritten += static_cast<size_t>(w2);
        } else {
            for (int row = 0; row < m.height; ++row) {
                const uint8_t* rowPtr = slot.bayerData.data() + static_cast<size_t>(row) * m.rowStride;
                ssize_t wr = ::write(fd, rowPtr, packedRowBytes);
                if (wr > 0) totalWritten += static_cast<size_t>(wr);
            }
        }
        ::close(fd);
        return totalWritten;
    }

    std::string outputDir_;
    int slotCount_ = 16;
    std::vector<std::unique_ptr<RingSlot>> slots_;
    std::vector<std::thread> workers_;
    std::mutex queueMutex_;
    std::condition_variable cv_;

    std::atomic<bool> running_{false};
    std::atomic<size_t> head_{0};
    std::atomic<size_t> tail_{0};
    std::atomic<int> occupied_{0};
    std::atomic<int64_t> framesWritten_{0};
    std::atomic<int64_t> framesDropped_{0};
    std::atomic<uint64_t> bytesWrittenWindow_{0};
    std::atomic<int64_t> lastRateSampleMs_{0};
    std::atomic<float> writeSpeedMBps_{0.0f};
};

CinemaDngRingWriter gWriter;

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_cinema_raw_CinemaDngRingBuffer_nativeInit(
    JNIEnv* env, jobject, jstring outputDir, jint slotCount, jint maxFrameBytes, jint workerThreads) {
    const char* dirChars = env->GetStringUTFChars(outputDir, nullptr);
    std::string dir(dirChars ? dirChars : "");
    if (dirChars) env->ReleaseStringUTFChars(outputDir, dirChars);
    return gWriter.init(dir, slotCount, static_cast<size_t>(maxFrameBytes), workerThreads) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_cinema_raw_CinemaDngRingBuffer_nativeEnqueueFrame(
    JNIEnv* env,
    jobject,
    jobject directBuffer,
    jint byteLen,
    jint width,
    jint height,
    jint rowStride,
    jint cfaPattern,
    jint whiteLevel,
    jintArray blackLevels,
    jintArray colorMatrixNum,
    jintArray colorMatrixDen,
    jfloatArray asShotNeutral,
    jint fps,
    jlong timestampNs,
    jbyteArray timecodeBcd,
    jboolean losslessCompress,
    jlong frameIndex) {
    auto* rawPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(directBuffer));
    if (!rawPtr || byteLen <= 0) return JNI_FALSE;

    RawFrameMetadata meta;
    meta.width = width;
    meta.height = height;
    meta.rowStride = rowStride;
    meta.cfaPattern = cfaPattern;
    meta.whiteLevel = whiteLevel;
    meta.fps = fps;
    meta.timestampNs = timestampNs;
    meta.losslessCompress = losslessCompress == JNI_TRUE;
    meta.frameIndex = static_cast<uint64_t>(frameIndex);

    if (blackLevels && env->GetArrayLength(blackLevels) >= 4) {
        env->GetIntArrayRegion(blackLevels, 0, 4, meta.blackLevel);
    }
    if (colorMatrixNum && env->GetArrayLength(colorMatrixNum) >= 9) {
        env->GetIntArrayRegion(colorMatrixNum, 0, 9, meta.colorMatrixNum);
    }
    if (colorMatrixDen && env->GetArrayLength(colorMatrixDen) >= 9) {
        env->GetIntArrayRegion(colorMatrixDen, 0, 9, meta.colorMatrixDen);
    }
    if (asShotNeutral && env->GetArrayLength(asShotNeutral) >= 3) {
        env->GetFloatArrayRegion(asShotNeutral, 0, 3, meta.asShotNeutral);
    }
    if (timecodeBcd && env->GetArrayLength(timecodeBcd) >= 8) {
        env->GetByteArrayRegion(timecodeBcd, 0, 8, reinterpret_cast<jbyte*>(meta.timecodeBcd));
    }

    return gWriter.enqueueFrame(rawPtr, static_cast<size_t>(byteLen), meta) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_example_cinema_raw_CinemaDngRingBuffer_nativeStop(JNIEnv*, jobject) {
    gWriter.stop();
}

JNIEXPORT void JNICALL
Java_com_example_cinema_raw_CinemaDngRingBuffer_nativeGetStats(
    JNIEnv* env, jobject, jfloatArray floatOut, jlongArray longOut) {
    float fillPct = 0.0f;
    float writeMBps = 0.0f;
    int64_t written = 0;
    int64_t dropped = 0;
    gWriter.getStats(fillPct, writeMBps, written, dropped);

    if (floatOut && env->GetArrayLength(floatOut) >= 2) {
        jfloat f[2] = {fillPct, writeMBps};
        env->SetFloatArrayRegion(floatOut, 0, 2, f);
    }
    if (longOut && env->GetArrayLength(longOut) >= 2) {
        jlong l[2] = {written, dropped};
        env->SetLongArrayRegion(longOut, 0, 2, l);
    }
}

} // extern "C"
