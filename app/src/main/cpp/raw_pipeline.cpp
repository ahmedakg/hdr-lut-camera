#include "raw_pipeline.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace hdr {
namespace {

constexpr float kSrgbLinearCut = 0.0031308f;

// Channel roles stored in the metadata arrays: R, Gr, Gb, B.
constexpr int kRoleR = 0;
constexpr int kRoleGr = 1;
constexpr int kRoleGb = 2;
constexpr int kRoleB = 3;

// Role at (row & 1, col & 1) = (0,0), (0,1), (1,0), (1,1) for each arrangement.
// RGGB: R Gr / Gb B, GRBG: Gr R / B Gb, GBRG: Gb B / R Gr, BGGR: B Gb / Gr R.
constexpr int kPatterns[4][4] = {
    {kRoleR, kRoleGr, kRoleGb, kRoleB},   // RGGB
    {kRoleGr, kRoleR, kRoleB, kRoleGb},   // GRBG
    {kRoleGb, kRoleB, kRoleR, kRoleGr},   // GBRG
    {kRoleB, kRoleGb, kRoleGr, kRoleR},   // BGGR
};

inline float clamp01(float value) {
    if (value < 0.0f) return 0.0f;
    if (value > 1.0f) return 1.0f;
    return value;
}

inline uint8_t toByte(float value) {
    return static_cast<uint8_t>(clamp01(value) * 255.0f + 0.5f);
}

// sRGB transfer function, valid for linear values above 1.0 too, so highlights
// reach the roll-off curve instead of clipping early.
inline float encodeSrgb(float linear) {
    if (linear <= 0.0f) return 0.0f;
    if (linear <= kSrgbLinearCut) return 12.92f * linear;
    return 1.055f * std::pow(linear, 1.0f / 2.4f) - 0.055f;
}

// Same curve as the viewfinder shader: identity up to the knee, smooth
// exponential shoulder above it.
inline float filmicRollOff(float value) {
    if (value <= kRolloffKnee) return value;
    constexpr float kRange = 1.0f - kRolloffKnee;
    return kRolloffKnee + kRange * (1.0f - std::exp(-(value - kRolloffKnee) / kRange));
}

}  // namespace

bool RawPipeline::setLut(const float* data, int size) {
    if (data == nullptr || size != kLutSize) return false;
    for (int i = 0; i < kLutValues; ++i) {
        if (!std::isfinite(data[i])) return false;
    }
    lut_.assign(data, data + kLutValues);
    lutLoaded_ = true;
    return true;
}

bool RawPipeline::copyRaw(const uint8_t* source, size_t sourceSize, int width, int height,
                          int rowStride, int pixelStride) {
    if (source == nullptr || width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) {
        return false;
    }
    const size_t required = static_cast<size_t>(height - 1) * static_cast<size_t>(rowStride) +
                            static_cast<size_t>(width - 1) * static_cast<size_t>(pixelStride) + 2;
    if (required > sourceSize) return false;
    if (width > 65535 || height > 65535) return false;

    raw_.resize(static_cast<size_t>(width) * static_cast<size_t>(height));
    rawWidth_ = width;
    rawHeight_ = height;

    for (int y = 0; y < height; ++y) {
        const uint8_t* row = source + static_cast<size_t>(y) * static_cast<size_t>(rowStride);
        uint16_t* dst = raw_.data() + static_cast<size_t>(y) * static_cast<size_t>(width);
        for (int x = 0; x < width; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * static_cast<size_t>(pixelStride);
            // RAW_SENSOR samples are little-endian 16-bit values.
            dst[x] = static_cast<uint16_t>(p[0]) | static_cast<uint16_t>(static_cast<uint16_t>(p[1]) << 8);
        }
    }
    return true;
}

