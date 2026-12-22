#ifndef HDR_LUT_CAMERA_RAW_PIPELINE_H
#define HDR_LUT_CAMERA_RAW_PIPELINE_H

#include <cstddef>
#include <cstdint>
#include <vector>

namespace hdr {

constexpr int kLutSize = 33;
constexpr int kLutValues = kLutSize * kLutSize * kLutSize * 3;

// Same roll-off knee as the viewfinder shader (PreviewRenderer.ROLLOFF_KNEE).
constexpr float kRolloffKnee = 0.85f;

// Phase 3 burst in capture order: EV -2.0, -1.0, 0.0, 0.0, -1.0.
// The first 0.0 EV frame (index 2) is the alignment and colour reference.
constexpr int kBurstFrames = 5;
constexpr int kReferenceIndex = 2;

// Everything the linear pipeline needs for one RAW frame of the burst.
struct BurstFrame {
    int slot = 0;                // native raw buffer slot, 0..kBurstFrames-1
    float black[4] = {0.0f, 0.0f, 0.0f, 0.0f};  // R, Gr, Gb, B
    float whiteLevel = 1023.0f;
    int64_t exposureTimeNs = 0;  // SENSOR_EXPOSURE_TIME of this frame
};

struct BurstParams {
    int width = 0;
    int height = 0;
    // 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR (CameraCharacteristics values).
    int arrangement = 0;
    BurstFrame frames[kBurstFrames];
    // White balance gains in R, Gr, Gb, B order from the 0.0 EV reference frame.
    float gain[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    // Row-major 3x3 matrix from the 0.0 EV reference frame:
    // linear sensor RGB -> linear sRGB.
    float ccm[9] = {1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f};
    // Clockwise rotation to make the frame upright: 0, 90, 180 or 270.
    int rotationDegrees = 0;
};

// Burst RAW processor. Not thread safe; the Kotlin side guards one instance.
class RawPipeline {
public:
    struct RawSlot {
        int width = 0;
        int height = 0;
        std::vector<uint16_t> data;
    };

    RawPipeline() = default;

    // Loads the 33x33x33 LUT values in .cube order (red fastest), 3 floats per entry.
    bool setLut(const float* data, int size);

    // Copies one RAW_SENSOR plane (16-bit samples) into a native slot. The caller
    // passes Image.Plane's rowStride and pixelStride, so padding is respected.
    bool copyRaw(int slot, const uint8_t* source, size_t sourceSize, int width, int height,
                 int rowStride, int pixelStride);

    // Frees all native RAW frame buffers (called after a burst is processed).
    void clearRaw();

    // Aligns all frames to the 0.0 EV reference with 2x2 Bayer tile block matching,
    // merges them in exposure-normalised Bayer space (down-weighting pixels near
    // saturation and pixels with high error against the reference), then runs:
    // bilinear demosaic (all four arrangements) -> WB gains -> CCM to linear sRGB ->
    // sRGB encoding -> filmic roll-off -> 3D LUT, and writes upright RGBA_8888 pixels
    // (R, G, B, 255) into outRgba. outWidth / outHeight must match rotationDegrees.
    bool processBurst(const BurstParams& params, int outWidth, int outHeight,
                      uint8_t* outRgba) const;

private:
    bool lutLoaded_ = false;
    std::vector<float> lut_;
    RawSlot slots_[kBurstFrames];
};

}  // namespace hdr

#endif  // HDR_LUT_CAMERA_RAW_PIPELINE_H
