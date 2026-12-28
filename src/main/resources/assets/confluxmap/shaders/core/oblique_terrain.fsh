#version 450

// Native 26.2-26.4 RenderPearl fragment shader for cutout foliage and translucent water.
// Must stay in sync with ObliqueShaderSources.GL_FRAGMENT.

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

uniform sampler2D ShadowMap;

layout(location = 0) in vec3 vWorldPos;
layout(location = 1) in vec3 vNormal;
layout(location = 2) in vec4 vColor;
layout(location = 3) in vec4 vLightSpacePos;
layout(location = 4) in vec4 vFlags;
layout(location = 5) in float vAo;
layout(location = 6) in float vBlockLight;
layout(location = 7) in vec2 vQuadUv;
layout(location = 8) in vec2 vMatParams;

layout(location = 0) out vec4 fragColor;

vec3 srgbToLin(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

vec3 linToSrgb(vec3 c) {
    return pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2));
}

vec3 toneMapACESSoft(vec3 x) {
    x *= 0.88;
    vec3 num = x * (2.51 * x + 0.03);
    vec3 den = x * (2.43 * x + 0.59) + 0.14;
    return clamp(num / den, 0.0, 1.0);
}

vec3 applyVibrance(vec3 rgb, float amount) {
    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(rgb.r, max(rgb.g, rgb.b));
    float minC = min(rgb.r, min(rgb.g, rgb.b));
    float sat = maxC - minC;
    float boost = amount * (1.0 - sat);
    return clamp(mix(vec3(luma), rgb, 1.0 + boost), 0.0, 1.0);
}

vec3 evalHemisphere(vec3 n, vec3 zenithLin, vec3 horizLin, float groundScale) {
    vec3 groundLin = horizLin * vec3(0.84, 0.78, 0.68) * groundScale;
    if (n.y >= 0.0) {
        return mix(horizLin, zenithLin, clamp(n.y, 0.0, 1.0));
    }
    return mix(horizLin, groundLin, clamp(-n.y, 0.0, 1.0));
}

vec3 evalNightGlow(float blockGlow, float nightFactor, vec3 glowTintLin) {
    float g = clamp(blockGlow, 0.0, 1.0);
    float curve = pow(g, 1.75);
    vec3 coreWarm = vec3(1.00, 0.80, 0.44);
    vec3 outerAmber = vec3(0.98, 0.42, 0.12);
    vec3 tempCol = mix(outerAmber, coreWarm, smoothstep(0.25, 0.92, g)) * glowTintLin;
    return tempCol * (curve * mix(0.28, 1.55, nightFactor));
}

vec3 applyAtmosphericFog(
    vec3 litLin,
    vec3 worldPos,
    vec3 sunDir,
    vec3 fogLin,
    vec3 sunLin
) {
    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);
    float viewDistance = max(0.0, dot(worldPos - uCameraPosPitch.xyz, camForward));
    float fogStart = uClipParams.w;
    float fogEnd = max(uGlowFogEnd.w, fogStart + 1e-3);
    float fogRange = clamp((viewDistance - fogStart) / (fogEnd - fogStart), 0.0, 1.0);
    float pitch = clamp(uCameraPosPitch.w, -1.5707963, 1.5707963);
    float horizonFacing = 1.0 - smoothstep(0.0, 1.5707963, abs(pitch));
    float baseFog = 1.0 - exp(-fogRange * fogRange * 2.15);
    float valleyHeight = max(0.0, worldPos.y - uAtmosParams.y);
    float valleyMist = exp(-valleyHeight * 0.028) * 0.22 * fogRange;
    float fogAmount = clamp(
        (baseFog + valleyMist) * uFogColorDensity.w * mix(0.22, 1.0, horizonFacing),
        0.0,
        0.95
    );
    float mie = pow(max(dot(camForward, sunDir), 0.0), 6.0) * (0.28 + 0.55 * uAtmosParams.z);
    vec3 fogWithMie = fogLin + sunLin * (mie * (1.0 - clamp(uAmbientColor.w, 0.0, 1.0)) * 0.42);
    return mix(litLin, fogWithMie, fogAmount);
}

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

const vec2 VOGEL_OFFSETS[10] = vec2[10](
    vec2( 0.2236,  0.0000),
    vec2(-0.2846,  0.2623),
    vec2( 0.0439, -0.4981),
    vec2( 0.3404,  0.4839),
    vec2(-0.6251, -0.2431),
    vec2( 0.6518, -0.3545),
    vec2(-0.3490,  0.7267),
    vec2(-0.1803, -0.8473),
    vec2( 0.7209,  0.5746),
    vec2(-0.9675, -0.0972)
);

