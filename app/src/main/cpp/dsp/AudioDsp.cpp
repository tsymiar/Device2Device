#include "AudioDsp.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace AudioDsp {
namespace {

const int FFT_SIZE = 512;
const int HOP_SIZE = FFT_SIZE / 2;
const int MAX_NOISE_FRAMES = 512;
const double PI = 3.14159265358979323846;

class FFT {
public:
    explicit FFT(int size) : n(size), rev(size), cosTable(n / 2), sinTable(n / 2) {
        int bits = 0;
        while ((1 << bits) < n) ++bits;
        for (int i = 0; i < n; i++) {
            int x = i;
            int r = 0;
            for (int b = 0; b < bits; b++) {
                r = (r << 1) | (x & 1);
                x >>= 1;
            }
            rev[i] = r;
        }
        for (int k = 0; k < n / 2; k++) {
            double angle = -2.0 * PI * k / n;
            cosTable[k] = std::cos(angle);
            sinTable[k] = std::sin(angle);
        }
    }

    void transform(std::vector<double> &re, std::vector<double> &im, bool inverse) const {
        for (int i = 0; i < n; i++) {
            if (i < rev[i]) {
                std::swap(re[i], re[rev[i]]);
                std::swap(im[i], im[rev[i]]);
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int j = 0; j < len / 2; j++) {
                    int idx = j * step;
                    double wr = cosTable[idx];
                    double wi = inverse ? -sinTable[idx] : sinTable[idx];
                    int u = i + j;
                    int v = u + len / 2;
                    double tr = wr * re[v] - wi * im[v];
                    double ti = wr * im[v] + wi * re[v];
                    re[v] = re[u] - tr;
                    im[v] = im[u] - ti;
                    re[u] += tr;
                    im[u] += ti;
                }
            }
        }
        if (inverse) {
            for (int i = 0; i < n; i++) {
                re[i] /= n;
                im[i] /= n;
            }
        }
    }

private:
    int n;
    std::vector<int> rev;
    std::vector<double> cosTable;
    std::vector<double> sinTable;
};

std::vector<double> hannWindow() {
    std::vector<double> window(FFT_SIZE);
    for (int i = 0; i < FFT_SIZE; i++) {
        window[i] = 0.5 - 0.5 * std::cos(2.0 * PI * i / (FFT_SIZE - 1));
    }
    return window;
}

void gatherFrame(const int16_t *pcm, int channel, int channels, int perChannel,
                 int start, const std::vector<double> &window,
                 std::vector<double> &re, std::vector<double> &im) {
    std::fill(re.begin(), re.end(), 0.0);
    std::fill(im.begin(), im.end(), 0.0);
    for (int i = 0; i < static_cast<int>(window.size()); i++) {
        int index = start + i;
        double value = index < perChannel ? pcm[index * channels + channel] : 0.0;
        re[i] = value * window[i];
    }
}

int16_t clampShort(double value) {
    double v = std::round(value);
    if (v > 32767.0) v = 32767.0;
    if (v < -32768.0) v = -32768.0;
    return static_cast<int16_t>(v);
}

std::vector<double> estimateNoise(const int16_t *pcm, int channels, int perChannel,
                                  const std::vector<double> &window, const FFT &fft) {
    std::vector<double> empty;
    if (perChannel < FFT_SIZE) return empty;

    int frames = (perChannel - FFT_SIZE) / HOP_SIZE + 1;
    int stride = std::max(1, frames / MAX_NOISE_FRAMES);
    int bins = FFT_SIZE / 2 + 1;

    std::vector<std::vector<double>> spectra(
            MAX_NOISE_FRAMES, std::vector<double>(bins, 0.0));
    std::vector<double> energies(MAX_NOISE_FRAMES, 0.0);
    std::vector<double> re(FFT_SIZE), im(FFT_SIZE);
    int count = 0;

    for (int f = 0; f < frames && count < MAX_NOISE_FRAMES; f += stride) {
        double *spectrum = spectra[count].data();
        double energy = 0.0;
        std::fill(spectrum, spectrum + bins, 0.0);
        for (int c = 0; c < channels; c++) {
            gatherFrame(pcm, c, channels, perChannel, f * HOP_SIZE, window, re, im);
            fft.transform(re, im, false);
            for (int k = 0; k < bins; k++) {
                double mag = std::sqrt(re[k] * re[k] + im[k] * im[k]);
                spectrum[k] += mag / channels;
                energy += mag * mag;
            }
        }
        energies[count] = energy;
        count++;
    }
    if (count == 0) return empty;

    std::vector<double> sorted(energies.begin(), energies.begin() + count);
    std::sort(sorted.begin(), sorted.end());
    double threshold = sorted[count * 3 / 10];

    std::vector<double> noise(bins, 0.0);
    int used = 0;
    for (int i = 0; i < count; i++) {
        if (energies[i] > threshold) continue;
        for (int k = 0; k < bins; k++) noise[k] += spectra[i][k];
        used++;
    }
    if (used == 0) return empty;
    for (int k = 0; k < bins; k++) noise[k] /= used;
    return noise;
}

