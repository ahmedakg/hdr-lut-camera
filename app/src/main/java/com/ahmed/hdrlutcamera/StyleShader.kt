package com.ahmed.hdrlutcamera

/** Apple-style "Photographic Styles" presets. */
enum class PhotoStyle(val label: String) {
    STANDARD("iPhone Standard"),
    RICH_CONTRAST("Rich Contrast"),
    WARM("Warm"),
    COOL("Cool"),
    NEUTRAL("Neutral")
}

/**
 * Live Photographic Style settings.
 *
 * [tone] and [warmth] are user sliders in -1..1 that offset the preset, like the iPhone
 * Tone and Warmth controls.
 */
data class StyleSettings(
    val style: PhotoStyle = PhotoStyle.STANDARD,
    val tone: Float = 0f,
    val warmth: Float = 0f
)

/**
 * Shared "iPhone look" colour engine.
 *
 * The same math runs in two places so the viewfinder and the saved photo match:
 *  - [FRAGMENT_SHADER]: GLSL ES 3.0 for the live preview and video (PreviewRenderer).
 *  - [buildLut]: a 33x33x33 .cube LUT loaded into the C++ RAW pipeline for stills.
 *
 * Pipeline: filmic highlight roll-off -> optional 3D LUT -> style (lifted shadows,
 * filmic S-curve, warmth, saturation) -> fine organic grain -> zebra / focus peaking.
 *
 * Preset parameters: contrast, shadow lift, saturation, warmth.
 */
object StyleShader {

    /** Grain strength at full slider value. Subtle: fine, organic, stronger in the shadows. */
    const val GRAIN_STRENGTH = 0.032f

    const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec4 aTexCoord;
uniform mat4 uTexMatrix;
uniform mat4 uDisplayMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = uDisplayMatrix * vec4(aPosition.xy, 0.0, 1.0);
    vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

