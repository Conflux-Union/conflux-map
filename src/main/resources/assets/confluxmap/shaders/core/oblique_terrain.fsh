#version 450

// Native 26.2-26.4 RenderPearl fragment shader for cutout foliage and physical translucent water.
// Synced with ObliqueShaderSources.GL_FRAGMENT + AgX filmic tonemapping.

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
uniform sampler2D BlockAtlas;
uniform sampler2D SpriteUvTex;

layout(location = 0) in vec3 vWorldPos;
layout(location = 1) in vec3 vNormal;
layout(location = 2) in vec4 vColor;
layout(location = 3) in vec4 vLightSpacePos;
layout(location = 4) in vec4 vFlags;
layout(location = 5) in float vAo;
layout(location = 6) in float vBlockLight;
layout(location = 7) in vec2 vQuadUv;
layout(location = 8) in vec2 vMatParams;
layout(location = 9) flat in uint vTexSlot;
layout(location = 10) in vec3 vLocalPos;

layout(location = 0) out vec4 fragColor;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float hash13(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

float valueNoise2D(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbmClouds(vec2 p) {
    float v = 0.0;
    float a = 0.52;
    mat2 rot = mat2(0.80, -0.60, 0.60, 0.80);
    for (int i = 0; i < 4; i++) {
        v += a * valueNoise2D(p);
        p = rot * p * 2.04 + vec2(17.1, 31.7);
        a *= 0.48;
    }
    return v;
}

float fbmCloudsFast(vec2 p) {
    float v = 0.62 * valueNoise2D(p);
    v += 0.38 * valueNoise2D(p * 2.13 + vec2(11.3, 27.9));
    return v;
}

float evalCloudShadow(vec3 worldPos, vec3 sunDir, float timeSec, float nightFactor) {
    if (nightFactor > 0.92) {
        return 1.0;
    }
    float dy = max(sunDir.y, 0.22);
    float altDelta = max(0.0, 210.0 - worldPos.y);
    vec2 cloudP = (worldPos.xz + sunDir.xz * (altDelta / dy)) * 0.0082 + vec2(timeSec * 0.018, timeSec * 0.007);
    float n = fbmCloudsFast(cloudP);
    float cov = smoothstep(0.50, 0.80, n);
    return 1.0 - cov * ((1.0 - nightFactor) * 0.30);
}

float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = max(1e-4, 1.0 + g2 - 2.0 * g * cosTheta);
    return (1.0 - g2) / (12.5663706 * denom * sqrt(denom));
}

float interleavedGradientNoise(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

vec3 srgbToLin(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

vec3 agxDefaultContrastApprox(vec3 x) {
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    return + 15.5     * x4 * x2
           - 40.14    * x4 * x
           + 31.96    * x4
           - 6.868    * x2 * x
           + 0.4298   * x2
           + 0.1191   * x
           - 0.00232;
}

vec3 toneMapAgX(vec3 val) {
    const mat3 agxMat = mat3(
        0.842479062253094,  0.0423282422610123, 0.0423756549057051,
        0.0784335999999992, 0.878468636469772,  0.0784336,
        0.0792237451477643, 0.0791661274605434, 0.879142973793104
    );
    const mat3 agxMatInv = mat3(
         1.19687900512017,   -0.0528968517574562, -0.0529716355144438,
        -0.0980208811401368,  1.15190312990417,   -0.0980434501171241,
        -0.0990297440797205, -0.0989611768448433,  1.15107367264116
    );
    const float minEv = -12.47393;
    const float maxEv = 4.026069;
    val = agxMat * max(val, vec3(0.0));
    val = clamp(log2(max(val, vec3(1e-6))), minEv, maxEv);
    val = (val - minEv) / (maxEv - minEv);
    val = agxDefaultContrastApprox(val);
    val = agxMatInv * val;
    val = clamp(val, 0.0, 1.0);
    val = pow(val, vec3(0.98));
    float luma = dot(val, vec3(0.2126, 0.7152, 0.0722));
    return clamp(mix(vec3(luma), val, 1.08), 0.0, 1.0);
}

vec3 applySrgbVibrance(vec3 srgb, float amount) {
    float luma = dot(srgb, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(srgb.r, max(srgb.g, srgb.b));
    float minC = min(srgb.r, min(srgb.g, srgb.b));
    float sat = maxC - minC;
    return clamp(mix(vec3(luma), srgb, 1.0 + amount * (1.0 - sat)), 0.0, 1.0);
}

vec3 evalHemisphere(vec3 n, vec3 zenithLin, vec3 horizLin, float groundScale) {
    vec3 groundLin = horizLin * vec3(0.84, 0.86, 0.94) * groundScale;
    if (n.y >= 0.0) {
        return mix(horizLin, zenithLin, pow(clamp(n.y, 0.0, 1.0), 0.72));
    }
    return mix(horizLin, groundLin, clamp(-n.y, 0.0, 1.0));
}

vec3 evalNightGlow(float blockGlow, float nightFactor) {
    float g = clamp(blockGlow, 0.0, 1.0);
    if (g <= 0.001) {
        return vec3(0.0);
    }
    float curve = pow(g, 2.35);
    vec3 outerAmber = vec3(1.00, 0.52, 0.14);
    vec3 midGold = vec3(1.00, 0.76, 0.34);
    vec3 coreWarm = vec3(1.00, 0.93, 0.70);
    vec3 tempCol = mix(outerAmber, midGold, smoothstep(0.18, 0.68, g));
    tempCol = mix(tempCol, coreWarm, smoothstep(0.68, 1.0, g));
    return tempCol * (curve * mix(0.12, 1.38, nightFactor));
}

float sampleCloudVolume(vec2 p, float hFrac, float timeSec) {
    vec2 wind = vec2(timeSec * 0.014, timeSec * 0.006);
    float base = fbmClouds(p + wind);
    float detail = valueNoise2D(p * 3.1 - wind * 1.8);
    float hProfile = smoothstep(0.0, 0.22, hFrac) * (1.0 - smoothstep(0.55, 1.0, hFrac));
    float shape = (base - 0.16 * detail * (0.35 + 0.65 * hFrac)) * hProfile;
    return clamp(smoothstep(0.30, 0.66, shape), 0.0, 1.0);
}

vec3 evalProceduralSky(vec3 dir, vec3 sunDir, vec3 zenithLin, vec3 horizLin, vec3 fogLin, vec3 sunLin, float nightFactor, float warmFactor, float timeSec) {
    vec3 d = normalize(dir);
    float up = clamp(d.y, 0.0, 1.0);
    float horizPow = pow(1.0 - up, mix(3.4, 4.0, warmFactor));
    vec3 sky = mix(zenithLin, horizLin, pow(1.0 - up, mix(1.65, 2.25, warmFactor)));
    sky = mix(sky, fogLin * mix(1.02, 0.62, nightFactor), horizPow * (0.56 + 0.34 * warmFactor));
    float cosSun = max(dot(d, sunDir), 0.0);
    float mieBroad = pow(cosSun, 4.2) * (0.30 + 1.10 * warmFactor);
    float mieTight = pow(cosSun, 34.0) * (0.72 + 1.45 * warmFactor);
    float sunDisk = smoothstep(0.996, 0.999, cosSun) * mix(4.2, 0.95, nightFactor);
    sky += sunLin * ((mieBroad + mieTight) * mix(0.48, 0.16, nightFactor) + sunDisk);
    if (d.y > 0.04) {
        float invDy = 1.0 / max(d.y, 0.08);
        vec2 p = d.xz * invDy * 1.35;
        float dens = sampleCloudVolume(p, 0.45, timeSec) * smoothstep(0.04, 0.22, d.y);
        if (dens > 0.004) {
            float dSun = sampleCloudVolume(p + sunDir.xz * 0.22, 0.65, timeSec);
            float beer = exp(-dSun * 2.1);
            float phase = hgPhase(dot(d, sunDir), 0.65) * 4.5 + 0.35;
            vec3 cloudCol = sunLin * (beer * phase * mix(0.72, 0.22, nightFactor)) + mix(horizLin, zenithLin, 0.4) * mix(0.85, 0.35, nightFactor);
            sky = mix(sky, cloudCol, clamp(dens * 0.82, 0.0, 0.88));
        }
    }
    return sky;
}

vec3 evalWaterNormal(vec2 wp, float tSec, float blocksPerPx) {
    float detailFade = 1.0 - smoothstep(0.20, 1.10, blocksPerPx);
    float broadFade = 1.0 - smoothstep(1.4, 7.0, blocksPerPx);
    float p1 = wp.x * 0.62 + wp.y * 0.38 + tSec * 1.15;
    float p2 = wp.x * -0.48 + wp.y * 0.78 - tSec * 0.95;
    float gx = cos(p1) * 0.62 * 0.017 + cos(p2) * -0.48 * 0.014;
    float gz = cos(p1) * 0.38 * 0.017 + cos(p2) * 0.78 * 0.014;
    if (detailFade > 0.01) {
        float p3 = wp.x * 1.65 - wp.y * 1.15 + tSec * 1.75;
        float p4 = wp.x * 1.25 + wp.y * 1.95 - tSec * 1.55;
        gx += (cos(p3) * 1.65 * 0.0055 + cos(p4) * 1.25 * 0.0045) * detailFade;
        gz += (cos(p3) * -1.15 * 0.0055 + cos(p4) * 1.95 * 0.0045) * detailFade;
    }
    return normalize(vec3(-gx * broadFade, 1.0, -gz * broadFade));
}

float evalCaustics(vec2 p, float tSec) {
    vec2 p1 = p * 0.85 + vec2(tSec * 0.32, -tSec * 0.24);
    vec2 p2 = p * 1.25 + vec2(-tSec * 0.26, tSec * 0.36);
    float c1 = abs(sin(p1.x * 2.3 + sin(p1.y * 2.1 + tSec * 0.9)) + cos(p1.y * 2.5 + cos(p1.x * 1.9 - tSec * 0.7)));
    float c2 = abs(sin(p2.x * 2.7 - cos(p2.y * 2.4 - tSec * 0.8)) + cos(p2.y * 2.2 + sin(p2.x * 2.6 + tSec * 1.1)));
    float r1 = pow(clamp(1.0 - c1 * 0.52, 0.0, 1.0), 3.2);
    float r2 = pow(clamp(1.0 - c2 * 0.52, 0.0, 1.0), 3.2);
    return clamp((r1 + r2) * 0.75, 0.0, 1.2);
}

float evalGGX(vec3 n, vec3 v, vec3 l, float roughness) {
    vec3 h = normalize(v + l);
    float ndh = max(dot(n, h), 0.0);
    float a = roughness * roughness;
    float a2 = a * a;
    float d = ndh * ndh * (a2 - 1.0) + 1.0;
    float ndf = a2 / max(3.14159265 * d * d, 1e-5);
    return min(ndf * max(dot(n, l), 0.0) * 0.22, 12.0);
}

vec3 applyAtmosphericFog(vec3 litLin, vec3 worldPos, vec3 sunDir, vec3 fogLin, vec3 skyHorizLin, vec3 sunLin) {
    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);
    float relDist = dot(worldPos - uCameraPosPitch.xyz, camForward);
    float viewDistance = max(0.0, relDist);
    float warmFactor = clamp(uAtmosParams.z, 0.0, 1.0);
    float nightFactor = clamp(uAmbientColor.w, 0.0, 1.0);
    float fogStart = uClipParams.w * mix(0.65, 0.55, warmFactor);
    float fogEnd = max(uGlowFogEnd.w, fogStart + 24.0);
    float fogRange = clamp((viewDistance - fogStart) / (fogEnd - fogStart), 0.0, 1.0);
    float pitch = clamp(uCameraPosPitch.w, 0.20, 1.5707963);
    float horizonFacing = 1.0 - smoothstep(0.28, 1.38, pitch);
    float baseFog = 1.0 - exp(-fogRange * fogRange * 1.95);
    float valleyHeight = max(0.0, worldPos.y - (uAtmosParams.y - 2.0));
    float distRamp = smoothstep(-28.0, 75.0, relDist);
    float valleyMist = exp(-valleyHeight * 0.068) * (0.008 + 0.14 * warmFactor + 0.05 * nightFactor) * distRamp;
    float fogAmount = clamp((baseFog * uFogColorDensity.w * (1.0 + warmFactor * 0.25) + valleyMist) * mix(0.24, 0.92, horizonFacing), 0.0, 0.85);
    float mie = pow(max(dot(camForward, sunDir), 0.0), 5.0) * (0.14 + 0.40 * warmFactor);
    vec3 fogWithMie = mix(fogLin, skyHorizLin, 0.30 * (1.0 - warmFactor)) + sunLin * (mie * (1.0 - nightFactor) * 0.25);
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

const vec2 VOGEL_OFFSETS[12] = vec2[12](
    vec2( 0.2041,  0.0000),
    vec2(-0.2598,  0.2394),
    vec2( 0.0401, -0.4547),
    vec2( 0.3108,  0.4417),
    vec2(-0.5706, -0.2219),
    vec2( 0.5950, -0.3236),
    vec2(-0.3186,  0.6634),
    vec2(-0.1646, -0.7735),
    vec2( 0.6581,  0.5246),
    vec2(-0.8832, -0.0887),
    vec2( 0.7204, -0.6428),
    vec2(-0.2412,  0.9420)
);

float sampleShadowPCF(vec3 coord, float bias) {
    float texel = max(uClipParams.y, 1e-6);
    float angle = interleavedGradientNoise(gl_FragCoord.xy) * 6.2831853;
    float sa = sin(angle);
    float ca = cos(angle);
    mat2 rot = mat2(ca, -sa, sa, ca);
    float blockerSum = 0.0;
    float blockerCount = 0.0;
    float searchRadius = texel * 3.2;
    for (int b = 0; b < 4; b++) {
        vec2 uv = coord.xy + (rot * VOGEL_OFFSETS[b * 3]) * searchRadius;
        float d = texture(ShadowMap, uv).r;
        if (d < coord.z - bias) {
            blockerSum += d;
            blockerCount += 1.0;
        }
    }
    float penumbra = 1.0;
    if (blockerCount > 0.5) {
        float avgBlocker = blockerSum / blockerCount;
        float receiverDist = max(0.0, coord.z - avgBlocker);
        penumbra = clamp(0.85 + receiverDist * 42.0, 0.85, 3.0);
    }
    float radius = texel * 1.45 * penumbra;
    float lit = 0.0;
    for (int i = 0; i < 12; i++) {
        vec2 uv = coord.xy + (rot * VOGEL_OFFSETS[i]) * radius;
        float stored = texture(ShadowMap, uv).r;
        lit += (coord.z - bias <= stored) ? 1.0 : 0.0;
    }
    return lit / 12.0;
}

const vec2 LEAF_FILL_OFFS[4] = vec2[4](
    vec2( 0.125,  0.000),
    vec2(-0.125,  0.000),
    vec2( 0.000,  0.125),
    vec2( 0.000, -0.125)
);

vec4 fetchSpriteRect(uint texId) {
    int id = int(texId);
    if (id <= 0 || id > 16383) {
        return vec4(0.0);
    }
    int row = id >> 7;
    int col = (id & 127) << 1;
    vec4 t0 = texelFetch(SpriteUvTex, ivec2(col, row), 0);
    vec4 t1 = texelFetch(SpriteUvTex, ivec2(col + 1, row), 0);
    float u0 = (t0.r * 65280.0 + t0.g * 255.0) / 65535.0;
    float v0 = (t0.b * 65280.0 + t0.a * 255.0) / 65535.0;
    float du = (t1.r * 65280.0 + t1.g * 255.0) / 65535.0;
    float dv = (t1.b * 65280.0 + t1.a * 255.0) / 65535.0;
    return vec4(u0, v0, du, dv);
}

float evalFaceShade(vec3 n) {
    if (abs(n.y) > 0.5) return n.y > 0.0 ? 1.00 : 0.72;
    if (abs(n.z) > 0.5 && abs(n.x) < 0.2) return 0.94;
    if (abs(n.x) > 0.5 && abs(n.z) < 0.2) return 0.88;
    return 0.96;
}

vec4 sampleBlockAtlas(vec3 localPos, vec3 normal, vec2 quadUv, bool isDiagQuad, bool isFoliage, bool isCutout, uint texSlot, vec4 tintColor, out bool texSampled) {
    texSampled = false;
    uint baseId = texSlot & 0xFFFFu;
    if (baseId == 0u) {
        return tintColor;
    }
    vec4 baseRect = fetchSpriteRect(baseId);
    if (baseRect.z <= 1e-6 || baseRect.w <= 1e-6) {
        return tintColor;
    }
    vec2 contUv;
    vec2 localUv;
    if (isDiagQuad) {
        contUv = vec2(quadUv.x, 1.0 - quadUv.y);
        localUv = clamp(contUv, vec2(0.0), vec2(1.0));
    } else if (abs(normal.y) > 0.5) {
        contUv = localPos.xz;
        localUv = fract(contUv);
    } else if (abs(normal.x) > 0.5) {
        contUv = vec2(normal.x > 0.0 ? -localPos.z : localPos.z, -localPos.y);
        localUv = fract(contUv);
    } else {
        contUv = vec2(normal.z > 0.0 ? localPos.x : -localPos.x, -localPos.y);
        localUv = fract(contUv);
    }
    vec2 ddx = dFdx(contUv);
    vec2 ddy = dFdy(contUv);
    float maxGrad = max(length(ddx), length(ddy));
    if (maxGrad > 0.25) {
        float scale = 0.25 / maxGrad;
        ddx *= scale;
        ddy *= scale;
        maxGrad = 0.25;
    }
    vec2 atlasSize = max(vec2(textureSize(BlockAtlas, 0)), vec2(1.0));
    vec2 spritePx = max(baseRect.zw * atlasSize, vec2(1.0));
    vec2 inset = min(vec2(0.45), max(vec2(0.5) / spritePx, vec2(maxGrad)));
    vec2 clampedUv = clamp(localUv, inset, vec2(1.0) - inset);

    vec2 baseUv = baseRect.xy + clampedUv * baseRect.zw;
    vec4 baseTex = textureGrad(BlockAtlas, baseUv, ddx * baseRect.zw, ddy * baseRect.zw);
    texSampled = true;

    if (isFoliage && !isCutout && baseTex.a < 0.5) {
        vec3 fillSum = vec3(0.0);
        float fillW = 0.0;
        for (int k = 0; k < 4; k++) {
            vec2 nUv = clamp(fract(localUv + LEAF_FILL_OFFS[k]), inset, vec2(1.0) - inset);
            vec4 nt = textureLod(BlockAtlas, baseRect.xy + nUv * baseRect.zw, 0.0);
            if (nt.a >= 0.5) {
                fillSum += nt.rgb;
                fillW += 1.0;
            }
        }
        vec3 leafFill = fillW > 0.5 ? (fillSum / fillW) : vec3(0.45);
        baseTex = vec4(leafFill * 0.42, 1.0);
    }

    uint overId = (texSlot >> 16u) & 0xFFFFu;
    if (overId != 0u) {
        vec4 overRect = fetchSpriteRect(overId);
        float fShade = evalFaceShade(normal);
        if (overRect.z > 1e-6 && overRect.w > 1e-6) {
            vec2 overSpritePx = max(overRect.zw * atlasSize, vec2(1.0));
            vec2 overInset = min(vec2(0.45), max(vec2(0.5) / overSpritePx, vec2(maxGrad)));
            vec2 overClampedUv = clamp(localUv, overInset, vec2(1.0) - overInset);
            vec2 overUv = overRect.xy + overClampedUv * overRect.zw;
            vec4 overTex = textureGrad(BlockAtlas, overUv, ddx * overRect.zw, ddy * overRect.zw);
            vec3 blended = mix(baseTex.rgb * fShade, overTex.rgb * tintColor.rgb, overTex.a);
            return vec4(blended, baseTex.a);
        }
        return vec4(baseTex.rgb * fShade, baseTex.a);
    }
    return vec4(baseTex.rgb * tintColor.rgb, baseTex.a);
}

void main() {
    vec3 normal = normalize(vNormal);
    bool isCutout = vFlags.x > 0.5;
    bool isDiagQuad = abs(normal.x) > 0.2 && abs(normal.z) > 0.2;
    bool isFoliage = abs(vMatParams.y - 1.0) < 0.25;
    bool isSnowIce = abs(vMatParams.y - 3.0) < 0.25;
    bool texSampled = false;
    vec4 sampledColor = sampleBlockAtlas(vLocalPos, normal, vQuadUv, isDiagQuad, isFoliage, isCutout, vTexSlot, vColor, texSampled);
    if (isCutout) {
        if (texSampled) {
            if (sampledColor.a < 0.5) discard;
        } else if (isDiagQuad && (vColor.a < 0.1 || !plantCutoutOpaque(vQuadUv))) {
            discard;
        }
    }
    float emissive = vFlags.w;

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
    float warmFactor = clamp(uAtmosParams.z, 0.0, 1.0);
    float blockGlow = clamp(vBlockLight, 0.0, 1.0);
    if (emissive > 0.5) {
        blockGlow = 1.0;
    }

    float cloudShadow = evalCloudShadow(vWorldPos, sunDir, uAtmosParams.x, nightFactor);
    float shadowDarkening = uSunDirStrength.w * (1.0 - shadowVisibility * cloudShadow);
    shadowDarkening *= 1.0 - 0.72 * blockGlow;
    float directVis = 1.0 - shadowDarkening;

    vec3 albedoLin = srgbToLin(sampledColor.rgb);
    float sunStrength = mix(3.15, 0.52, nightFactor) + warmFactor * 0.38;
    vec3 sunLin = srgbToLin(uSunColor.rgb) * sunStrength;
    vec3 skyHorizLin = srgbToLin(uAmbientColor.rgb) * mix(0.86, 1.20, nightFactor);
    vec3 skyZenithLin = srgbToLin(uSkyZenithExposure.rgb) * mix(0.92, 1.25, nightFactor);
    vec3 shadowTintLin = srgbToLin(uShadowTintGround.rgb);
    vec3 fogLin = srgbToLin(uFogColorDensity.rgb);
    float exposure = max(uSkyZenithExposure.w, 0.5);

    float ao = clamp(vAo, 0.0, 1.0);
    vec3 hemi = evalHemisphere(normal, skyZenithLin, skyHorizLin, uShadowTintGround.w);
    vec3 bounceDir = normalize(vec3(-sunDir.x, 0.35, -sunDir.z));
    float bounceNdl = max(dot(normal, bounceDir), 0.0);
    vec3 giBounce = sunLin * vec3(0.025, 0.024, 0.022) * bounceNdl * (1.0 - nightFactor * 0.90) * ao;
    vec3 ambientTerm = hemi * mix(shadowTintLin, vec3(1.0), 0.24 + 0.76 * directVis) * mix(pow(ao, 1.15), 1.0, 0.05) + giBounce;
    vec3 warmGlow = evalNightGlow(blockGlow, nightFactor);

    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);

    if (vFlags.z > 0.5) {
        float tSec = uAtmosParams.x;
        vec3 viewDir = normalize(-camForward);
        if (normal.y < 0.5) {
            float flow = sin(vWorldPos.y * 2.6 + tSec * 1.8 + sin(vWorldPos.x * 1.3 + vWorldPos.z * 1.3) * 0.55);
            float shimmer = smoothstep(0.35, 0.95, flow * 0.5 + 0.5);
            vec3 sideTint = albedoLin * mix(vec3(0.76, 0.88, 0.96), vec3(0.34, 0.48, 0.72), nightFactor);
            vec3 highlight = mix(sideTint, vec3(0.68, 0.80, 0.90) * mix(1.0, 0.35, nightFactor), 0.35);
            vec3 fallCol = mix(sideTint, highlight, shimmer * 0.14);
            vec3 litFall = fallCol * (sunLin * (ndl * directVis * 0.65) + ambientTerm * mix(0.88, 0.55, nightFactor)) * mix(0.84, 1.0, ao);
            litFall = applyAtmosphericFog(litFall, vWorldPos, sunDir, fogLin, skyHorizLin, sunLin);
            vec3 srgbFall = applySrgbVibrance(toneMapAgX(litFall * exposure), 0.045);
            fragColor = vec4(srgbFall, clamp(0.46 + shimmer * 0.08, 0.42, 0.62));
            return;
        }
        float depth = max(1.0, vMatParams.x * 31.0);
        vec3 wNormal = evalWaterNormal(vWorldPos.xz, tSec, uAtmosParams.w);
        float ndv = max(dot(wNormal, viewDir), 0.0);
        float f0 = mix(0.032, 0.095, nightFactor);
        float fresnel = f0 + (1.0 - f0) * pow(1.0 - ndv, 4.6);
        vec3 shallowCol = mix(albedoLin * vec3(0.88, 1.24, 1.16), vec3(0.14, 0.55, 0.68), 0.35);
        vec3 deepCol = mix(albedoLin * vec3(0.24, 0.46, 0.78), vec3(0.03, 0.10, 0.24), 0.50);
        float depthT = 1.0 - exp(-depth * mix(0.18, 0.32, nightFactor));
        vec3 waterBody = mix(shallowCol, deepCol, depthT) * mix(vec3(1.0), vec3(0.42, 0.58, 0.86), nightFactor);
        float caustic = evalCaustics(vWorldPos.xz, tSec);
        float causticMask = exp(-depth * 0.28) * directVis * (1.0 - nightFactor * 0.92);
        waterBody += sunLin * (caustic * causticMask * 0.16);
        vec3 waterLit = waterBody * (sunLin * (max(dot(wNormal, sunDir), 0.0) * directVis * 0.55) + ambientTerm * mix(0.76, 0.48, nightFactor)) * mix(0.84, 1.0, ao);
        vec3 reflDir = reflect(camForward, wNormal);
        reflDir.y = max(reflDir.y, 0.03);
        vec3 skyRefl = evalProceduralSky(reflDir, sunDir, skyZenithLin, skyHorizLin, fogLin, sunLin, nightFactor, warmFactor, tSec);
        waterLit = mix(waterLit, skyRefl, clamp(fresnel * 0.78, 0.03, 0.80));
        float specSharp = evalGGX(wNormal, viewDir, sunDir, mix(0.060, 0.095, nightFactor));
        float specSheen = evalGGX(wNormal, viewDir, sunDir, 0.24);
        waterLit += sunLin * ((specSharp * mix(1.15, 0.85, nightFactor) + specSheen * mix(0.22, 0.35, nightFactor)) * directVis);
        waterLit += vec3(1.00, 0.74, 0.36) * (warmGlow * mix(0.06, 0.28, nightFactor));
        waterLit = applyAtmosphericFog(waterLit, vWorldPos, sunDir, fogLin, skyHorizLin, sunLin);
        vec3 srgbWater = applySrgbVibrance(toneMapAgX(waterLit * exposure), 0.045);
        float waterAlpha = clamp(0.32 + 0.56 * (1.0 - exp(-depth * 0.28)) + fresnel * 0.25, 0.35, 0.94);
        fragColor = vec4(srgbWater, waterAlpha);
        return;
    }

    float diffTerm = isFoliage ? clamp((rawNdl + 0.32) / 1.32, 0.0, 1.0) : ndl;
    vec3 directTerm = sunLin * (diffTerm * directVis);
    vec3 sssTerm = vec3(0.0);
    if (isFoliage) {
        float backScatter = pow(clamp(dot(camForward, sunDir), 0.0, 1.0), 3.0) * 0.28 + 0.12 * (1.0 - ndl);
        sssTerm = sunLin * (backScatter * directVis * mix(1.0, 0.20, nightFactor));
    }

    vec3 lighting = (directTerm + sssTerm) * mix(0.76, 1.0, ao) + ambientTerm + warmGlow;
    vec3 litLin = albedoLin * lighting;
    if (emissive > 0.5) {
        litLin += vec3(1.00, 0.90, 0.64) * mix(1.25, 3.80, nightFactor);
    }

    if (nightFactor > 0.05) {
        float luma = dot(litLin, vec3(0.2126, 0.7152, 0.0722));
        vec3 lunarCool = vec3(luma * 0.82, luma * 0.96, luma * 1.22);
        float purkinje = nightFactor * 0.22 * (1.0 - smoothstep(0.08, 0.45, blockGlow));
        litLin = mix(litLin, lunarCool, purkinje);
    }

    litLin = applyAtmosphericFog(litLin, vWorldPos, sunDir, fogLin, skyHorizLin, sunLin);
    vec3 srgb = applySrgbVibrance(toneMapAgX(litLin * exposure), 0.045);
    float dither = (interleavedGradientNoise(gl_FragCoord.xy) - 0.5) / 255.0;
    float outAlpha = vFlags.y > 0.5 ? sampledColor.a : 1.0;
    fragColor = vec4(clamp(srgb + vec3(dither), 0.0, 1.0), outAlpha);
}
