#version 450

// Native 26.2-26.4 RenderPearl vertex shader for the oblique terrain backend.
// Must stay in sync with ObliqueShaderSources.GL_VERTEX.
// Uniform bind group: ObliqueFrame (binding 0), ObliqueDraw (binding 1).

layout(location = 0) in vec3 Position;
layout(location = 1) in uint Packed;
layout(location = 2) in vec4 Color;
layout(location = 3) in uint TexSlot;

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

// ShadowMap is declared and sampled in the fragment stage.
// Normal slot table; order matches MeshVertexFormat.FACE_* (0..9).
const vec3 FACE_NORMALS[10] = vec3[10](
    vec3( 1.0,  0.0,  0.0),
    vec3(-1.0,  0.0,  0.0),
    vec3( 0.0,  1.0,  0.0),
    vec3( 0.0, -1.0,  0.0),
    vec3( 0.0,  0.0,  1.0),
    vec3( 0.0,  0.0, -1.0),
    vec3(-0.70710678, 0.0,  0.70710678),
    vec3( 0.70710678, 0.0,  0.70710678),
    vec3( 0.70710678, 0.0, -0.70710678),
    vec3(-0.70710678, 0.0, -0.70710678)
);

layout(location = 0) out vec3 vWorldPos;
layout(location = 1) out vec3 vNormal;
layout(location = 2) out vec4 vColor;
layout(location = 3) out vec4 vLightSpacePos;
layout(location = 4) out vec4 vFlags;
layout(location = 5) out float vAo;
layout(location = 6) out float vBlockLight;
layout(location = 7) out vec2 vQuadUv;
layout(location = 8) out vec2 vMatParams;
layout(location = 9) flat out uint vTexSlot;
layout(location = 10) out vec3 vLocalPos;

void main() {
    vec3 worldPos = uChunkOrigin.xyz + Position;
    vec4 clipPos = uViewProj * vec4(worldPos, 1.0);
    if (uClipParams.x > 0.5) {
        // Convert OpenGL [-1, 1] clip depth to zero-to-one clip depth.
        clipPos.z = clipPos.z * 0.5 + clipPos.w * 0.5;
    }
    gl_Position = clipPos;
    vWorldPos = worldPos;
    vLocalPos = Position;

    // Packed attribute bits (see MeshVertexFormat):
    // bits 0..3 face/normal slot, bit 4 doubleSided (0x10u, host-side culling only),
    // bit 5 cutout (0x20u), bit 6 translucent (0x40u), bit 7 fluid (0x80u),
    // bit 8 emissive (0x100u), bits 9..10 AO, bits 11..14 blockLight,
    // bits 15..16 cutout quadUv, bits 17..21 waterDepth, bits 22..24 matClass.
    uint faceDir = Packed & 0xFu;
    uint normalIndex = faceDir > 9u ? 0u : faceDir;
    vec3 normal = FACE_NORMALS[int(normalIndex)];
    vNormal = normal;
    vLightSpacePos = uLightViewProj * vec4(worldPos + normal * 0.045, 1.0);

    uint ao = (Packed >> 9u) & 0x3u;
    uint blockLight = (Packed >> 11u) & 0xFu;
    vAo = mix(0.42, 1.0, float(ao) / 3.0);
    vBlockLight = float(blockLight) / 15.0;
    vFlags = vec4(
        (Packed & 0x20u) != 0u ? 1.0 : 0.0,
        (Packed & 0x40u) != 0u ? 1.0 : 0.0,
        (Packed & 0x80u) != 0u ? 1.0 : 0.0,
        (Packed & 0x100u) != 0u ? 1.0 : 0.0
    );
    vQuadUv = vec2(
        (Packed & 0x8000u) != 0u ? 1.0 : 0.0,
        (Packed & 0x10000u) != 0u ? 1.0 : 0.0
    );
    uint waterDepth = (Packed >> 17u) & 0x1Fu;
    uint matClass = (Packed >> 22u) & 0x7u;
    vMatParams = vec2(float(waterDepth) / 31.0, float(matClass));
    vTexSlot = TexSlot;

    // Packed color is little-endian ARGB (bytes B, G, R, A in memory), so the
    // normalized vec4 attribute arrives as (B, G, R, A); swap red and blue back.
    vColor = vec4(Color.bgr, Color.a);
}
