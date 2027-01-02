#version 450

// Native 26.2-26.4 RenderPearl minimal opaque shadow vertex shader.
// Must stay in sync with ObliqueShaderSources.GL_SHADOW_OPAQUE_VERTEX.

layout(location = 0) in vec3 Position;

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

void main() {
    vec3 worldPos = uChunkOrigin.xyz + Position;
    vec4 clipPos = uLightViewProj * vec4(worldPos, 1.0);
    if (uClipParams.x > 0.5) {
        clipPos.z = clipPos.z * 0.5 + clipPos.w * 0.5;
    }
    gl_Position = clipPos;
}
