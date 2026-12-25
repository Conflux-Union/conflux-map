#version 450

// Native 26.2-26.4 RenderPearl fragment shader for the oblique terrain backend.
// Must stay in sync with ObliqueShaderSources.GL_FRAGMENT.
// Uniform bind group: ObliqueFrame (binding 0), ObliqueDraw (binding 1), ShadowMap (unit 0).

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
    vec4 uReserved;
};

layout(std140) uniform ObliqueDraw {
    vec4 uChunkOrigin;
};

uniform sampler2D ShadowMap;

layout(location = 0) in vec3 vWorldPos;
layout(location = 1) in vec3 vNormal;
layout(location = 2) in vec4 vColor;
layout(location = 3) in vec4 vLightSpacePos;
layout(location = 4) in vec4 vFlags;
layout(location = 5) in float vAo;
layout(location = 6) in float vBlockLight;
layout(location = 7) in vec2 vQuadUv;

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

float sampleShadowPCF(vec3 coord, float bias) {
    float texel = max(uClipParams.y, 1e-6);
    float lit = 0.0;
    for (int x = -1; x <= 1; x++) {
        for (int y = -1; y <= 1; y++) {
            vec2 uv = coord.xy + vec2(float(x), float(y)) * texel;
            float stored = texture(ShadowMap, uv).r;
            lit += (coord.z - bias <= stored) ? 1.0 : 0.0;
        }
    }
    return lit / 9.0;
}

void main() {
    float cutout = vFlags.x;
    float emissive = vFlags.w;
    if (cutout > 0.5 && (vColor.a < 0.1 || !plantCutoutOpaque(vQuadUv))) {
        discard;
    }

    vec3 normal = normalize(vNormal);
    vec3 sunVec = uSunDirStrength.xyz;
    float sunLen = length(sunVec);
    vec3 sunDir = sunLen > 1e-5 ? sunVec / sunLen : vec3(0.0, 1.0, 0.0);
    float ndl = max(dot(normal, sunDir), 0.0);

    float shadowVisibility = 1.0;
    if (uClipParams.z > 0.5 && uSunDirStrength.w > 0.001) {
        vec3 proj = vLightSpacePos.xyz / vLightSpacePos.w;
        proj = proj * 0.5 + 0.5;
        if (vLightSpacePos.w > 0.0
            && proj.x > 0.0 && proj.x < 1.0
            && proj.y > 0.0 && proj.y < 1.0
            && proj.z > 0.0 && proj.z < 1.0) {
            // Normal/slope bias from uSunColor.w, smoothly faded near frustum edge.
            float slope = 1.0 - ndl;
            float bias = max(uSunColor.w, 0.0) * (1.0 + 1.5 * slope);
            float edgeDist = min(
                min(min(proj.x, 1.0 - proj.x), min(proj.y, 1.0 - proj.y)),
                min(proj.z, 1.0 - proj.z)
            );
            float edgeFade = smoothstep(0.0, 0.08, edgeDist);
            shadowVisibility = mix(1.0, sampleShadowPCF(proj, bias), edgeFade);
        }
    }

    float nightFactor = clamp(uAmbientColor.w, 0.0, 1.0);
    float blockGlow = clamp(vBlockLight, 0.0, 1.0);
    if (emissive > 0.5) {
        blockGlow = 1.0;
    }

    // Block light also reduces shadow darkening.
    float shadowDarkening = uSunDirStrength.w * (1.0 - shadowVisibility);
    shadowDarkening *= 1.0 - 0.75 * blockGlow;
    float directVisibility = 1.0 - shadowDarkening;

    float ao = clamp(vAo, 0.0, 1.0);
    vec3 direct = uSunColor.rgb * (ndl * directVisibility);
    vec3 ambient = uAmbientColor.rgb;
    vec3 warmGlow = uGlowFogEnd.rgb * (blockGlow * mix(0.35, 1.0, nightFactor));
    vec3 lighting = (direct + ambient) * ao + warmGlow;
    if (emissive > 0.5) {
        lighting += uGlowFogEnd.rgb * 0.35;
    }
    vec3 color = vColor.rgb * lighting;

    // Low-pitch distance fog toward the horizon color, measured along the camera forward axis
    // so foreground terrain in front of the orbit target never fogs.
    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);
    float viewDistance = max(0.0, dot(vWorldPos - uCameraPosPitch.xyz, camForward));
    float fogStart = uClipParams.w;
    float fogEnd = max(uGlowFogEnd.w, fogStart + 1e-3);
    float fogRange = clamp((viewDistance - fogStart) / (fogEnd - fogStart), 0.0, 1.0);
    float pitch = clamp(uCameraPosPitch.w, -1.5707963, 1.5707963);
    float horizonFacing = 1.0 - smoothstep(0.0, 1.5707963, abs(pitch));
    float fogAmount = clamp(
        fogRange * uFogColorDensity.w * mix(0.25, 1.0, horizonFacing),
        0.0,
        1.0
    );
    color = mix(color, uFogColorDensity.rgb, fogAmount);

    float outAlpha = vFlags.y > 0.5 ? vColor.a : 1.0;
    fragColor = vec4(color, outAlpha);
}
