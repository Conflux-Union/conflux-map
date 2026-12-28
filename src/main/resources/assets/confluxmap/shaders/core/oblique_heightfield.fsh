#version 450

// Native 26.2-26.4 RenderPearl fragment shader for the mid/far GPU Heightfield DDA pass.
// Must stay in sync with ObliqueShaderSources.GL_HEIGHTFIELD_FRAGMENT.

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

float decodeHeightY(vec4 hSample, float minY) {
    return minY + hSample.r * 4080.0 + hSample.g * 15.9375;
}

vec3 computeSlopeNormal(ivec2 cell, float centerY, float minY, float stride) {
    vec4 sW = texelFetch(HeightTex, clamp(cell + ivec2(-1, 0), ivec2(0), ivec2(511)), 0);
    vec4 sE = texelFetch(HeightTex, clamp(cell + ivec2( 1, 0), ivec2(0), ivec2(511)), 0);
    vec4 sN = texelFetch(HeightTex, clamp(cell + ivec2( 0,-1), ivec2(0), ivec2(511)), 0);
    vec4 sS = texelFetch(HeightTex, clamp(cell + ivec2( 0, 1), ivec2(0), ivec2(511)), 0);
    float hW = (sW.a >= 0.5) ? decodeHeightY(sW, minY) : centerY;
    float hE = (sE.a >= 0.5) ? decodeHeightY(sE, minY) : centerY;
    float hN = (sN.a >= 0.5) ? decodeHeightY(sN, minY) : centerY;
    float hS = (sS.a >= 0.5) ? decodeHeightY(sS, minY) : centerY;
    float span = max(stride * 2.0, 2.0);
    float gx = clamp((hE - hW) / span, -1.6, 1.6);
    float gz = clamp((hS - hN) / span, -1.6, 1.6);
    return normalize(vec3(-gx * 0.58, 1.0, -gz * 0.58));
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
    vec3 sp0 = hitPos + hitNormal * (0.25 * stride) + vec3(0.0, 0.25, 0.0);
    vec2 sg0 = (sp0.xz - gridOrigin) * invStride;
    vec2 sdg = sunDir.xz * invStride;
    vec2 invSdg = vec2(
        abs(sdg.x) > 1e-7 ? 1.0 / sdg.x : 1e20,
        abs(sdg.y) > 1e-7 ? 1.0 / sdg.y : 1e20
    );
    float maxDist = min(192.0 * stride, (ceilingY + 2.0 - sp0.y) / max(sunDir.y, 0.02));
    if (maxDist <= 0.0) {
        return 1.0;
    }

    float st = 0.0;
    int smip = 0;
    int emptyStreak = 0;
    float penumbra = 1.0;
    for (int iter = 0; iter < 48; iter++) {
        if (st >= maxDist) {
            return penumbra;
        }
        vec2 sgp = sg0 + sdg * st;
        if (sgp.x < 0.0 || sgp.y < 0.0 || sgp.x >= 512.0 || sgp.y >= 512.0) {
            return penumbra;
        }
        float yRayEntry = sp0.y + sunDir.y * st;
        if (yRayEntry > ceilingY + 1.0) {
            return penumbra;
        }
        int cellSize = 1 << smip;
        ivec2 cell = ivec2(floor(sgp)) >> smip;
        int mipSize = 512 >> smip;
        if (cell.x < 0 || cell.y < 0 || cell.x >= mipSize || cell.y >= mipSize) {
            return penumbra;
        }

        float tx = 1e20;
        if (abs(sdg.x) > 1e-7) {
            float nextX = (sdg.x > 0.0) ? float((cell.x + 1) * cellSize) : float(cell.x * cellSize);
            tx = (nextX - sg0.x) * invSdg.x;
        }
        float tz = 1e20;
        if (abs(sdg.y) > 1e-7) {
            float nextZ = (sdg.y > 0.0) ? float((cell.y + 1) * cellSize) : float(cell.y * cellSize);
            tz = (nextZ - sg0.y) * invSdg.y;
        }
        float stExit = min(tx, tz);

        vec4 hSample = fetchHeightCell(cell, smip);
        bool valid = hSample.a >= 0.5;
        float topY = decodeHeightY(hSample, minY);

        if (!valid || yRayEntry > topY) {
            if (valid && smip == 0 && st > 0.4 * stride) {
                float clearance = yRayEntry - topY;
                penumbra = min(penumbra, clamp(clearance / max(0.35, 0.085 * st), 0.0, 1.0));
            }
            if (stExit >= maxDist) {
                return penumbra;
            }
            float axisSpeed = (tx <= tz) ? abs(sdg.x) : abs(sdg.y);
            float dtEps = 2e-4 / max(axisSpeed, 1e-4);
            st = max(stExit + dtEps, st + 1e-3);
            emptyStreak++;
            if (emptyStreak >= 2 && smip < 5) {
                smip++;
                emptyStreak = 0;
            }
        } else if (smip > 0) {
            smip--;
            emptyStreak = 0;
        } else {
            return 0.0;
        }
    }
    return penumbra;
}