struct Biquad {
    double b0 = 0, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    double z1 = 0, z2 = 0;

    int16_t process(int16_t input) {
        double x = input;
        double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return clampShort(y);
    }
};

std::vector<Biquad> createFilters(int type, int sampleRate, int channels, int cutoffHz) {
    std::vector<Biquad> filters;
    if (type <= 0) return filters;

    double nyquist = sampleRate / 2.0;
    double maxFreq = std::max(100.0, nyquist - 100.0);
    double requested = cutoffHz > 0 ? cutoffHz : 2000;
    double freq = std::max(50.0, std::min(maxFreq, requested));
    double w0 = 2.0 * PI * freq / sampleRate;
    double cosw = std::cos(w0);
    double alpha = std::sin(w0) / (2.0 * 0.70710678);

    double b0 = 0, b1 = 0, b2 = 0, a0 = 1, a1 = 0, a2 = 0;
    if (type == 2) {  // highpass
        b0 = (1.0 + cosw) / 2.0;
        b1 = -(1.0 + cosw);
        b2 = (1.0 + cosw) / 2.0;
        a0 = 1.0 + alpha;
        a1 = -2.0 * cosw;
        a2 = 1.0 - alpha;
    } else if (type == 3) {  // bandpass
        b0 = alpha;
        b1 = 0.0;
        b2 = -alpha;
        a0 = 1.0 + alpha;
        a1 = -2.0 * cosw;
        a2 = 1.0 - alpha;
    } else {  // lowpass
        b0 = (1.0 - cosw) / 2.0;
        b1 = 1.0 - cosw;
        b2 = (1.0 - cosw) / 2.0;
        a0 = 1.0 + alpha;
        a1 = -2.0 * cosw;
        a2 = 1.0 - alpha;
    }

    filters.resize(channels);
    for (auto &f : filters) {
        f.b0 = b0 / a0;
        f.b1 = b1 / a0;
        f.b2 = b2 / a0;
        f.a1 = a1 / a0;
        f.a2 = a2 / a0;
    }
    return filters;
}

/** 统一管理 mmap 与 fd，异常路径也能落盘并释放资源 */
struct MappedPcm {
    int fd = -1;
    int16_t *data = nullptr;
    size_t bytes = 0;

    ~MappedPcm() {
        if (data != nullptr && data != MAP_FAILED) {
            msync(data, bytes, MS_SYNC);
            munmap(data, bytes);
        }
        if (fd >= 0) close(fd);
    }
};

}  // namespace

/**
 * 人声识别与增强：
 * 1) 逐帧算频谱平坦度 + 300~3400Hz 语音带能量占比，识别"更像人声"的帧；
 * 2) 对识别为人声的帧提升语音带，对其余帧轻微压低，整体增益做时间平滑避免跳变。
 */
