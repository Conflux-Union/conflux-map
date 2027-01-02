#version 450

// Native 26.2-26.4 RenderPearl minimal cutout shadow fragment shader.
// Must stay in sync with ObliqueShaderSources.GL_SHADOW_CUTOUT_FRAGMENT.

layout(location = 0) in vec2 vQuadUv;
layout(location = 1) in float vAlpha;
layout(location = 2) in float vCutout;

layout(location = 0) out vec4 fragColor;

bool plantCutoutOpaque(vec2 uv) {
    float cx = abs(uv.x - 0.5) * 2.0;
    if (cx < 0.22 && uv.y < 0.92) {
        return true;
    }
    if (uv.y >= 0.08 && uv.y <= 0.58 && cx <= 0.85 - abs(uv.y - 0.30) * 2.1) {
        return true;
    }
    if (uv.y > 0.52 && uv.y <= 0.96 && cx <= 0.62 - abs(uv.y - 0.74) * 2.4) {
        return true;
    }
    return false;
}

void main() {
    if (vCutout > 0.5 && (vAlpha < 0.1 || !plantCutoutOpaque(vQuadUv))) {
        discard;
    }
    fragColor = vec4(0.0);
}