    const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

uniform highp samplerExternalOES uTexture;
uniform highp sampler3D uLut;
uniform float uLutSize;
uniform float uLutEnabled;
uniform float uRolloffKnee;
uniform int uStyle;
uniform float uStyleTone;
uniform float uStyleWarmth;
uniform float uGrain;
uniform float uFrameSeed;
uniform float uLog;
uniform float uZebra;
uniform float uPeaking;
uniform vec2 uTexelSize;
in vec2 vTexCoord;
out vec4 fragColor;

float lumaOf(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Filmic highlight roll-off: identity below the knee, smooth exponential shoulder above it.
vec3 filmicRollOff(vec3 color) {
    vec3 over = max(color - uRolloffKnee, 0.0);
    vec3 shoulder = uRolloffKnee + (1.0 - uRolloffKnee) * (1.0 - exp(-over / (1.0 - uRolloffKnee)));
    return mix(color, shoulder, step(vec3(uRolloffKnee), color));
}

// preset: x = contrast, y = shadow lift, z = saturation, w = warmth
vec4 styleParams(int preset) {
    if (preset == 1) return vec4(0.26, 0.010, 1.18, 0.00);   // Rich Contrast
    if (preset == 2) return vec4(0.14, 0.030, 1.06, 0.13);   // Warm
    if (preset == 3) return vec4(0.14, 0.018, 1.00, -0.11);  // Cool
    if (preset == 4) return vec4(0.05, 0.000, 0.90, 0.00);   // Neutral
    return vec4(0.12, 0.035, 1.03, 0.035);                   // iPhone Standard
}

vec3 applyStyle(vec3 c) {
    vec4 p = styleParams(uStyle);
    float contrast = clamp(p.x + 0.22 * uStyleTone, 0.0, 0.60);
    float lift = clamp(p.y - 0.02 * uStyleTone, 0.0, 0.10);
    float sat = clamp(p.z + 0.12 * uStyleTone, 0.70, 1.40);
    float warm = clamp(p.w + 0.16 * uStyleWarmth, -0.25, 0.25);

    // Subtle lifted shadows: a smooth toe that fades out by mid-grey.
    float l1 = clamp(lumaOf(c), 0.0, 1.0);
    c = c + lift * (1.0 - c) * pow(1.0 - l1, 2.0);

    // Smooth filmic S-curve, anchored at mid-grey.
    c = clamp(c + contrast * c * (1.0 - c) * (2.0 * c - 1.0), 0.0, 1.0);

    // Warmth: shift the upper mid-tones, keep blacks neutral and highlights soft.
    float l2 = lumaOf(c);
    float weight = smoothstep(0.02, 0.35, l2) * (1.0 - 0.55 * smoothstep(0.75, 1.0, l2));
    c.r += warm * weight * (1.0 - c.r) * 1.20;
    c.g += warm * weight * 0.05 * c.g;
    c.b *= (1.0 - warm * weight * 1.10);

    // Saturation around luma.
    float l3 = lumaOf(c);
    c = l3 + (c - l3) * sat;
    return clamp(c, 0.0, 1.0);
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec3 applyGrain(vec3 c) {
    if (uGrain <= 0.0005) return c;
    vec2 px = gl_FragCoord.xy + vec2(uFrameSeed * 37.0, uFrameSeed * 17.0);
    float n = hash12(px) + hash12(px + 13.7) - 1.0;
    float l = lumaOf(c);
    float w = 0.35 + 0.65 * (1.0 - smoothstep(0.0, 1.0, l));
    return clamp(c + n * uGrain * w, 0.0, 1.0);
}

void main() {
    vec3 color = texture(uTexture, vTexCoord).rgb;
    vec3 original = color;
    color = clamp(filmicRollOff(color), 0.0, 1.0);
    if (uLutEnabled > 0.5) {
        // Exact texel-centre scaling for the 33x33x33 3D LUT.
        vec3 lutCoord = (color * (uLutSize - 1.0) + 0.5) / uLutSize;
        color = texture(uLut, lutCoord).rgb;
    }
    color = applyStyle(color);
    if (uLog > 0.5) {
        // Flat / Log-Style preview: low contrast and lifted blacks, like the recorded curve.
        color = vec3(0.10) + color * 0.75;
    }
    color = applyGrain(color);

    // Zebra stripes over clipped highlights (signal white, like a pro camera).
    if (uZebra > 0.5) {
        float sourceLuma = lumaOf(clamp(original, 0.0, 1.0));
        if (sourceLuma > 0.96) {
            float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / 14.0));
            color = mix(color, vec3(0.05, 0.05, 0.05), stripe * 0.65);
        }
    }

    // Focus peaking: a Laplacian-like luma gradient, drawn in yellow-green.
    if (uPeaking > 0.5) {
        float c = lumaOf(texture(uTexture, vTexCoord).rgb);
        float l = lumaOf(texture(uTexture, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb);
        float r = lumaOf(texture(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb);
        float t = lumaOf(texture(uTexture, vTexCoord - vec2(0.0, uTexelSize.y)).rgb);
        float b = lumaOf(texture(uTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb);
        float edge = abs(l + r + t + b - 4.0 * c);
        float peak = smoothstep(0.04, 0.10, edge);
        color = mix(color, vec3(0.85, 1.0, 0.15), peak * 0.85);
    }

    fragColor = vec4(color, 1.0);
}
"""

    /** Preset parameters: contrast, shadow lift, saturation, warmth (same numbers as the shader). */
    private fun presetParams(style: PhotoStyle): FloatArray = when (style) {
        PhotoStyle.RICH_CONTRAST -> floatArrayOf(0.26f, 0.010f, 1.18f, 0.00f)
        PhotoStyle.WARM -> floatArrayOf(0.14f, 0.030f, 1.06f, 0.13f)
        PhotoStyle.COOL -> floatArrayOf(0.14f, 0.018f, 1.00f, -0.11f)
        PhotoStyle.NEUTRAL -> floatArrayOf(0.05f, 0.000f, 0.90f, 0.00f)
        PhotoStyle.STANDARD -> floatArrayOf(0.12f, 0.035f, 1.03f, 0.035f)
    }

    /** Builds a 33x33x33 LUT that applies the style to a rolled-off [0, 1] colour. */
    fun buildLut(settings: StyleSettings, size: Int = CubeLut.EXPECTED_SIZE): CubeLut {
        val data = FloatArray(size * size * size * 3)
        val p = presetParams(settings.style)
        val contrast = (p[0] + 0.22f * settings.tone).coerceIn(0f, 0.60f)
        val lift = (p[1] - 0.02f * settings.tone).coerceIn(0f, 0.10f)
        val saturation = (p[2] + 0.12f * settings.tone).coerceIn(0.70f, 1.40f)
        val warm = (p[3] + 0.16f * settings.warmth).coerceIn(-0.25f, 0.25f)

        var index = 0
        val step = 1f / (size - 1)
        for (bi in 0 until size) {
            val bIn = bi * step
            for (gi in 0 until size) {
                val gIn = gi * step
                for (ri in 0 until size) {
                    val rIn = ri * step
                    var r = rIn
                    var g = gIn
                    var b = bIn

                    val l1 = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                    val toe = lift * (1f - l1) * (1f - l1)
                    r += toe * (1f - r)
                    g += toe * (1f - g)
                    b += toe * (1f - b)

                    r = (r + contrast * r * (1f - r) * (2f * r - 1f)).coerceIn(0f, 1f)
                    g = (g + contrast * g * (1f - g) * (2f * g - 1f)).coerceIn(0f, 1f)
                    b = (b + contrast * b * (1f - b) * (2f * b - 1f)).coerceIn(0f, 1f)

                    val l2 = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                    val wMid = smoothStep(0.02f, 0.35f, l2)
                    val wHigh = 1f - 0.55f * smoothStep(0.75f, 1.0f, l2)
                    val weight = wMid * wHigh
                    r += warm * weight * (1f - r) * 1.20f
                    g += warm * weight * 0.05f * g
                    b *= (1f - warm * weight * 1.10f)

                    val l3 = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    r = l3 + (r - l3) * saturation
                    g = l3 + (g - l3) * saturation
                    b = l3 + (b - l3) * saturation

                    data[index++] = r.coerceIn(0f, 1f)
                    data[index++] = g.coerceIn(0f, 1f)
                    data[index++] = b.coerceIn(0f, 1f)
                }
            }
        }
        return CubeLut.of(size, data, settings.style.label)
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x < edge0) 0f else 1f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