static bool enhanceVoiceDsp(int16_t *pcm, int perChannel, int channels, int sampleRate,
                            float strength, const ProgressCallback &progress) {
    strength = std::min(1.0f, std::max(0.0f, strength));
    if (strength <= 0.0f || channels <= 0 || perChannel < FFT_SIZE) return true;

    FFT fft(FFT_SIZE);
    std::vector<double> window = hannWindow();
    const int bins = FFT_SIZE / 2 + 1;
    const double hzPerBin = sampleRate / static_cast<double>(FFT_SIZE);
    int lowBin = std::max(1, static_cast<int>(300.0 / hzPerBin));
    int highBin = std::min(bins - 1, static_cast<int>(3400.0 / hzPerBin));
    if (highBin <= lowBin) return true;

    const int totalFrames = (perChannel + HOP_SIZE - 1) / HOP_SIZE;
    std::vector<double> bandRatio(totalFrames, 0.0);
    std::vector<double> flatness(totalFrames, 0.0);
    std::vector<double> re(FFT_SIZE), im(FFT_SIZE);

    for (int f = 0; f < totalFrames; f++) {
        if (progress && (f % 16 == 0)) {
            if (!progress(0.5 * f / std::max(1, totalFrames))) return false;
        }
        int pos = f * HOP_SIZE;
        for (int c = 0; c < channels; c++) {
            gatherFrame(pcm, c, channels, perChannel, pos, window, re, im);
            fft.transform(re, im, false);
            double sum = 0.0, logSum = 0.0, band = 0.0;
            for (int k = 1; k < bins; k++) {
                double mag2 = re[k] * re[k] + im[k] * im[k];
                sum += mag2;
                logSum += std::log(mag2 + 1e-9);
                if (k >= lowBin && k <= highBin) band += mag2;
            }
            double mean = sum / std::max(1, bins - 1);
            double geometric = std::exp(logSum / std::max(1, bins - 1));
            double flat = mean > 1e-9 ? geometric / mean : 1.0;
            flatness[f] += flat / channels;
            bandRatio[f] += (sum > 1e-9 ? band / sum : 0.0) / channels;
        }
    }

    std::vector<double> sortedFlat = flatness;
    std::sort(sortedFlat.begin(), sortedFlat.end());
    double flatThreshold = sortedFlat[sortedFlat.size() / 2] * 0.9 + 1e-6;

    std::vector<double> gains(totalFrames, 1.0);
    double smooth = 1.0;
    for (int f = 0; f < totalFrames; f++) {
        double voiceScore = 0.0;
        if (flatness[f] < flatThreshold && bandRatio[f] > 0.35) {
            double flatConf = (flatThreshold - flatness[f]) / (flatThreshold + 1e-6);
            double bandConf = (bandRatio[f] - 0.35) / 0.65;
            voiceScore = std::min(1.0, flatConf) * std::min(1.0, bandConf);
        }
        double target = 1.0 + strength * (1.0 + 0.8 * voiceScore) * voiceScore;
        target = std::min(2.5, target);
        smooth += (target - smooth) * 0.2;
        gains[f] = smooth;
    }

    int reportEvery = std::max(1, totalFrames / 100);
    for (int c = 0; c < channels; c++) {
        std::vector<double> overlap(FFT_SIZE, 0.0), norm(FFT_SIZE, 0.0);
        int f = 0;
        for (int pos = 0; pos < perChannel; pos += HOP_SIZE, f++) {
            gatherFrame(pcm, c, channels, perChannel, pos, window, re, im);
            fft.transform(re, im, false);
            double gain = gains[f];
            for (int k = 1; k < bins; k++) {
                double targetGain = (k >= lowBin && k <= highBin) ? gain : 1.0;
                re[k] *= targetGain;
                im[k] *= targetGain;
            }
            for (int k = 1; k < FFT_SIZE / 2; k++) {
                re[FFT_SIZE - k] = re[k];
                im[FFT_SIZE - k] = -im[k];
            }
            fft.transform(re, im, true);
            for (int i = 0; i < FFT_SIZE; i++) {
                overlap[i] += re[i] * window[i];
                norm[i] += window[i] * window[i];
            }
            for (int i = 0; i < HOP_SIZE; i++) {
                int index = pos + i;
                if (index >= perChannel) break;
                double value = norm[i] > 1e-6 ? overlap[i] / norm[i] : overlap[i];
                pcm[index * channels + c] = clampShort(value);
            }
            std::copy(overlap.begin() + HOP_SIZE, overlap.end(), overlap.begin());
            std::fill(overlap.begin() + HOP_SIZE, overlap.end(), 0.0);
            std::copy(norm.begin() + HOP_SIZE, norm.end(), norm.begin());
            std::fill(norm.begin() + HOP_SIZE, norm.end(), 0.0);

            if (progress && (f % reportEvery == 0 || pos + HOP_SIZE >= perChannel)) {
                double fraction = 0.5 + 0.5 * (c + static_cast<double>(pos + HOP_SIZE) / perChannel)
                        / channels;
                if (!progress(std::min(1.0, fraction))) return false;
            }
        }
    }
    return true;
}

