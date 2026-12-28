#version 450

// Native 26.2-26.4 RenderPearl fragment shader for the mid/far GPU Heightfield DDA pass.
// Synced with ObliqueShaderSources.GL_HEIGHTFIELD_FRAGMENT + volumetric valley mist + AgX tonemapping.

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

layout(std140) uniform ObliqueHeightfield {
    mat4 uInvViewProj;
    vec4 uGridOriginStride;
    vec4 uHeightParams;
    vec4 uNearParams;
    vec4 uAtlasBounds;
};

uniform sampler2D HeightTex;
uniform sampler2D ColorTex;

layout(location = 0) in vec2 vNdc;

layout(location = 0) out vec4 fragColor;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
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
    val = pow(val, vec3(1.16));
    float luma = dot(val, vec3(0.2126, 0.7152, 0.0722));
    return clamp(mix(vec3(luma), val, 1.18), 0.0, 1.0);
}

vec3 applySrgbVibrance(vec3 srgb, float amount) {
    float luma = dot(srgb, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(srgb.r, max(srgb.g, srgb.b));
    float minC = min(srgb.r, min(srgb.g, srgb.b));
    float sat = maxC - minC;
    return clamp(mix(vec3(luma), srgb, 1.0 + amount * (1.0 - sat)), 0.0, 1.0);
}

vec3 evalHemisphere(vec3 n, vec3 zenithLin, vec3 horizLin, float groundScale) {
    vec3 groundLin = horizLin * vec3(0.88, 0.80, 0.68) * groundScale;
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
    float curve = pow(g, 1.92);
    vec3 outerAmber = vec3(1.00, 0.48, 0.12);
    vec3 midGold = vec3(1.00, 0.72, 0.28);
    vec3 coreWarm = vec3(1.00, 0.90, 0.60);
    vec3 tempCol = mix(outerAmber, midGold, smoothstep(0.15, 0.65, g));
    tempCol = mix(tempCol, coreWarm, smoothstep(0.65, 1.0, g));
    return tempCol * (curve * mix(0.22, 2.35, nightFactor));
}

vec3 evalProceduralSky(vec3 dir, vec3 sunDir, vec3 zenithLin, vec3 horizLin, vec3 fogLin, vec3 sunLin, float nightFactor, float warmFactor, float timeSec) {
    vec3 d = normalize(dir);
    float up = clamp(d.y, 0.0, 1.0);
    float horizPow = pow(1.0 - up, mix(3.2, 2.2, warmFactor));
    vec3 sky = mix(zenithLin, horizLin, pow(1.0 - up, 1.65));
    sky = mix(sky, fogLin * mix(1.05, 0.62, nightFactor), horizPow * (0.58 + 0.36 * warmFactor));
    float cosSun = max(dot(d, sunDir), 0.0);
    float mieBroad = pow(cosSun, 3.8) * (0.35 + 1.35 * warmFactor);
    float mieTight = pow(cosSun, 32.0) * (0.75 + 1.55 * warmFactor);
    float sunDisk = smoothstep(0.996, 0.999, cosSun) * mix(4.2, 0.95, nightFactor);
    sky += sunLin * ((mieBroad + mieTight) * mix(0.52, 0.16, nightFactor) + sunDisk);
    return sky;
}

vec3 evalWaterNormal(vec2 wp, float tSec, float blocksPerPx) {
    float detailFade = 1.0 - smoothstep(0.6, 3.2, blocksPerPx);
    float broadFade = 1.0 - smoothstep(2.5, 14.0, blocksPerPx);
    float p1 = wp.x * 0.72 + wp.y * 0.43 + tSec * 1.35;
    float p2 = wp.x * -0.58 + wp.y * 0.91 - tSec * 1.12;
    float gx = cos(p1) * 0.72 * 0.056 + cos(p2) * -0.58 * 0.048;
    float gz = cos(p1) * 0.43 * 0.056 + cos(p2) * 0.91 * 0.048;
    if (detailFade > 0.01) {
        float p3 = wp.x * 2.15 - wp.y * 1.35 + tSec * 2.10 + sin(wp.y * 0.7) * 0.6;
        float p4 = wp.x * 1.48 + wp.y * 2.65 - tSec * 1.85 + cos(wp.x * 0.8) * 0.5;
        gx += (cos(p3) * 2.15 * 0.022 + cos(p4) * 1.48 * 0.019) * detailFade;
        gz += (cos(p3) * -1.35 * 0.022 + cos(p4) * 2.65 * 0.019) * detailFade;
    }
    return normalize(vec3(-gx * broadFade, 1.0, -gz * broadFade));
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

vec3 applyAtmosphericFog(vec3 litLin, vec3 worldPos, vec3 sunDir, vec3 fogLin, vec3 sunLin) {
    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);
    float relDist = dot(worldPos - uCameraPosPitch.xyz, camForward);
    float viewDistance = max(0.0, relDist);
    float warmFactor = clamp(uAtmosParams.z, 0.0, 1.0);
    float nightFactor = clamp(uAmbientColor.w, 0.0, 1.0);
    float fogStart = uClipParams.w * mix(1.0, 0.58, warmFactor);
    float fogEnd = max(uGlowFogEnd.w, fogStart + 24.0);
    float fogRange = clamp((viewDistance - fogStart) / (fogEnd - fogStart), 0.0, 1.0);
    float pitch = clamp(uCameraPosPitch.w, -1.5707963, 1.5707963);
    float horizonFacing = 1.0 - smoothstep(0.0, 1.5707963, abs(pitch));
    float baseFog = 1.0 - exp(-fogRange * fogRange * 2.1);
    float valleyHeight = max(0.0, worldPos.y - (uAtmosParams.y - 2.0));
    float distRamp = smoothstep(-28.0, 75.0, relDist);
    float valleyMist = exp(-valleyHeight * 0.056) * (0.04 + 0.48 * warmFactor + 0.16 * nightFactor) * distRamp;
    float fogAmount = clamp((baseFog * uFogColorDensity.w + valleyMist) * mix(0.20, 1.0, horizonFacing), 0.0, 0.90);
    float mie = pow(max(dot(camForward, sunDir), 0.0), 4.0) * (0.22 + 0.65 * warmFactor);
    vec3 fogWithMie = fogLin + sunLin * (mie * (1.0 - nightFactor) * 0.48);
    return mix(litLin, fogWithMie, fogAmount);
}

vec4 fetchHeightCell(ivec2 cell, int mip) {
    if (mip <= 0) {
        ivec2 c = clamp(cell, ivec2(0), ivec2(511));
        return texelFetch(HeightTex, c, 0);
    }
    int ox = 512 - (512 >> (mip - 1));
    int sz = 512 >> mip;
    ivec2 c = clamp(cell, ivec2(0), ivec2(sz - 1));
    return texelFetch(HeightTex, ivec2(ox + c.x, 512 + c.y), 0);
}

float decodeHeightY(vec4 sampleRgba, float minY) {
    float h16 = floor(sampleRgba.r * 255.0 + 0.5) * 256.0 + floor(sampleRgba.g * 255.0 + 0.5);
    return minY + h16 * 0.0625;
}

float sampleValidHeight(ivec2 cell, float fallbackY, float minY) {
    vec4 s = fetchHeightCell(cell, 0);
    return s.a >= 0.5 ? decodeHeightY(s, minY) : fallbackY;
}

vec3 computeSlopeNormal(ivec2 cell, float centerY, float minY, float stride) {
    float hL = sampleValidHeight(cell + ivec2(-1, 0), centerY, minY);
    float hR = sampleValidHeight(cell + ivec2( 1, 0), centerY, minY);
    float hD = sampleValidHeight(cell + ivec2( 0,-1), centerY, minY);
    float hU = sampleValidHeight(cell + ivec2( 0, 1), centerY, minY);
    float dX = clamp(hR - hL, -stride * 2.5, stride * 2.5);
    float dZ = clamp(hU - hD, -stride * 2.5, stride * 2.5);
    return normalize(vec3(-dX, max(2.2 * stride, 1.8), -dZ));
}

float traceHeightfieldShadow(
    vec3 hitPos,
    vec3 hitNormal,
    vec3 sunDir,
    vec2 gridOrigin,
    float stride,
    float invStride,
    float minY,
    float ceilingY
) {
    if (sunDir.y <= 0.02) {
        return 0.0;
    }
    vec3 origin = hitPos + hitNormal * max(0.35, stride * 0.28) + sunDir * max(0.5, stride * 0.45);
    float jitter = interleavedGradientNoise(gl_FragCoord.xy);
    float minVis = 1.0;
    float dist = max(stride * 0.9, 1.0) * (0.65 + 0.7 * jitter);
    float stepSize = max(stride, 1.0);
    for (int i = 0; i < 36; i++) {
        vec3 p = origin + sunDir * dist;
        if (p.y > ceilingY) {
            break;
        }
        vec2 gp = (p.xz - gridOrigin) * invStride;
        if (gp.x < 0.0 || gp.y < 0.0 || gp.x >= 512.0 || gp.y >= 512.0) {
            break;
        }
        int mip = i < 10 ? 0 : (i < 22 ? 1 : 2);
        ivec2 cell = ivec2(floor(gp)) >> mip;
        vec4 s = fetchHeightCell(cell, mip);
        if (s.a >= 0.5) {
            float h = decodeHeightY(s, minY);
            float clearance = p.y - h;
            float penumbra = max(1.0, dist * 0.085);
            minVis = min(minVis, clamp(clearance / penumbra + 0.14, 0.0, 1.0));
            if (minVis <= 0.01) {
                return 0.0;
            }
        }
        dist += stepSize;
        stepSize *= 1.15;
    }
    return smoothstep(0.0, 1.0, minVis);
}

void main() {
    if (uHeightParams.w < 0.5) {
        discard;
    }
    vec3 rayCenter = uInvViewProj[3].xyz
        + uInvViewProj[0].xyz * vNdc.x
        + uInvViewProj[1].xyz * vNdc.y;
    vec3 halfDepthVec = uInvViewProj[2].xyz;
    float halfDepthLen = length(halfDepthVec);
    if (halfDepthLen <= 1e-6) {
        discard;
    }
    vec3 d = halfDepthVec / halfDepthLen;
    vec3 p0 = rayCenter - halfDepthVec;
    float rayLen = 2.0 * halfDepthLen;

    vec2 gridOrigin = uGridOriginStride.xy;
    float stride = max(uGridOriginStride.z, 1.0);
    float invStride = max(uAtlasBounds.y, 1e-6);
    float minY = uHeightParams.x;
    float maxY = minY + max(uHeightParams.y, 1.0);
    float ceilingY = min(maxY, max(minY + 1.0, uAtlasBounds.x + 2.0));

    vec3 boxMin = vec3(gridOrigin.x, minY - 0.5, gridOrigin.y);
    vec3 boxMax = vec3(gridOrigin.x + 512.0 * stride, ceilingY, gridOrigin.y + 512.0 * stride);
    float tEnter = 0.0;
    float tExit = rayLen;
    if (abs(d.x) > 1e-7) {
        float invDx = 1.0 / d.x;
        float t1 = (boxMin.x - p0.x) * invDx;
        float t2 = (boxMax.x - p0.x) * invDx;
        tEnter = max(tEnter, min(t1, t2));
        tExit = min(tExit, max(t1, t2));
    } else if (p0.x < boxMin.x || p0.x >= boxMax.x) {
        discard;
    }
    if (abs(d.y) > 1e-7) {
        float invDy = 1.0 / d.y;
        float t1 = (boxMin.y - p0.y) * invDy;
        float t2 = (boxMax.y - p0.y) * invDy;
        tEnter = max(tEnter, min(t1, t2));
        tExit = min(tExit, max(t1, t2));
    } else if (p0.y < boxMin.y || p0.y >= boxMax.y) {
        discard;
    }
    if (abs(d.z) > 1e-7) {
        float invDz = 1.0 / d.z;
        float t1 = (boxMin.z - p0.z) * invDz;
        float t2 = (boxMax.z - p0.z) * invDz;
        tEnter = max(tEnter, min(t1, t2));
        tExit = min(tExit, max(t1, t2));
    } else if (p0.z < boxMin.z || p0.z >= boxMax.z) {
        discard;
    }
    if (tEnter > tExit) {
        discard;
    }

    vec2 g0 = (p0.xz - gridOrigin) * invStride;
    vec2 dg = d.xz * invStride;
    vec2 invDg = vec2(
        abs(dg.x) > 1e-7 ? 1.0 / dg.x : 1e20,
        abs(dg.y) > 1e-7 ? 1.0 / dg.y : 1e20
    );
    bool hasNearBox = uNearParams.z > 0.5;
    float nearMinX = uNearParams.x - uNearParams.z;
    float nearMaxX = uNearParams.x + uNearParams.z;
    float nearMinZ = uNearParams.y - uNearParams.z;
    float nearMaxZ = uNearParams.y + uNearParams.z;

    float t = tEnter + max(1e-3, tEnter * 1e-5);
    int mip = 6;
    int emptyStreak = 0;
    int entryAxis = -1;
    bool hit = false;
    vec3 hitPos = vec3(0.0);
    vec3 hitNormal = vec3(0.0, 1.0, 0.0);
    ivec2 hitCell = ivec2(0);
    vec4 hitSample = vec4(0.0);
    float hitTopY = minY;

    for (int iter = 0; iter < 160; iter++) {
        if (t > tExit) {
            break;
        }
        vec2 gp = g0 + dg * t;
        float yAtT = p0.y + d.y * t;
        if (yAtT < minY - 0.5) {
            break;
        }
        if (gp.x < 0.0 || gp.y < 0.0 || gp.x >= 512.0 || gp.y >= 512.0) {
            break;
        }
        int cellSize = 1 << mip;
        ivec2 cell = ivec2(floor(gp)) >> mip;
        int mipSize = 512 >> mip;
        if (cell.x < 0 || cell.y < 0 || cell.x >= mipSize || cell.y >= mipSize) {
            break;
        }

        float tx = 1e20;
        if (abs(dg.x) > 1e-7) {
            float nextX = (dg.x > 0.0) ? float((cell.x + 1) * cellSize) : float(cell.x * cellSize);
            tx = (nextX - g0.x) * invDg.x;
        }
        float tz = 1e20;
        if (abs(dg.y) > 1e-7) {
            float nextZ = (dg.y > 0.0) ? float((cell.y + 1) * cellSize) : float(cell.y * cellSize);
            tz = (nextZ - g0.y) * invDg.y;
        }
        float tCellExit = min(tx, tz);
        float tStepEnd = min(tCellExit, tExit);
        float yMinInCell = min(yAtT, p0.y + d.y * tStepEnd);

        bool skipNear = false;
        if (hasNearBox) {
            if (mip > 0) {
                float cMinX = gridOrigin.x + float(cell.x * cellSize) * stride;
                float cMaxX = cMinX + float(cellSize) * stride;
                float cMinZ = gridOrigin.y + float(cell.y * cellSize) * stride;
                float cMaxZ = cMinZ + float(cellSize) * stride;
                skipNear = cMinX >= nearMinX && cMaxX <= nearMaxX
                    && cMinZ >= nearMinZ && cMaxZ <= nearMaxZ;
            } else {
                float cx = gridOrigin.x + (float(cell.x) + 0.5) * stride;
                float cz = gridOrigin.y + (float(cell.y) + 0.5) * stride;
                skipNear = cx >= nearMinX && cx < nearMaxX
                    && cz >= nearMinZ && cz < nearMaxZ;
            }
        }

        vec4 hSample = skipNear ? vec4(0.0) : fetchHeightCell(cell, mip);
        bool valid = !skipNear && (hSample.a >= 0.5);
        float topY = valid ? decodeHeightY(hSample, minY) : (minY - 10.0);

        if (!valid || yMinInCell > topY) {
            if (tStepEnd >= tExit) {
                break;
            }
            entryAxis = (tx <= tz) ? 0 : 1;
            float axisSpeed = (tx <= tz) ? abs(dg.x) : abs(dg.y);
            float dtEps = 2e-4 / max(axisSpeed, 1e-4);
            t = max(tCellExit + dtEps, t + max(1e-3, t * 1e-6));
            emptyStreak++;
            if (emptyStreak >= 2 && mip < 5) {
                mip++;
                emptyStreak = 0;
            }
        } else if (mip > 0) {
            mip--;
            emptyStreak = 0;
        } else {
            if (yAtT >= topY) {
                float tHit = (abs(d.y) > 1e-6) ? clamp((topY - p0.y) / d.y, t, tStepEnd) : t;
                hitPos = p0 + d * tHit;
                hitNormal = vec3(0.0, 1.0, 0.0);
            } else {
                hitPos = p0 + d * t;
                if (entryAxis == 0) {
                    hitNormal = vec3(dg.x > 0.0 ? -1.0 : 1.0, 0.0, 0.0);
                } else if (entryAxis == 1) {
                    hitNormal = vec3(0.0, 0.0, dg.y > 0.0 ? -1.0 : 1.0);
                } else {
                    hitNormal = vec3(0.0, 1.0, 0.0);
                }
            }
            hitCell = cell;
            hitSample = hSample;
            hitTopY = topY;
            hit = true;
            break;
        }
    }

    if (!hit) {
        discard;
    }

    ivec2 clampedCell = clamp(hitCell, ivec2(0), ivec2(511));
    vec4 colorTex = texelFetch(ColorTex, clampedCell, 0);
    int hitFlags = int(floor(hitSample.a * 255.0 + 0.5));
    bool isWater = (hitFlags & 0x40) != 0;
    float blockGlow = float((hitFlags >> 2) & 0xF) / 15.0;
    float nightFactor = clamp(uAmbientColor.w, 0.0, 1.0);
    float warmFactor = clamp(uAtmosParams.z, 0.0, 1.0);
    vec3 sunDir = uSunDirStrength.xyz;

    vec3 shadingNormal = hitNormal;
    if (!isWater && hitNormal.y > 0.5) {
        shadingNormal = computeSlopeNormal(clampedCell, hitTopY, minY, stride);
    }
    float ndl = max(dot(shadingNormal, sunDir), 0.0);

    float shadowVisibility = 1.0;
    if (uClipParams.z > 0.5 && uSunDirStrength.w > 0.001 && ndl > 0.0) {
        shadowVisibility = traceHeightfieldShadow(
            hitPos, hitNormal, sunDir, gridOrigin, stride, invStride, minY, ceilingY
        );
    }
    float cloudShadow = evalCloudShadow(hitPos, sunDir, uAtmosParams.x, nightFactor);
    float shadowDarkening = uSunDirStrength.w * (1.0 - shadowVisibility * cloudShadow);
    shadowDarkening *= 1.0 - 0.72 * blockGlow;
    float directVis = 1.0 - shadowDarkening;

    vec3 albedoLin = srgbToLin(colorTex.rgb);
    float sunStrength = mix(2.90, 0.58, nightFactor) + warmFactor * 0.55;
    vec3 sunLin = srgbToLin(uSunColor.rgb) * sunStrength;
    vec3 skyHorizLin = srgbToLin(uAmbientColor.rgb) * mix(0.76, 1.15, nightFactor);
    vec3 skyZenithLin = srgbToLin(uSkyZenithExposure.rgb) * mix(0.78, 1.15, nightFactor);
    vec3 shadowTintLin = srgbToLin(uShadowTintGround.rgb);
    vec3 fogLin = srgbToLin(uFogColorDensity.rgb);
    float exposure = max(uSkyZenithExposure.w, 0.5);

    vec3 warmGlow = evalNightGlow(blockGlow, nightFactor);
    vec3 litLin;
    if (isWater) {
        float waterDepth = max(1.0, colorTex.a * 31.875);
        float lipAo = clamp(hitSample.b, 0.72, 1.0);
        vec3 wNormal = hitNormal.y > 0.5 ? evalWaterNormal(hitPos.xz, uAtmosParams.x, uAtmosParams.w) : hitNormal;
        vec3 viewDir = normalize(-d);
        float ndv = max(dot(wNormal, viewDir), 0.0);
        float f0 = mix(0.036, 0.085, nightFactor);
        float fresnel = f0 + (1.0 - f0) * pow(1.0 - ndv, 4.4);
        vec3 hemi = evalHemisphere(wNormal, skyZenithLin, skyHorizLin, uShadowTintGround.w);
        vec3 amb = hemi * mix(shadowTintLin, vec3(1.0), 0.34 + 0.66 * directVis);
        vec3 shallowTint = mix(albedoLin * vec3(0.90, 1.24, 1.18), vec3(0.14, 0.54, 0.68), 0.38);
        vec3 deepTint = mix(albedoLin * vec3(0.26, 0.50, 0.82), vec3(0.03, 0.12, 0.28), 0.48);
        float depthT = 1.0 - exp(-waterDepth * 0.18);
        vec3 bodyCol = mix(shallowTint, deepTint, depthT);
        litLin = bodyCol * (sunLin * (max(dot(wNormal, sunDir), 0.0) * directVis * 0.68) + amb * 0.85) * lipAo;
        vec3 reflDir = reflect(d, wNormal);
        reflDir.y = max(reflDir.y, 0.04);
        vec3 skyRefl = evalProceduralSky(reflDir, sunDir, skyZenithLin, skyHorizLin, fogLin, sunLin, nightFactor, warmFactor, uAtmosParams.x);
        float reflW = clamp(fresnel * mix(0.62, 0.92, depthT) + warmFactor * 0.10, 0.06, 0.78);
        litLin = mix(litLin, skyRefl, reflW);
        float specSharp = evalGGX(wNormal, viewDir, sunDir, mix(0.065, 0.078, nightFactor));
        float specSheen = evalGGX(wNormal, viewDir, sunDir, 0.22);
        litLin += sunLin * ((specSharp * 1.65 + specSheen * 0.55) * directVis);
        litLin += vec3(0.95, 0.68, 0.35) * (warmGlow * 0.16);
    } else {
        float ao;
        if (hitNormal.y > 0.5) {
            ao = clamp(colorTex.a, 0.55, 1.0);
        } else {
            float cliffDrop = max(0.0, hitTopY - hitPos.y);
            ao = clamp(0.92 - min(cliffDrop / max(stride * 10.0, 4.0), 1.0) * 0.24, 0.65, 1.0);
        }
        float faceShade = hitNormal.y > 0.5 ? 1.0 : (abs(hitNormal.z) > 0.5 ? 0.94 : 0.88);
        float blockVar = 1.0 + (hash12(vec2(clampedCell)) - 0.5) * 0.06;
        vec3 hemi = evalHemisphere(shadingNormal, skyZenithLin, skyHorizLin, uShadowTintGround.w);
        vec3 bounceDir = normalize(vec3(-sunDir.x, 0.35, -sunDir.z));
        vec3 giBounce = sunLin * vec3(0.08, 0.075, 0.055) * max(dot(shadingNormal, bounceDir), 0.0) * (1.0 - nightFactor * 0.85) * ao;
        vec3 amb = hemi * mix(shadowTintLin, vec3(1.0), 0.34 + 0.66 * directVis) * mix(pow(ao, 1.12), 1.0, 0.06) + giBounce;
        vec3 directTerm = sunLin * (ndl * directVis) * mix(0.74, 1.0, ao);
        litLin = (albedoLin * faceShade * blockVar) * (directTerm + amb + warmGlow);
        if (blockGlow > 0.88) {
            litLin += vec3(1.00, 0.88, 0.56) * mix(0.90, 3.20, nightFactor);
        }
    }

    if (nightFactor > 0.05) {
        float luma = dot(litLin, vec3(0.2126, 0.7152, 0.0722));
        vec3 lunarCool = vec3(luma * 0.82, luma * 0.96, luma * 1.22);
        litLin = mix(litLin, lunarCool, nightFactor * 0.22 * (1.0 - smoothstep(0.08, 0.45, blockGlow)));
    }

    litLin = applyAtmosphericFog(litLin, hitPos, sunDir, fogLin, sunLin);
    vec3 srgb = applySrgbVibrance(toneMapAgX(litLin * exposure), 0.065);
    float dither = (interleavedGradientNoise(gl_FragCoord.xy) - 0.5) / 255.0;
    fragColor = vec4(clamp(srgb + vec3(dither), 0.0, 1.0), 1.0);
}
