#version 300 es
precision highp float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uInputTex;
uniform vec2 uTexelSize;
uniform int uEnablePeaking;
uniform float uThreshold;
uniform vec3 uPeakingColor;

float luminance(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

void main() {
    vec3 center = texture(uInputTex, vTexCoord).rgb;
    if (uEnablePeaking == 0) {
        fragColor = vec4(center, 1.0);
        return;
    }

    vec2 dx = vec2(uTexelSize.x, 0.0);
    vec2 dy = vec2(0.0, uTexelSize.y);

    float tl = luminance(texture(uInputTex, vTexCoord - dx - dy).rgb);
    float tc = luminance(texture(uInputTex, vTexCoord - dy).rgb);
    float tr = luminance(texture(uInputTex, vTexCoord + dx - dy).rgb);
    float ml = luminance(texture(uInputTex, vTexCoord - dx).rgb);
    float mr = luminance(texture(uInputTex, vTexCoord + dx).rgb);
    float bl = luminance(texture(uInputTex, vTexCoord - dx + dy).rgb);
    float bc = luminance(texture(uInputTex, vTexCoord + dy).rgb);
    float br = luminance(texture(uInputTex, vTexCoord + dx + dy).rgb);

    // 3x3 Sobel horizontal & vertical edge gradients
    float gx = -tl - 2.0 * ml - bl + tr + 2.0 * mr + br;
    float gy = -tl - 2.0 * tc - tr + bl + 2.0 * bc + br;
    float edgeMag = sqrt(gx * gx + gy * gy);

    float mask = smoothstep(uThreshold, uThreshold + 0.14, edgeMag);
    vec3 outColor = mix(center, uPeakingColor, mask * 0.90);
    fragColor = vec4(outColor, 1.0);
}