/**
 * 高频重复波形去除：
 * 在全频段识别"持续出现"的窄带谱线（周期性波形的基频），
 * 再沿其整数倍频（谐波）一起做陷波衰减，强度越大压得越深。
 */
static bool removeHighFreqRepeats(int16_t *pcm, int perChannel, int channels, int sampleRate,
                                  float strength, const ProgressCallback &progress) {
    strength = std::min(1.0f, std::max(0.0f, strength));
    if (strength <= 0.0f || channels <= 0 || perChannel < FFT_SIZE) return true;

    FFT fft(FFT_SIZE);
    std::vector<double> window = hannWindow();
    const int bins = FFT_SIZE / 2 + 1;
    const int totalFrames = (perChannel + HOP_SIZE - 1) / HOP_SIZE;
    const int samples = std::max(1, totalFrames * channels);
    std::vector<double> magSum(bins, 0.0);
    std::vector<int> peakFrames(bins, 0);
    std::vector<double> re(FFT_SIZE), im(FFT_SIZE), mags(bins);

    int reportEvery = std::max(1, totalFrames / 50);
    for (int f = 0; f < totalFrames; f++) {
        if (progress && (f % reportEvery == 0)) {
            if (!progress(0.4 * f / totalFrames)) return false;
        }
        int pos = f * HOP_SIZE;
        for (int c = 0; c < channels; c++) {
            gatherFrame(pcm, c, channels, perChannel, pos, window, re, im);
            fft.transform(re, im, false);
            for (int k = 0; k < bins; k++) {
                mags[k] = std::sqrt(re[k] * re[k] + im[k] * im[k]);
                magSum[k] += mags[k];
            }
            for (int k = 1; k < bins - 1; k++) {
                if (mags[k] > mags[k - 1] * 1.15 && mags[k] > mags[k + 1] * 1.15) {
                    peakFrames[k]++;
                }
            }
        }
    }

    // 持续谱线：出现比例高、平均能量足够，按能量挑前几个作为基频
    std::vector<int> candidates;
    for (int k = 1; k < bins - 1; k++) {
        double avg = magSum[k] / samples;
        double ratio = static_cast<double>(peakFrames[k]) / samples;
        if (avg > 2.0 && ratio > 0.3) candidates.push_back(k);
    }
    std::sort(candidates.begin(), candidates.end(), [&](int a, int b) {
        return magSum[a] > magSum[b];
    });

    std::vector<double> notch(bins, 1.0);
    const int maxRoots = 4;
    for (int idx = 0; idx < static_cast<int>(candidates.size()) && idx < maxRoots; idx++) {
        int root = candidates[idx];
        for (int harmonic = 1; root * harmonic < bins; harmonic++) {
            int k = root * harmonic;
            double ratio = static_cast<double>(peakFrames[root]) / samples;
            double depth = strength * std::min(1.0, ratio * 1.5);
            double gain = std::max(0.05, 1.0 - depth);
            notch[k] = std::min(notch[k], gain);
            if (k - 1 >= 1) notch[k - 1] = std::min(notch[k - 1], 1.0 - depth * 0.6);
            if (k + 1 < bins) notch[k + 1] = std::min(notch[k + 1], 1.0 - depth * 0.6);
        }
    }

    // 高频段（2kHz 以上）的周期性窄带峰值 / 啸叫，独立陷波，避免能量低被基频筛选漏掉
    const int highStart = std::min(bins - 2,
            std::max(1, static_cast<int>(2000.0 * FFT_SIZE / sampleRate)));
    for (int k = highStart; k < bins - 1; k++) {
        double avg = magSum[k] / samples;
        double ratio = static_cast<double>(peakFrames[k]) / samples;
        if (avg <= 2.0 || ratio <= 0.25) continue;
        double depth = strength * std::min(1.0, ratio * 2.0);
        double gain = std::max(0.05, 1.0 - depth);
        notch[k] = std::min(notch[k], gain);
        notch[k - 1] = std::min(notch[k - 1], 1.0 - depth * 0.6);
        notch[k + 1] = std::min(notch[k + 1], 1.0 - depth * 0.6);
    }

    for (int c = 0; c < channels; c++) {
        std::vector<double> overlap(FFT_SIZE, 0.0), norm(FFT_SIZE, 0.0);
        int frame = 0;
        for (int pos = 0; pos < perChannel; pos += HOP_SIZE, frame++) {
            gatherFrame(pcm, c, channels, perChannel, pos, window, re, im);
            fft.transform(re, im, false);
            for (int k = 0; k < bins; k++) {
                re[k] *= notch[k];
                im[k] *= notch[k];
            }
            for (int k = 1; k < FFT_SIZE / 2; k++) {
                re[FFT_SIZE - k] = re[k];
                im[FFT_SIZE - k] = -im[k];
            }
            fft.transform(re, im, true);
            for (int i = 0; i < FFT_SIZE; i++) {
                overlap[i] += re[i] * window[i];
                norm[i] += window[i] * window[i];
            }
            for (int i = 0; i < HOP_SIZE; i++) {
                int index = pos + i;
                if (index >= perChannel) break;
                double value = norm[i] > 1e-6 ? overlap[i] / norm[i] : overlap[i];
                pcm[index * channels + c] = clampShort(value);
            }
            std::copy(overlap.begin() + HOP_SIZE, overlap.end(), overlap.begin());
            std::fill(overlap.begin() + HOP_SIZE, overlap.end(), 0.0);
            std::copy(norm.begin() + HOP_SIZE, norm.end(), norm.begin());
            std::fill(norm.begin() + HOP_SIZE, norm.end(), 0.0);

            if (progress && (frame % reportEvery == 0 || pos + HOP_SIZE >= perChannel)) {
                double fraction = 0.4 + 0.6 * (c + static_cast<double>(pos + HOP_SIZE)
                        / perChannel) / channels;
                if (!progress(std::min(1.0, fraction))) return false;
            }
        }
    }
    return true;
}