bool RawPipeline::process(const RawParams& params, int outWidth, int outHeight,
                          uint8_t* outRgba) const {
    if (!lutLoaded_ || outRgba == nullptr) return false;
    if (rawWidth_ <= 0 || rawHeight_ <= 0) return false;
    if (params.width != rawWidth_ || params.height != rawHeight_) return false;
    if (raw_.size() != static_cast<size_t>(params.width) * static_cast<size_t>(params.height)) {
        return false;
    }
    if (params.arrangement < 0 || params.arrangement > 3) return false;
    if (!std::isfinite(params.whiteLevel) || params.whiteLevel <= 0.0f) return false;

    const int rotation = params.rotationDegrees;
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) return false;
    const bool rotated = (rotation == 90 || rotation == 270);
    const int expectedWidth = rotated ? params.height : params.width;
    const int expectedHeight = rotated ? params.width : params.height;
    if (outWidth != expectedWidth || outHeight != expectedHeight) return false;

    float black[4];
    float normGain[4];
    for (int role = 0; role < 4; ++role) {
        black[role] = params.black[role];
        if (!std::isfinite(black[role]) || !std::isfinite(params.gain[role])) return false;
        const float range = params.whiteLevel - black[role];
        if (range <= 0.0f) return false;
        normGain[role] = params.gain[role] / range;
    }
    for (int i = 0; i < 9; ++i) {
        if (!std::isfinite(params.ccm[i])) return false;
    }

    const int width = params.width;
    const int height = params.height;
    const int* pattern = kPatterns[params.arrangement];
    const uint16_t* raw = raw_.data();

    // Reads one Bayer sample, applies its black level and white balance gain, and
    // clamps negative noise to zero. Coordinates clamp at the frame edges.
    const auto sample = [&](int x, int y) -> float {
        if (x < 0) x = 0;
        if (x >= width) x = width - 1;
        if (y < 0) y = 0;
        if (y >= height) y = height - 1;
        const int role = pattern[((y & 1) << 1) | (x & 1)];
        const float value =
            (static_cast<float>(raw[static_cast<size_t>(y) * static_cast<size_t>(width) +
                                   static_cast<size_t>(x)]) -
             black[role]) *
            normGain[role];
        return value > 0.0f ? value : 0.0f;
    };

    // Trilinear 3D LUT lookup. The LUT is stored red fastest, the same layout as the
    // .cube file and the OpenGL 3D texture. With texture coordinates
    // (c * (N - 1) + 0.5) / N sampled at texel centres, the result equals linear
    // interpolation at index c * (N - 1). Keeping the same formula keeps the still
    // pipeline identical to the viewfinder shader.
    const float* lut = lut_.data();
    const auto lutLookup = [&](float r, float g, float b, float& outR, float& outG,
                               float& outB) {
        const float pr = clamp01(r) * static_cast<float>(kLutSize - 1);
        const float pg = clamp01(g) * static_cast<float>(kLutSize - 1);
        const float pb = clamp01(b) * static_cast<float>(kLutSize - 1);
        const int r0 = static_cast<int>(pr);
        const int g0 = static_cast<int>(pg);
        const int b0 = static_cast<int>(pb);
        const int r1 = std::min(r0 + 1, kLutSize - 1);
        const int g1 = std::min(g0 + 1, kLutSize - 1);
        const int b1 = std::min(b0 + 1, kLutSize - 1);
        const float fr = pr - static_cast<float>(r0);
        const float fg = pg - static_cast<float>(g0);
        const float fb = pb - static_cast<float>(b0);

        const auto index = [](int ir, int ig, int ib) -> size_t {
            return (static_cast<size_t>(ib) * kLutSize * kLutSize +
                    static_cast<size_t>(ig) * kLutSize + static_cast<size_t>(ir)) *
                   3;
        };
        const size_t i000 = index(r0, g0, b0);
        const size_t i100 = index(r1, g0, b0);
        const size_t i010 = index(r0, g1, b0);
        const size_t i110 = index(r1, g1, b0);
        const size_t i001 = index(r0, g0, b1);
        const size_t i101 = index(r1, g0, b1);
        const size_t i011 = index(r0, g1, b1);
        const size_t i111 = index(r1, g1, b1);

        const float w000 = (1.0f - fr) * (1.0f - fg) * (1.0f - fb);
        const float w100 = fr * (1.0f - fg) * (1.0f - fb);
        const float w010 = (1.0f - fr) * fg * (1.0f - fb);
        const float w110 = fr * fg * (1.0f - fb);
        const float w001 = (1.0f - fr) * (1.0f - fg) * fb;
        const float w101 = fr * (1.0f - fg) * fb;
        const float w011 = (1.0f - fr) * fg * fb;
        const float w111 = fr * fg * fb;

        outR = lut[i000] * w000 + lut[i100] * w100 + lut[i010] * w010 + lut[i110] * w110 +
               lut[i001] * w001 + lut[i101] * w101 + lut[i011] * w011 + lut[i111] * w111;
        outG = lut[i000 + 1] * w000 + lut[i100 + 1] * w100 + lut[i010 + 1] * w010 +
               lut[i110 + 1] * w110 + lut[i001 + 1] * w001 + lut[i101 + 1] * w101 +
               lut[i011 + 1] * w011 + lut[i111 + 1] * w111;
        outB = lut[i000 + 2] * w000 + lut[i100 + 2] * w100 + lut[i010 + 2] * w010 +
               lut[i110 + 2] * w110 + lut[i001 + 2] * w001 + lut[i101 + 2] * w101 +
               lut[i011 + 2] * w011 + lut[i111 + 2] * w111;
    };

    for (int oy = 0; oy < outHeight; ++oy) {
        uint8_t* dstRow = outRgba + static_cast<size_t>(oy) * static_cast<size_t>(outWidth) * 4;
        for (int ox = 0; ox < outWidth; ++ox) {
            // Map the upright output pixel back to the sensor grid.
            int sx;
            int sy;
            switch (rotation) {
                case 90:
                    sx = oy;
                    sy = height - 1 - ox;
                    break;
                case 180:
                    sx = width - 1 - ox;
                    sy = height - 1 - oy;
                    break;
                case 270:
                    sx = width - 1 - oy;
                    sy = ox;
                    break;
                default:
                    sx = ox;
                    sy = oy;
                    break;
            }

            // Bilinear demosaic for the pixel's own Bayer site, using the pattern
            // table so all four arrangements work without assuming RGGB.
            const int role = pattern[((sy & 1) << 1) | (sx & 1)];
            float r;
            float g;
            float b;
            switch (role) {
                case kRoleR:
                    r = sample(sx, sy);
                    g = 0.25f * (sample(sx - 1, sy) + sample(sx + 1, sy) +
                                 sample(sx, sy - 1) + sample(sx, sy + 1));
                    b = 0.25f * (sample(sx - 1, sy - 1) + sample(sx + 1, sy - 1) +
                                 sample(sx - 1, sy + 1) + sample(sx + 1, sy + 1));
                    break;
                case kRoleB:
                    b = sample(sx, sy);
                    g = 0.25f * (sample(sx - 1, sy) + sample(sx + 1, sy) +
                                 sample(sx, sy - 1) + sample(sx, sy + 1));
                    r = 0.25f * (sample(sx - 1, sy - 1) + sample(sx + 1, sy - 1) +
                                 sample(sx - 1, sy + 1) + sample(sx + 1, sy + 1));
                    break;
                case kRoleGr:
                    // Green in a red row: red is left/right, blue is up/down.
                    g = sample(sx, sy);
                    r = 0.5f * (sample(sx - 1, sy) + sample(sx + 1, sy));
                    b = 0.5f * (sample(sx, sy - 1) + sample(sx, sy + 1));
                    break;
                default:  // kRoleGb: green in a blue row.
                    g = sample(sx, sy);
                    b = 0.5f * (sample(sx - 1, sy) + sample(sx + 1, sy));
                    r = 0.5f * (sample(sx, sy - 1) + sample(sx, sy + 1));
                    break;
            }

            // CCM: linear sensor RGB -> linear sRGB.
            const float lr = params.ccm[0] * r + params.ccm[1] * g + params.ccm[2] * b;
            const float lg = params.ccm[3] * r + params.ccm[4] * g + params.ccm[5] * b;
            const float lb = params.ccm[6] * r + params.ccm[7] * g + params.ccm[8] * b;

            // Display encoding, then the same roll-off and 3D LUT as the viewfinder.
            const float tr = clamp01(filmicRollOff(encodeSrgb(lr)));
            const float tg = clamp01(filmicRollOff(encodeSrgb(lg)));
            const float tb = clamp01(filmicRollOff(encodeSrgb(lb)));

            float outR;
            float outG;
            float outB;
            lutLookup(tr, tg, tb, outR, outG, outB);

            uint8_t* dst = dstRow + static_cast<size_t>(ox) * 4;
            dst[0] = toByte(outR);
            dst[1] = toByte(outG);
            dst[2] = toByte(outB);
            dst[3] = 255;
        }
    }
    return true;
}

}  // namespace hdr