float interleavedGradientNoise(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

float sampleShadowPCF(vec3 coord, float bias) {
    float radius = max(uClipParams.y, 1e-6) * 1.65;
    float angle = interleavedGradientNoise(gl_FragCoord.xy) * 6.2831853;
    float sa = sin(angle);
    float ca = cos(angle);
    mat2 rot = mat2(ca, -sa, sa, ca);
    float lit = 0.0;
    for (int i = 0; i < 10; i++) {
        vec2 uv = coord.xy + (rot * VOGEL_OFFSETS[i]) * radius;
        float stored = texture(ShadowMap, uv).r;
        lit += (coord.z - bias <= stored) ? 1.0 : 0.0;
    }
    return lit * 0.1;
}

void main() {
    float cutout = vFlags.x;
    if (cutout > 0.5 && (vColor.a < 0.1 || !plantCutoutOpaque(vQuadUv))) {
        discard;
    }

    float emissive = vFlags.w;
    bool isFoliage = abs(vMatParams.y - 1.0) < 0.25;
    bool isSnowIce = abs(vMatParams.y - 3.0) < 0.25;

    vec3 normal = normalize(vNormal);
    vec3 sunDir = uSunDirStrength.xyz;
    float rawNdl = dot(normal, sunDir);
    float ndl = max(rawNdl, 0.0);

    float shadowVisibility = 1.0;
    if (uClipParams.z > 0.5 && uSunDirStrength.w > 0.001 && (ndl > 0.0 || isFoliage)) {
        vec3 proj = vLightSpacePos.xyz / vLightSpacePos.w;
        proj = proj * 0.5 + 0.5;
        if (vLightSpacePos.w > 0.0
            && proj.x > 0.0 && proj.x < 1.0
            && proj.y > 0.0 && proj.y < 1.0
            && proj.z > 0.0 && proj.z < 1.0) {
            float slope = 1.0 - ndl;
            float bias = max(uSunColor.w, 0.0) * (0.85 + 1.35 * slope);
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

    float shadowDarkening = uSunDirStrength.w * (1.0 - shadowVisibility);
    shadowDarkening *= 1.0 - 0.72 * blockGlow;
    float directVis = 1.0 - shadowDarkening;

    vec3 albedoLin = srgbToLin(vColor.rgb);
    vec3 sunLin = srgbToLin(uSunColor.rgb) * mix(1.52, 0.44, nightFactor);
    vec3 skyHorizLin = srgbToLin(uAmbientColor.rgb);
    vec3 skyZenithLin = srgbToLin(uSkyZenithExposure.rgb);
    vec3 shadowTintLin = srgbToLin(uShadowTintGround.rgb);
    vec3 fogLin = srgbToLin(uFogColorDensity.rgb);
    vec3 glowTintLin = srgbToLin(uGlowFogEnd.rgb);
    float exposure = max(uSkyZenithExposure.w, 0.5);

    float ao = clamp(vAo, 0.0, 1.0);
    vec3 hemi = evalHemisphere(normal, skyZenithLin, skyHorizLin, uShadowTintGround.w);
    vec3 ambientTerm = hemi * mix(shadowTintLin, vec3(1.0), 0.36 + 0.64 * directVis) * mix(pow(ao, 1.12), 1.0, 0.06);
    vec3 warmGlow = evalNightGlow(blockGlow, nightFactor, glowTintLin);

    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);

    if (vFlags.z > 0.5) {
        float depth = max(1.0, vMatParams.x * 31.0);
        float tSec = uAtmosParams.x;
        float rippleFade = 1.0 - smoothstep(1.0, 4.0, uAtmosParams.w);
        vec2 wp = vWorldPos.xz;
        float w1 = sin(wp.x * 1.65 + wp.y * 0.95 + tSec * 1.45);
        float w2 = cos(wp.x * 1.15 - wp.y * 1.80 - tSec * 1.10);
        vec3 wNormal = normalize(normal + vec3(w1 * 0.032, 0.0, w2 * 0.032) * rippleFade);
        vec3 viewDir = normalize(-camForward);
        float ndv = max(dot(wNormal, viewDir), 0.0);
        float fresnel = 0.02 + 0.98 * pow(1.0 - ndv, 5.0);
        vec3 shallowCol = albedoLin * vec3(1.12, 1.24, 1.18);
        vec3 deepCol = albedoLin * vec3(0.46, 0.64, 0.92);
        float depthT = 1.0 - exp(-depth * 0.18);
        vec3 waterBody = mix(shallowCol, deepCol, depthT);
        float causticMask = exp(-depth * 0.35) * rippleFade * directVis;
        float caustic = pow(max(0.0, sin(wp.x * 3.1 + tSec * 1.8) * cos(wp.y * 3.3 - tSec * 1.4)), 2.0);
        waterBody += sunLin * (caustic * causticMask * 0.18);
        float lipAo = mix(0.70, 1.0, ao);
        vec3 waterLit = waterBody * (sunLin * (max(dot(wNormal, sunDir), 0.0) * directVis) + ambientTerm) * lipAo;
        vec3 skyRefl = mix(skyHorizLin, skyZenithLin, 0.55);
        waterLit = mix(waterLit, skyRefl * (0.85 + 0.15 * directVis), clamp(fresnel * 0.82, 0.04, 0.78));
        vec3 halfVec = normalize(sunDir + viewDir);
        float spec = pow(max(dot(wNormal, halfVec), 0.0), 112.0) * (0.85 + 0.35 * uAtmosParams.z);
        waterLit += sunLin * (spec * directVis * mix(1.0, 0.45, nightFactor));
        waterLit += warmGlow * 0.65;
        waterLit = applyAtmosphericFog(waterLit, vWorldPos, sunDir, fogLin, sunLin);
        vec3 mapped = applyVibrance(toneMapACESSoft(waterLit * exposure), 0.14);
        float waterAlpha = clamp(0.46 + 0.44 * (1.0 - exp(-depth * 0.24)) + fresnel * 0.28, 0.48, 0.96);
        fragColor = vec4(linToSrgb(mapped), waterAlpha);
        return;
    }

    float diffTerm = isFoliage ? clamp((rawNdl + 0.35) / 1.35, 0.0, 1.0) : ndl;
    vec3 directTerm = sunLin * (diffTerm * directVis);
    vec3 sssTerm = vec3(0.0);
    if (isFoliage) {
        float backScatter = pow(clamp(dot(camForward, sunDir), 0.0, 1.0), 3.0) * 0.28 + 0.14 * (1.0 - ndl);
        sssTerm = sunLin * (backScatter * directVis * mix(1.0, 0.25, nightFactor));
    }

    float bevelMul = 1.0;
    float bevelFade = smoothstep(1.35, 0.55, uAtmosParams.w);
    if (bevelFade > 0.01 && vFlags.x < 0.5 && vFlags.y < 0.5) {
        vec3 bf = fract(vWorldPos);
        vec3 edgeD = min(bf, 1.0 - bf);
        vec3 fw = max(fwidth(vWorldPos), vec3(1e-4));
        vec3 mask = 1.0 - abs(normal);
        vec3 edgeW = smoothstep(vec3(0.0), fw * 1.4 + vec3(0.035), edgeD);
        float nearEdge = 1.0 - min(mix(1.0, edgeW.x, mask.x), min(mix(1.0, edgeW.y, mask.y), mix(1.0, edgeW.z, mask.z)));
        bevelMul = 1.0 + bevelFade * nearEdge * (normal.y > 0.5 ? 0.038 : -0.042);
    }

    vec3 lighting = (directTerm + sssTerm) * mix(0.75, 1.0, ao) + ambientTerm + warmGlow;
    if (isSnowIce) {
        vec3 viewDir = normalize(-camForward);
        vec3 halfVec = normalize(sunDir + viewDir);
        float snowSpec = pow(max(dot(normal, halfVec), 0.0), 28.0) * 0.14 * directVis;
        lighting += sunLin * snowSpec;
    }
    if (emissive > 0.5) {
        lighting += glowTintLin * 0.55;
    }
    vec3 litLin = albedoLin * lighting * bevelMul;

    if (nightFactor > 0.05) {
        float luma = dot(litLin, vec3(0.2126, 0.7152, 0.0722));
        vec3 lunarCool = vec3(luma * 0.84, luma * 0.94, luma * 1.18);
        float purkinje = nightFactor * 0.24 * (1.0 - blockGlow);
        litLin = mix(litLin, lunarCool, purkinje);
    }

    litLin = applyAtmosphericFog(litLin, vWorldPos, sunDir, fogLin, sunLin);
    vec3 mapped = applyVibrance(toneMapACESSoft(litLin * exposure), 0.14);
    float outAlpha = vFlags.y > 0.5 ? vColor.a : 1.0;
    fragColor = vec4(linToSrgb(mapped), outAlpha);
}
