#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform int uApplyLog;
uniform float uShadowLift;        // 0.00 .. 0.15
uniform float uHighlightRolloff;  // 0.40 .. 1.00

// Inverse sRGB / Rec.709 EOTF to linear light
vec3 srgbToLinear(vec3 c) {
    vec3 low = c / 12.92;
    vec3 high = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(low, high, step(vec3(0.04045), c));
}

// Smooth CineLog transfer curve with soft highlight shoulder roll-off
// and adjustable shadow floor lift for gradeable 8-bit/10-bit HEVC output.
vec3 applyCineLog(vec3 linearRgb, float shadowLift, float rolloff) {
    // Soft highlight shoulder compression (Reinhard-inspired knee)
    float knee = mix(0.65, 1.60, clamp(rolloff, 0.0, 1.0));
    vec3 compressed = (linearRgb * (1.0 + linearRgb / (knee * knee))) / (1.0 + linearRgb);

    // LogC-inspired logarithmic encoding: c * log10(a * x + b) + d
    const float a = 5.555556;
    const float b = 0.052272;
    const float c = 0.247190;
    const float d = 0.385537;

    vec3 logEncoded = c * log(max(a * compressed + b, vec3(0.0001))) / log(10.0) + d;

    // Gentle saturation pull-back so Rec.709 gamut maps cleanly into Log space
    float luma = dot(logEncoded, vec3(0.2126, 0.7152, 0.0722));
    vec3 desaturated = mix(vec3(luma), logEncoded, 0.78);

    // Apply user-tunable shadow lift while preserving highlight headroom
    vec3 lifted = desaturated * (1.0 - shadowLift) + shadowLift;
    return clamp(lifted, 0.0, 1.0);
}

void main() {
    vec3 rgb = texture(uCameraTex, vTexCoord).rgb;
    if (uApplyLog == 1) {
        vec3 lin = srgbToLinear(clamp(rgb, 0.0, 1.0));
        rgb = applyCineLog(lin, uShadowLift, uHighlightRolloff);
    }
    fragColor = vec4(rgb, 1.0);
}
