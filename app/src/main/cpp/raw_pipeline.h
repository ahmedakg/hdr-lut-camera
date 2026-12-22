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

// Everything the linear pipeline needs for one RAW frame.
struct RawParams {
    int width = 0;
    int height = 0;
    // 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR (CameraCharacteristics values).
    int arrangement = 0;
    // Black level per colour, in R, Gr, Gb, B order.
    float black[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    float whiteLevel = 1023.0f;
    // White balance gains in R, Gr, Gb, B order (CaptureResult.COLOR_CORRECTION_GAINS).
    float gain[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    // Row-major 3x3 matrix: linear sensor RGB -> linear sRGB
    // (CaptureResult.COLOR_CORRECTION_TRANSFORM).
    float ccm[9] = {1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f};
    // Clockwise rotation to make the frame upright: 0, 90, 180 or 270.
    int rotationDegrees = 0;
};

// Single-frame RAW processor. Not thread safe; the Kotlin side guards one instance.
class RawPipeline {
public:
    RawPipeline() = default;

    // Loads the 33x33x33 LUT values in .cube order (red fastest), 3 floats per entry.
    bool setLut(const float* data, int size);

    // Copies one RAW_SENSOR plane (16-bit samples) into the internal tightly packed
    // buffer. sourceSize is the usable byte count at source. The caller passes the
    // stride values from Image.Plane, so row padding and pixel stride are respected.
    bool copyRaw(const uint8_t* source, size_t sourceSize, int width, int height,
                 int rowStride, int pixelStride);

    // Runs: black level -> white level -> white balance -> all-arrangement bilinear
    // demosaic -> CCM to linear sRGB -> sRGB encoding -> filmic roll-off -> 3D LUT,
    // then writes upright RGBA_8888 pixels (R, G, B, 255) into outRgba.
    // outWidth / outHeight must match rotationDegrees.
    bool process(const RawParams& params, int outWidth, int outHeight, uint8_t* outRgba) const;

private:
    bool lutLoaded_ = false;
    std::vector<float> lut_;
    int rawWidth_ = 0;
    int rawHeight_ = 0;
    std::vector<uint16_t> raw_;
};

}  // namespace hdr

#endif  // HDR_LUT_CAMERA_RAW_PIPELINE_H
