#version 450

// Native 26.2-26.4 RenderPearl minimal cutout shadow vertex shader.
// Must stay in sync with ObliqueShaderSources.GL_SHADOW_CUTOUT_VERTEX.

layout(location = 0) in vec3 Position;
layout(location = 1) in uint Packed;
layout(location = 2) in vec4 Color;

layout(std140) uniform ObliqueFrame {
    mat4 uViewProj;
    mat4 uLightViewProj;
    vec4 uSunDirStrength;
    vec4 uSunColor;
    vec4 uAmbientColor;
    vec4 uFogColorDensity;
    vec4 uCameraPosPitch;
    vec4 uClipParams;
    vec4 uGlowFogEnd;
    vec4 uAtmosParams;
    vec4 uSkyZenithExposure;
    vec4 uShadowTintGround;
};

layout(std140) uniform ObliqueDraw {
    vec4 uChunkOrigin;
};

layout(location = 0) out vec2 vQuadUv;
layout(location = 1) out float vAlpha;
layout(location = 2) out float vCutout;

void main() {
    vec3 worldPos = uChunkOrigin.xyz + Position;
    vec4 clipPos = uLightViewProj * vec4(worldPos, 1.0);
    if (uClipParams.x > 0.5) {
        clipPos.z = clipPos.z * 0.5 + clipPos.w * 0.5;
    }
    gl_Position = clipPos;
    vQuadUv = vec2(
        (Packed & 0x8000u) != 0u ? 1.0 : 0.0,
        (Packed & 0x10000u) != 0u ? 1.0 : 0.0
    );
    vAlpha = Color.a;
    vCutout = (Packed & 0x20u) != 0u ? 1.0 : 0.0;
}
