#include "raw_pipeline.h"

#include <algorithm>
#include <cmath>
#include <limits>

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

// Merge: pixels above this level in their own frame are down-weighted; weight reaches
// zero at full scale. High-error pixels lose weight against the reference.
constexpr float kHighlightLimit = 0.95f;
constexpr float kErrorSigma = 0.05f;

// Alignment: 2x2 Bayer tile block matching around the reference frame.
constexpr int kAlignMaxShiftTiles = 16;   // +/- 32 pixels, always an even pixel shift
constexpr int kAlignBlockTiles = 24;
constexpr int kAlignGridX = 9;
constexpr int kAlignGridY = 7;
constexpr float kAlignClipLimit = 0.96f;  // own-scale clipping limit
constexpr float kAlignMinMean = 0.01f;
constexpr float kAlignMinStdDev = 0.005f;
constexpr double kAlignMaxRefClipFraction = 0.2;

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

struct Shift {
    int tileX = 0;
    int tileY = 0;
};

// Builds a tile map at half resolution: each 2x2 Bayer tile is the average of its four
// black-subtracted, white-normalised samples, scaled to the reference exposure.
std::vector<float> buildTileMap(const RawPipeline::RawSlot& slot, const float black[4],
                                float whiteLevel, const int* pattern, float exposureScale) {
    const int width = slot.width;
    const int tilesW = width / 2;
    const int tilesH = slot.height / 2;
    std::vector<float> tiles(static_cast<size_t>(tilesW) * static_cast<size_t>(tilesH), 0.0f);
    float invRange[4];
    for (int role = 0; role < 4; ++role) {
        const float range = whiteLevel - black[role];
        invRange[role] = range > 0.0f ? 1.0f / range : 0.0f;
    }
    for (int ty = 0; ty < tilesH; ++ty) {
        for (int tx = 0; tx < tilesW; ++tx) {
            const int x0 = tx * 2;
            const int y0 = ty * 2;
            float sum = 0.0f;
            for (int dy = 0; dy < 2; ++dy) {
                const uint16_t* row =
                    slot.data.data() + static_cast<size_t>(y0 + dy) * static_cast<size_t>(width) + x0;
                for (int dx = 0; dx < 2; ++dx) {
                    const int role = pattern[((dy & 1) << 1) | (dx & 1)];
                    float value = (static_cast<float>(row[dx]) - black[role]) * invRange[role];
                    if (value < 0.0f) value = 0.0f;
                    sum += value;
                }
            }
            tiles[static_cast<size_t>(ty) * static_cast<size_t>(tilesW) + tx] =
                0.25f * sum * exposureScale;
        }
    }
    return tiles;
}