void main() {
    if (uHeightParams.w < 0.5) {
        discard;
    }

    vec2 gridOrigin = uGridOriginStride.xy;
    float stride = max(uGridOriginStride.z, 1.0);
    float invStride = uAtlasBounds.y > 0.0 ? uAtlasBounds.y : (1.0 / stride);
    float gridSize = uGridOriginStride.w;
    float minY = uHeightParams.x;
    float maxY = minY + max(uHeightParams.y, 1.0);
    float ceilingY = (uAtlasBounds.x > minY) ? min(maxY, uAtlasBounds.x) : maxY;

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

    vec3 boxMin = vec3(gridOrigin.x, minY - 0.5, gridOrigin.y);
    vec3 boxMax = vec3(gridOrigin.x + gridSize * stride, ceilingY + 2.0, gridOrigin.y + gridSize * stride);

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
            if (emptyStreak >= 2 && mip < 6) {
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

    float shadowDarkening = uSunDirStrength.w * (1.0 - shadowVisibility);
    shadowDarkening *= 1.0 - 0.72 * blockGlow;
    float directVis = 1.0 - shadowDarkening;

    vec3 albedoLin = srgbToLin(colorTex.rgb);
    vec3 sunLin = srgbToLin(uSunColor.rgb) * mix(1.52, 0.44, nightFactor);
    vec3 skyHorizLin = srgbToLin(uAmbientColor.rgb);
    vec3 skyZenithLin = srgbToLin(uSkyZenithExposure.rgb);
    vec3 shadowTintLin = srgbToLin(uShadowTintGround.rgb);
    vec3 fogLin = srgbToLin(uFogColorDensity.rgb);
    vec3 glowTintLin = srgbToLin(uGlowFogEnd.rgb);
    float exposure = max(uSkyZenithExposure.w, 0.5);

    vec3 warmGlow = evalNightGlow(blockGlow, nightFactor, glowTintLin);
    vec3 litLin;
    if (isWater) {
        float waterDepth = max(1.0, colorTex.a * 31.875);
        float lipAo = clamp(hitSample.b, 0.65, 1.0);
        float tSec = uAtmosParams.x;
        float rippleFade = 1.0 - smoothstep(2.0, 12.0, uAtmosParams.w);
        float w1 = sin(hitPos.x * 0.42 + hitPos.z * 0.28 + tSec * 1.35);
        float w2 = cos(hitPos.x * 0.31 - hitPos.z * 0.46 - tSec * 1.05);
        vec3 wNormal = normalize(vec3(w1 * 0.028 * rippleFade, 1.0, w2 * 0.028 * rippleFade));
        vec3 viewDir = normalize(-d);
        float fresnel = 0.02 + 0.98 * pow(1.0 - max(dot(wNormal, viewDir), 0.0), 5.0);
        vec3 hemi = evalHemisphere(wNormal, skyZenithLin, skyHorizLin, uShadowTintGround.w);
        vec3 amb = hemi * mix(shadowTintLin, vec3(1.0), 0.36 + 0.64 * directVis);
        litLin = albedoLin * (sunLin * (max(dot(wNormal, sunDir), 0.0) * directVis) + amb) * lipAo;
        vec3 skyRefl = mix(skyHorizLin, skyZenithLin, 0.55);
        float depthReflScale = mix(0.58, 0.78, clamp(waterDepth / 16.0, 0.0, 1.0));
        litLin = mix(litLin, skyRefl * (0.85 + 0.15 * directVis), clamp(fresnel * depthReflScale, 0.04, 0.72));
        vec3 halfVec = normalize(sunDir + viewDir);
        float spec = pow(max(dot(wNormal, halfVec), 0.0), 96.0) * (0.75 + 0.35 * uAtmosParams.z);
        litLin += sunLin * (spec * directVis * mix(1.0, 0.40, nightFactor));
        litLin += warmGlow * 0.65;
    } else {
        float ao;
        if (hitNormal.y > 0.5) {
            ao = clamp(colorTex.a, 0.55, 1.0);
        } else {
            float cliffDrop = max(0.0, hitTopY - hitPos.y);
            ao = clamp(0.92 - min(cliffDrop / max(stride * 10.0, 4.0), 1.0) * 0.24, 0.65, 1.0);
        }
        float faceShade = hitNormal.y > 0.5 ? 1.0 : (abs(hitNormal.z) > 0.5 ? 0.94 : 0.88);
        vec3 hemi = evalHemisphere(shadingNormal, skyZenithLin, skyHorizLin, uShadowTintGround.w);
        vec3 amb = hemi * mix(shadowTintLin, vec3(1.0), 0.36 + 0.64 * directVis) * mix(pow(ao, 1.12), 1.0, 0.06);
        vec3 directTerm = sunLin * (ndl * directVis) * mix(0.75, 1.0, ao);
        litLin = (albedoLin * faceShade) * (directTerm + amb + warmGlow);
    }

    if (nightFactor > 0.05) {
        float luma = dot(litLin, vec3(0.2126, 0.7152, 0.0722));
        vec3 lunarCool = vec3(luma * 0.84, luma * 0.94, luma * 1.18);
        litLin = mix(litLin, lunarCool, nightFactor * 0.24 * (1.0 - blockGlow));
    }

    litLin = applyAtmosphericFog(litLin, hitPos, sunDir, fogLin, sunLin);
    vec3 mapped = applyVibrance(toneMapACESSoft(litLin * exposure), 0.14);
    fragColor = vec4(linToSrgb(mapped), 1.0);
}