static bool suppressRepeats(int16_t* pcm, int totalShorts, int channels, int sampleRate,
                            float strength, const ProgressCallback& progress) {
    if (strength <= 0.0f || channels <= 0 || sampleRate <= 0) return true;
    strength = std::min(1.0f, std::max(0.0f, strength));

    const int frameSize = std::max(64, sampleRate / 100);  // 10ms
    const int totalFrames = totalShorts / (channels * frameSize);
    if (totalFrames < 32) return true;

    const int pattern = 12;  // 120ms 的特征窗口
    const int minLag = 8;    // 80ms 以上才算重复，避开基音周期
    const int maxLag = std::min(100, std::max(minLag + 1, totalFrames / 2));

    std::vector<float> env(totalFrames, 0.f);
    for (int f = 0; f < totalFrames; ++f) {
        double sum = 0.0;
        int base = f * frameSize * channels;
        for (int i = 0; i < frameSize; ++i) {
            int value = pcm[base + i * channels];
            sum += std::fabs(static_cast<double>(value));
        }
        env[f] = static_cast<float>(sum / frameSize);
    }

    std::vector<float> gains(totalFrames, 1.f);
    float prev = 1.f;
    for (int f = 0; f < totalFrames; ++f) {
        if (progress && !progress(0.0)) return false;
        float target = 1.f;
        double best = -2.0;
        for (int lag = minLag; lag <= maxLag && f - lag >= pattern; ++lag) {
            double sa = 0.0, sb = 0.0;
            for (int i = 0; i < pattern; ++i) {
                sa += env[f + i];
                sb += env[f - lag + i];
            }
            const double ma = sa / pattern;
            const double mb = sb / pattern;
            double dot = 0.0, na = 0.0, nb = 0.0;
            for (int i = 0; i < pattern; ++i) {
                const double x = env[f + i] - ma;
                const double y = env[f - lag + i] - mb;
                dot += x * y;
                na += x * x;
                nb += y * y;
            }
            if (na < 1e-6 || nb < 1e-6) continue;
            const double sim = dot / std::sqrt(na * nb);
            if (sim > best) best = sim;
        }
        if (best > 0.86) {
            const float x = static_cast<float>((best - 0.86) / 0.14);
            target = 1.f - strength * std::min(1.f, x);
            target = std::max(0.f, target);
        }
        if (target < prev) prev = target;
        else prev += (target - prev) * 0.15f;
        gains[f] = prev;
    }

    for (int f = 0; f < totalFrames; ++f) {
        int base = f * frameSize * channels;
        int count = std::min(frameSize * channels, totalShorts - base);
        const float gain = gains[f];
        for (int i = 0; i < count; ++i) {
            pcm[base + i] = static_cast<int16_t>(
                    std::max(-32768.0,
                             std::min(32767.0, static_cast<double>(pcm[base + i]) * gain)));
        }
    }
    return true;
}