// Global translation of one frame relative to the reference, estimated with block
// matching on 2x2 Bayer tiles. A tile shift of (dx, dy) means frame tile (x + dx,
// y + dy) matches reference tile (x, y); pixel shifts are even, so the Bayer phase
// of every matched sample stays the same.
Shift estimateShift(const std::vector<float>& refTiles, const std::vector<float>& frameTiles,
                    int tilesW, int tilesH, float frameClipLimit) {
    Shift zero;
    const int minDim = std::min(tilesW, tilesH);
    if (minDim < 64) return zero;
    const int maxShift = std::min(kAlignMaxShiftTiles, minDim / 4);
    const int availW = tilesW - 2 * maxShift;
    const int availH = tilesH - 2 * maxShift;
    const int blockW = std::min(kAlignBlockTiles, availW);
    const int blockH = std::min(kAlignBlockTiles, availH);
    if (blockW < 4 || blockH < 4) return zero;

    const int regionW = availW - blockW;
    const int regionH = availH - blockH;
    const int gridX = std::max(1, std::min(kAlignGridX, regionW + 1));
    const int gridY = std::max(1, std::min(kAlignGridY, regionH + 1));

    struct Block {
        int x;
        int y;
    };
    std::vector<Block> blocks;
    blocks.reserve(static_cast<size_t>(gridX) * static_cast<size_t>(gridY));
    const int blockPixels = blockW * blockH;
    for (int gy = 0; gy < gridY; ++gy) {
        const int by = maxShift + (gridY == 1 ? regionH / 2 : (gy * regionH) / (gridY - 1));
        for (int gx = 0; gx < gridX; ++gx) {
            const int bx = maxShift + (gridX == 1 ? regionW / 2 : (gx * regionW) / (gridX - 1));
            double sum = 0.0;
            double sumSq = 0.0;
            int clipped = 0;
            for (int y = 0; y < blockH; ++y) {
                const float* row =
                    refTiles.data() + static_cast<size_t>(by + y) * static_cast<size_t>(tilesW) + bx;
                for (int x = 0; x < blockW; ++x) {
                    const float value = row[x];
                    sum += value;
                    sumSq += static_cast<double>(value) * value;
                    if (value >= kAlignClipLimit) clipped++;
                }
            }
            const double mean = sum / blockPixels;
            const double variance = sumSq / blockPixels - mean * mean;
            if (mean < kAlignMinMean) continue;
            if (variance <= static_cast<double>(kAlignMinStdDev) * kAlignMinStdDev) continue;
            if (static_cast<double>(clipped) / blockPixels > kAlignMaxRefClipFraction) continue;
            blocks.push_back({bx, by});
        }
    }
    if (blocks.empty()) return zero;

    const int minUsed = std::max(1, static_cast<int>(blocks.size()) / 4);
    const int maxFrameClipped = blockPixels / 20;
    const float infinity = std::numeric_limits<float>::infinity();
    float bestScore = infinity;
    Shift best = zero;

    for (int dy = -maxShift; dy <= maxShift; ++dy) {
        for (int dx = -maxShift; dx <= maxShift; ++dx) {
            double totalSad = 0.0;
            int used = 0;
            for (const Block& block : blocks) {
                const float* refRow =
                    refTiles.data() + static_cast<size_t>(block.y) * static_cast<size_t>(tilesW) + block.x;
                bool bad = false;
                int clipped = 0;
                double sad = 0.0;
                for (int y = 0; y < blockH && !bad; ++y) {
                    const float* frameRow =
                        frameTiles.data() +
                        static_cast<size_t>(block.y + dy + y) * static_cast<size_t>(tilesW) +
                        static_cast<size_t>(block.x + dx);
                    const float* refLine = refRow + static_cast<size_t>(y) * static_cast<size_t>(tilesW);
                    for (int x = 0; x < blockW; ++x) {
                        const float frameValue = frameRow[x];
                        if (frameValue >= frameClipLimit) {
                            if (++clipped > maxFrameClipped) {
                                bad = true;
                                break;
                            }
                            continue;
                        }
                        sad += std::fabs(static_cast<double>(refLine[x]) - frameValue);
                    }
                }
                if (bad) continue;
                totalSad += sad;
                used++;
            }
            if (used < minUsed) continue;
            const float score = static_cast<float>(totalSad / used);
            if (score < bestScore) {
                bestScore = score;
                best = {dx, dy};
            }
        }
    }
    return best;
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

bool RawPipeline::copyRaw(int slot, const uint8_t* source, size_t sourceSize, int width, int height,
                          int rowStride, int pixelStride) {
    if (slot < 0 || slot >= kBurstFrames) return false;
    if (source == nullptr || width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) {
        return false;
    }
    if (width > 65535 || height > 65535) return false;
    const size_t required = static_cast<size_t>(height - 1) * static_cast<size_t>(rowStride) +
                            static_cast<size_t>(width - 1) * static_cast<size_t>(pixelStride) + 2;
    if (required > sourceSize) return false;

    RawSlot& target = slots_[slot];
    target.data.resize(static_cast<size_t>(width) * static_cast<size_t>(height));
    target.width = width;
    target.height = height;
    for (int y = 0; y < height; ++y) {
        const uint8_t* row = source + static_cast<size_t>(y) * static_cast<size_t>(rowStride);
        uint16_t* dst = target.data.data() + static_cast<size_t>(y) * static_cast<size_t>(width);
        for (int x = 0; x < width; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * static_cast<size_t>(pixelStride);
            // RAW_SENSOR samples are little-endian 16-bit values.
            dst[x] = static_cast<uint16_t>(p[0]) | static_cast<uint16_t>(static_cast<uint16_t>(p[1]) << 8);
        }
    }
    return true;
}

void RawPipeline::clearRaw() {
    for (int slot = 0; slot < kBurstFrames; ++slot) {
        slots_[slot].data.clear();
        slots_[slot].data.shrink_to_fit();
        slots_[slot].width = 0;
        slots_[slot].height = 0;
    }
}

bool RawPipeline::processBurst(const BurstParams& params, int outWidth, int outHeight,
                               uint8_t* outRgba) const {
    if (!lutLoaded_ || outRgba == nullptr) return false;
    if (params.width <= 0 || params.height <= 0) return false;
    if (params.arrangement < 0 || params.arrangement > 3) return false;

    const int rotation = params.rotationDegrees;
    if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) return false;
    const bool rotated = (rotation == 90 || rotation == 270);
    const int expectedWidth = rotated ? params.height : params.width;
    const int expectedHeight = rotated ? params.width : params.height;
    if (outWidth != expectedWidth || outHeight != expectedHeight) return false;

    for (int i = 0; i < 9; ++i) {
        if (!std::isfinite(params.ccm[i])) return false;
    }
    for (int role = 0; role < 4; ++role) {
        if (!std::isfinite(params.gain[role])) return false;
    }

    const int width = params.width;
    const int height = params.height;
    const size_t pixelCount = static_cast<size_t>(width) * static_cast<size_t>(height);
    for (int k = 0; k < kBurstFrames; ++k) {
        const BurstFrame& frame = params.frames[k];
        if (frame.slot < 0 || frame.slot >= kBurstFrames) return false;
        for (int other = 0; other < k; ++other) {
            if (params.frames[other].slot == frame.slot) return false;
        }
        const RawSlot& slot = slots_[frame.slot];
        if (slot.width != width || slot.height != height) return false;
        if (slot.data.size() != pixelCount) return false;
        if (frame.exposureTimeNs <= 0) return false;
        if (!std::isfinite(frame.whiteLevel) || frame.whiteLevel <= 0.0f) return false;
        for (int role = 0; role < 4; ++role) {
            if (!std::isfinite(frame.black[role])) return false;
            if (frame.whiteLevel - frame.black[role] <= 0.0f) return false;
        }
    }

    const int* pattern = kPatterns[params.arrangement];

    // Exposure normalisation: scale each frame to the 0.0 EV reference exposure.
    const double refExposure = static_cast<double>(params.frames[kReferenceIndex].exposureTimeNs);
    float exposureScale[kBurstFrames];
    for (int k = 0; k < kBurstFrames; ++k) {
        const float scale =
            static_cast<float>(refExposure / static_cast<double>(params.frames[k].exposureTimeNs));
        if (!std::isfinite(scale) || scale <= 0.0f) return false;
        exposureScale[k] = scale;
    }

    // Align every frame to the 0.0 EV reference on the 2x2 Bayer tile grid.
    Shift shifts[kBurstFrames];
    const int tilesW = width / 2;
    const int tilesH = height / 2;
    const BurstFrame& reference = params.frames[kReferenceIndex];
    shifts[kReferenceIndex] = {0, 0};
    if (tilesW >= 2 && tilesH >= 2) {
        const std::vector<float> refTiles =
            buildTileMap(slots_[reference.slot], reference.black, reference.whiteLevel, pattern, 1.0f);
        for (int k = 0; k < kBurstFrames; ++k) {
            if (k == kReferenceIndex) continue;
            const BurstFrame& frame = params.frames[k];
            const std::vector<float> tiles = buildTileMap(
                slots_[frame.slot], frame.black, frame.whiteLevel, pattern, exposureScale[k]);
            shifts[k] =
                estimateShift(refTiles, tiles, tilesW, tilesH, kAlignClipLimit * exposureScale[k]);
        }
    }

    float invRange[kBurstFrames][4];
    for (int k = 0; k < kBurstFrames; ++k) {
        for (int role = 0; role < 4; ++role) {
            invRange[k][role] = 1.0f / (params.frames[k].whiteLevel - params.frames[k].black[role]);
        }
    }

    // Exposure-normalised weighted merge in Bayer space. Each frame is sampled at its
    // aligned, even-pixel offset so the CFA phase matches the reference site. Pixels
    // near or above saturation in their own frame lose weight, so underexposed frames
    // supply highlight detail above the 0.0 EV clipping point. Pixels that disagree
    // with the reference lose weight, which suppresses ghosts from motion.
    std::vector<float> merged(pixelCount);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const int role = pattern[((y & 1) << 1) | (x & 1)];
            const auto ownSample = [&](int k, int fx, int fy) -> float {
                const BurstFrame& frame = params.frames[k];
                const RawSlot& slot = slots_[frame.slot];
                const uint16_t raw = slot.data[static_cast<size_t>(fy) * static_cast<size_t>(width) +
                                              static_cast<size_t>(fx)];
                const float value = (static_cast<float>(raw) - frame.black[role]) * invRange[k][role];
                return value > 0.0f ? value : 0.0f;
            };

            const float refValue = ownSample(kReferenceIndex, x, y);
            float sumWeight = 0.0f;
            float sumValue = 0.0f;
            for (int k = 0; k < kBurstFrames; ++k) {
                const int fx = x + shifts[k].tileX * 2;
                const int fy = y + shifts[k].tileY * 2;
                if (fx < 0 || fx >= width || fy < 0 || fy >= height) continue;
                const float own = ownSample(k, fx, fy);
                float weightHighlight = 1.0f;
                if (own > kHighlightLimit) {
                    weightHighlight =
                        own >= 1.0f ? 0.0f : (1.0f - own) / (1.0f - kHighlightLimit);
                }
                const float value = own * exposureScale[k];
                float weightError = 1.0f;
                if (k != kReferenceIndex && refValue < kHighlightLimit) {
                    const float error = value - refValue;
                    weightError = 1.0f / (1.0f + (error * error) / (kErrorSigma * kErrorSigma));
                }
                const float weight = weightHighlight * weightError;
                sumValue += weight * value;
                sumWeight += weight;
            }
            merged[static_cast<size_t>(y) * static_cast<size_t>(width) + static_cast<size_t>(x)] =
                sumWeight > 1e-4f ? sumValue / sumWeight : refValue;
        }
    }

    // Demosaic the merged Bayer frame with the reference frame's WB gains.
    const auto sample = [&](int x, int y) -> float {
        if (x < 0) x = 0;
        if (x >= width) x = width - 1;
        if (y < 0) y = 0;
        if (y >= height) y = height - 1;
        const int role = pattern[((y & 1) << 1) | (x & 1)];
        const float value =
            merged[static_cast<size_t>(y) * static_cast<size_t>(width) + static_cast<size_t>(x)] *
            params.gain[role];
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
