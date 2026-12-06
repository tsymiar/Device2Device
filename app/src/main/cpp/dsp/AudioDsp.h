#ifndef DEVICE2DEVICE_AUDIODSP_H
#define DEVICE2DEVICE_AUDIODSP_H

#include <functional>
#include <string>

namespace AudioDsp {

using ProgressCallback = std::function<bool(double)>;

bool processPcm(const std::string &path, int sampleRate, int channels,
                bool denoise, float strength, bool removeRepeat, float repeatStrength,
                int filterType, int cutoffHz,
                bool enhanceVoice, float voiceStrength,
                bool removeHighFreqRepeat, float highFreqRepeatStrength,
                bool adjustGain, float gainFactor,
                const ProgressCallback &progress);

}  // namespace AudioDsp

#endif  // DEVICE2DEVICE_AUDIODSP_H
