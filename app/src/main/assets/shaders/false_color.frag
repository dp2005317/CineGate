#version 300 es
precision highp float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uInputTex;
uniform int uEnableFalseColor;
uniform int uEnableZebras;
uniform float uZebraThreshold; // Normalized IRE 0.0..1.0 (e.g., 0.70 or 0.95)
uniform float uTimeSec;

vec3 ireToFalseColor(float ire) {
    if (ire < 0.05) {
        return vec3(0.45, 0.05, 0.75); // Crushed blacks -> Purple
    } else if (ire < 0.15) {
        return vec3(0.06, 0.24, 0.88); // Deep shadows -> Blue
    } else if (ire < 0.38) {
        return vec3(0.05, 0.56, 0.64); // Under middle gray -> Teal
    } else if (ire < 0.45) {
        return vec3(0.16, 0.80, 0.28); // 18% Middle Gray (40-44 IRE) -> Green
    } else if (ire < 0.58) {
        return vec3(0.48, 0.48, 0.52); // Neutral midtones -> Gray
    } else if (ire < 0.70) {
        return vec3(0.95, 0.56, 0.70); // Skin tones (58-70 IRE) -> Pink
    } else if (ire < 0.85) {
        return vec3(0.96, 0.85, 0.15); // Highlights -> Yellow
    } else if (ire < 0.95) {
        return vec3(0.98, 0.48, 0.08); // Near clip -> Orange
    } else {
        return vec3(0.98, 0.12, 0.12); // Clipping (>95 IRE) -> Red
    }
}

void main() {
    vec3 color = texture(uInputTex, vTexCoord).rgb;
    float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));

    if (uEnableFalseColor == 1) {
        color = ireToFalseColor(luma);
    } else if (uEnableZebras == 1 && luma >= uZebraThreshold) {
        float diag = gl_FragCoord.x + gl_FragCoord.y - uTimeSec * 48.0;
        float stripe = step(0.5, fract(diag / 14.0));
        vec3 zebraColor = mix(vec3(0.06, 0.06, 0.08), vec3(1.0, 0.96, 0.88), stripe);
        color = mix(color, zebraColor, 0.82);
    }

    fragColor = vec4(color, 1.0);
}
