#version 450

// Native 26.2-26.4 RenderPearl minimal opaque shadow fragment shader.
// Writes constant zero to location 0 for 26.2/26.3 dummy color attachment compatibility;
// ignored on 26.4 DEPTH_ONLY render passes.

layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = vec4(0.0);
}