/** 对所有采样应用线性增益，0.1~3.0，写入时做 int16 饱和裁剪 */
static void applyPcmGain(int16_t *pcm, int totalShorts, float gain) {
    if (std::fabs(gain - 1.0f) < 1e-6f) return;
    for (int i = 0; i < totalShorts; i++) {
        pcm[i] = static_cast<int16_t>(
                std::max(-32768.0,
                         std::min(32767.0, static_cast<double>(pcm[i]) * gain)));
    }
}

bool processPcm(const std::string &path, int sampleRate, int channels,
                bool denoise, float strength, bool removeRepeat, float repeatStrength,
                int filterType, int cutoffHz,
                bool enhanceVoice, float voiceStrength,
                bool removeHighFreqRepeat, float highFreqRepeatStrength,
                bool adjustGain, float gainFactor,
                const ProgressCallback &progress) {
    if (path.empty() || sampleRate < 1000 || sampleRate > 384000 ||
        channels <= 0 || channels > 32) return false;
    if (!std::isfinite(strength)) strength = 0.0f;
    if (!std::isfinite(repeatStrength)) repeatStrength = 0.0f;
    if (!std::isfinite(voiceStrength)) voiceStrength = 0.0f;
    if (!std::isfinite(highFreqRepeatStrength)) highFreqRepeatStrength = 0.0f;
    if (!std::isfinite(gainFactor) || gainFactor < 0.0f || gainFactor > 10.0f) {
        gainFactor = 1.0f;
    }

    MappedPcm mapped;
    mapped.fd = open(path.c_str(), O_RDWR);
    if (mapped.fd < 0) return false;

    struct stat st;
    if (fstat(mapped.fd, &st) != 0 || st.st_size < 4 || (st.st_size & 1) != 0 ||
        st.st_size > (static_cast<off_t>(1) << 31)) {
        return false;
    }

    mapped.bytes = static_cast<size_t>(st.st_size);
    mapped.data = static_cast<int16_t *>(
            mmap(nullptr, mapped.bytes, PROT_READ | PROT_WRITE, MAP_SHARED, mapped.fd, 0));
    if (mapped.data == MAP_FAILED) {
        mapped.data = nullptr;
        return false;
    }

    int16_t *pcm = mapped.data;
    int totalShorts = static_cast<int>(mapped.bytes / sizeof(int16_t));
    int perChannel = totalShorts / channels;
    bool cancelled = false;
    bool didDenoise = false;

    if (denoise && strength > 0.0f && perChannel >= FFT_SIZE) {
        FFT fft(FFT_SIZE);
        std::vector<double> window = hannWindow();
        std::vector<double> noise = estimateNoise(pcm, channels, perChannel, window, fft);
        if (!noise.empty()) {
            didDenoise = true;
            double alpha = 1.0 + 3.0 * strength;
            double beta = 0.02 + 0.03 * strength;
            int bins = FFT_SIZE / 2 + 1;
            int totalFrames = (perChannel + HOP_SIZE - 1) / HOP_SIZE;
            int reportEvery = std::max(1, totalFrames / 100);

            for (int c = 0; c < channels && !cancelled; c++) {
                std::vector<double> re(FFT_SIZE), im(FFT_SIZE);
                std::vector<double> overlap(FFT_SIZE, 0.0), norm(FFT_SIZE, 0.0);

                int frame = 0;
                for (int pos = 0; pos < perChannel; pos += HOP_SIZE, frame++) {
                    gatherFrame(pcm, c, channels, perChannel, pos, window, re, im);
                    fft.transform(re, im, false);

                    for (int k = 0; k < bins; k++) {
                        double mag = std::sqrt(re[k] * re[k] + im[k] * im[k]);
                        double floor = beta * noise[k];
                        double target = std::sqrt(std::max(floor * floor,
                                mag * mag - alpha * alpha * noise[k] * noise[k]));
                        double scale = mag > 1e-9 ? target / mag : 0.0;
                        re[k] *= scale;
                        im[k] *= scale;
                    }
                    for (int k = 1; k < FFT_SIZE / 2; k++) {
                        re[FFT_SIZE - k] = re[k];
                        im[FFT_SIZE - k] = -im[k];
                    }
                    fft.transform(re, im, true);

                    for (int i = 0; i < FFT_SIZE; i++) {
                        overlap[i] += re[i] * window[i];
                        norm[i] += window[i] * window[i];
                    }
                    for (int i = 0; i < HOP_SIZE; i++) {
                        int index = pos + i;
                        if (index >= perChannel) break;
                        double value = norm[i] > 1e-6 ? overlap[i] / norm[i] : overlap[i];
                        pcm[index * channels + c] = clampShort(value);
                    }
                    std::copy(overlap.begin() + HOP_SIZE, overlap.end(), overlap.begin());
                    std::fill(overlap.begin() + HOP_SIZE, overlap.end(), 0.0);
                    std::copy(norm.begin() + HOP_SIZE, norm.end(), norm.begin());
                    std::fill(norm.begin() + HOP_SIZE, norm.end(), 0.0);

                    if (progress && (frame % reportEvery == 0 || pos + HOP_SIZE >= perChannel)) {
                        double fraction = (c + static_cast<double>(pos + HOP_SIZE) / perChannel)
                                / channels;
                        if (!progress(std::min(1.0, fraction))) {
                            cancelled = true;
                            break;
                        }
                    }
                }
            }
        }
    }

    if (!cancelled && enhanceVoice && voiceStrength > 0.0f) {
        if (!enhanceVoiceDsp(pcm, perChannel, channels, sampleRate, voiceStrength,
                             didDenoise ? nullptr : progress)) {
            cancelled = true;
        }
    }

    if (!cancelled && removeRepeat) {
        if (!suppressRepeats(pcm, totalShorts, channels, sampleRate, repeatStrength, nullptr)) {
            cancelled = true;
        }
    }

    if (!cancelled && removeHighFreqRepeat && highFreqRepeatStrength > 0.0f) {
        if (!removeHighFreqRepeats(pcm, perChannel, channels, sampleRate,
                                   highFreqRepeatStrength, nullptr)) {
            cancelled = true;
        }
    }

    std::vector<Biquad> filters = createFilters(filterType, sampleRate, channels, cutoffHz);
    if (!cancelled && !filters.empty()) {
        double base = didDenoise ? 0.85 : 0.0;
        double span = didDenoise ? 0.15 : 1.0;
        int reportEvery = std::max(1, totalShorts / 100);
        for (int i = 0; i < totalShorts; i++) {
            pcm[i] = filters[i % channels].process(pcm[i]);
            if (progress && (i % reportEvery == 0 || i == totalShorts - 1)) {
                if (!progress(base + span * (static_cast<double>(i + 1) / totalShorts))) {
                    cancelled = true;
                    break;
                }
            }
        }
    }

    if (!cancelled && adjustGain) {
        applyPcmGain(pcm, totalShorts, gainFactor);
    }

    return !cancelled;
}

}  // namespace AudioDsp
