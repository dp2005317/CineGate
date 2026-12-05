#version 300 es
precision highp float;

layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

uniform mat4 uTexMatrix;
uniform vec2 uViewportScale;

out vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition * uViewportScale, 0.0, 1.0);
    vec4 transformed = uTexMatrix * vec4(aTexCoord, 0.0, 1.0);
    vTexCoord = transformed.xy;
}
