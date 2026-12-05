#version 300 es
precision highp float;
precision highp sampler3D;

in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uInputTex;
uniform sampler3D uLutTex;
uniform int uEnableLut;
uniform float uLutSize;
uniform float uLutIntensity;
uniform vec3 uDomainMin;
uniform vec3 uDomainMax;

void main() {
    vec4 base = texture(uInputTex, vTexCoord);
    vec3 color = base.rgb;

    if (uEnableLut == 1 && uLutSize > 1.0) {
        vec3 denom = max(uDomainMax - uDomainMin, vec3(0.0001));
        vec3 normalized = clamp((color - uDomainMin) / denom, 0.0, 1.0);
        // Align sample coordinates to exact 3D texel centers for artifact-free trilinear lookup
        float scale = (uLutSize - 1.0) / uLutSize;
        float offset = 0.5 / uLutSize;
        vec3 lutCoord = normalized * scale + vec3(offset);
        vec3 graded = texture(uLutTex, lutCoord).rgb;
        color = mix(color, graded, clamp(uLutIntensity, 0.0, 1.0));
    }

    fragColor = vec4(color, 1.0);
}
