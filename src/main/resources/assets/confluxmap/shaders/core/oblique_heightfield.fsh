#version 450

// Native 26.2-26.4 RenderPearl fragment shader for mid/far GPU Heightfield DDA raymarching.
// Must stay in sync with ObliqueShaderSources.GL_HEIGHTFIELD_FRAGMENT.
// Uniform bind group: ObliqueFrame (binding 0), ObliqueHeightfield (binding 1),
// HeightTex (512x768 packed mip-0 + max-height pyramid mips 1..8), ColorTex (512x512).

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

layout(std140) uniform ObliqueHeightfield {
    mat4 uInvViewProj;
    vec4 uGridOriginStride; // (gridOriginX, gridOriginZ, strideBlocks, gridSize=512)
    vec4 uHeightParams;     // (minY, maxY - minY, depthBias, activeFlag)
    vec4 uNearParams;       // (nearCenterX, nearCenterZ, nearHalfExtent, 0)
    vec4 uReservedHf;
};

uniform sampler2D HeightTex;
uniform sampler2D ColorTex;

layout(location = 0) in vec2 vNdc;

layout(location = 0) out vec4 fragColor;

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
    float h16 = floor(hSample.r * 255.0 + 0.5) * 256.0 + floor(hSample.g * 255.0 + 0.5);
    return minY + h16 * 0.0625;
}

float computeHeightfieldAo(
    ivec2 cell,
    float hitTopY,
    float hitY,
    vec3 hitNormal,
    float minY,
    float stride
) {
    if (hitNormal.y < 0.5) {
        float cliffDrop = max(0.0, hitTopY - hitY);
        return clamp(0.92 - min(cliffDrop / max(stride * 10.0, 4.0), 1.0) * 0.24, 0.65, 1.0);
    }
    float occ = 0.0;
    float normScale = max(stride * 1.5, 1.0);
    ivec2 offsets[4] = ivec2[4](ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1));
    for (int i = 0; i < 4; i++) {
        ivec2 nc = clamp(cell + offsets[i], ivec2(0), ivec2(511));
        vec4 ns = texelFetch(HeightTex, nc, 0);
        int nFlags = int(floor(ns.a * 255.0 + 0.5));
        if ((nFlags & 0x80) != 0) {
            float ny = decodeHeightY(ns, minY);
            float rise = max(0.0, ny - hitTopY);
            occ += clamp(rise / normScale, 0.0, 1.0) * 0.11;
        }
    }
    return clamp(1.0 - occ, 0.56, 1.0);
}

float traceHeightfieldShadow(
    vec3 hitPos,
    vec3 hitNormal,
    vec3 sunDir,
    vec2 gridOrigin,
    float stride,
    float minY,
    float maxY
) {
    if (sunDir.y <= 0.02) {
        return 0.0;
    }
    vec3 sp0 = hitPos + hitNormal * (0.25 * stride) + vec3(0.0, 0.25, 0.0);
    vec2 sg0 = (sp0.xz - gridOrigin) / stride;
    vec2 sdg = sunDir.xz / stride;
    float maxDist = min(192.0 * stride, (maxY + 2.0 - sp0.y) / max(sunDir.y, 0.02));
    if (maxDist <= 0.0) {
        return 1.0;
    }

    float st = 0.0;
    int smip = 0;
    for (int iter = 0; iter < 48; iter++) {
        if (st >= maxDist) {
            return 1.0;
        }
        vec2 sgp = sg0 + sdg * st;
        if (sgp.x < 0.0 || sgp.y < 0.0 || sgp.x >= 512.0 || sgp.y >= 512.0) {
            return 1.0;
        }
        float yRayEntry = sp0.y + sunDir.y * st;
        if (yRayEntry > maxY + 1.0) {
            return 1.0;
        }
        int cellSize = 1 << smip;
        ivec2 cell = ivec2(floor(sgp)) >> smip;
        int mipSize = 512 >> smip;
        if (cell.x < 0 || cell.y < 0 || cell.x >= mipSize || cell.y >= mipSize) {
            return 1.0;
        }

        float tx = 1e20;
        if (abs(sdg.x) > 1e-7) {
            float nextX = (sdg.x > 0.0) ? float((cell.x + 1) * cellSize) : float(cell.x * cellSize);
            tx = (nextX - sg0.x) / sdg.x;
        }
        float tz = 1e20;
        if (abs(sdg.y) > 1e-7) {
            float nextZ = (sdg.y > 0.0) ? float((cell.y + 1) * cellSize) : float(cell.y * cellSize);
            tz = (nextZ - sg0.y) / sdg.y;
        }
        float stExit = min(tx, tz);

        vec4 hSample = fetchHeightCell(cell, smip);
        int flags = int(floor(hSample.a * 255.0 + 0.5));
        bool valid = (flags & 0x80) != 0;
        float topY = decodeHeightY(hSample, minY);

        if (!valid || yRayEntry > topY) {
            if (stExit >= maxDist) {
                return 1.0;
            }
            float axisSpeed = (tx <= tz) ? abs(sdg.x) : abs(sdg.y);
            float dtEps = 2e-4 / max(axisSpeed, 1e-4);
            st = max(stExit + dtEps, st + 1e-3);
            if (smip < 4) {
                smip++;
            }
        } else if (smip > 0) {
            smip--;
        } else {
            return 0.0;
        }
    }
    return 1.0;
}

void main() {
    if (uHeightParams.w < 0.5) {
        discard;
    }

    vec2 gridOrigin = uGridOriginStride.xy;
    float stride = max(uGridOriginStride.z, 1.0);
    float gridSize = uGridOriginStride.w;
    float minY = uHeightParams.x;
    float maxY = minY + max(uHeightParams.y, 1.0);

    // Reconstruct orthographic ray without catastrophic cancellation at large world coordinates.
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
    vec3 boxMax = vec3(gridOrigin.x + gridSize * stride, maxY + 2.0, gridOrigin.y + gridSize * stride);

    float tEnter = 0.0;
    float tExit = rayLen;
    if (abs(d.x) > 1e-7) {
        float t1 = (boxMin.x - p0.x) / d.x;
        float t2 = (boxMax.x - p0.x) / d.x;
        tEnter = max(tEnter, min(t1, t2));
        tExit = min(tExit, max(t1, t2));
    } else if (p0.x < boxMin.x || p0.x >= boxMax.x) {
        discard;
    }
    if (abs(d.y) > 1e-7) {
        float t1 = (boxMin.y - p0.y) / d.y;
        float t2 = (boxMax.y - p0.y) / d.y;
        tEnter = max(tEnter, min(t1, t2));
        tExit = min(tExit, max(t1, t2));
    } else if (p0.y < boxMin.y || p0.y >= boxMax.y) {
        discard;
    }
    if (abs(d.z) > 1e-7) {
        float t1 = (boxMin.z - p0.z) / d.z;
        float t2 = (boxMax.z - p0.z) / d.z;
        tEnter = max(tEnter, min(t1, t2));
        tExit = min(tExit, max(t1, t2));
    } else if (p0.z < boxMin.z || p0.z >= boxMax.z) {
        discard;
    }
    if (tEnter > tExit) {
        discard;
    }

    vec2 g0 = (p0.xz - gridOrigin) / stride;
    vec2 dg = d.xz / stride;
    bool hasNearBox = uNearParams.z > 0.5;
    float nearMinX = uNearParams.x - uNearParams.z;
    float nearMaxX = uNearParams.x + uNearParams.z;
    float nearMinZ = uNearParams.y - uNearParams.z;
    float nearMaxZ = uNearParams.y + uNearParams.z;

    float t = tEnter + 1e-4;
    int mip = 5;
    int lastAxis = -1;
    bool hit = false;
    vec3 hitPos = vec3(0.0);
    vec3 hitNormal = vec3(0.0, 1.0, 0.0);
    ivec2 hitCell = ivec2(0);
    int hitFlags = 0;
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
            tx = (nextX - g0.x) / dg.x;
        }
        float tz = 1e20;
        if (abs(dg.y) > 1e-7) {
            float nextZ = (dg.y > 0.0) ? float((cell.y + 1) * cellSize) : float(cell.y * cellSize);
            tz = (nextZ - g0.y) / dg.y;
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
        int flags = int(floor(hSample.a * 255.0 + 0.5));
        bool valid = !skipNear && ((flags & 0x80) != 0);
        float topY = valid ? decodeHeightY(hSample, minY) : (minY - 10.0);

        if (!valid || yMinInCell > topY) {
            if (tStepEnd >= tExit) {
                break;
            }
            lastAxis = (tx <= tz) ? 0 : 1;
            float axisSpeed = (tx <= tz) ? abs(dg.x) : abs(dg.y);
            float dtEps = 2e-4 / max(axisSpeed, 1e-4);
            t = max(tCellExit + dtEps, t + 1e-3);
            if (mip < 5) {
                mip++;
            }
        } else if (mip > 0) {
            mip--;
        } else {
            if (yAtT >= topY) {
                float tHit = (abs(d.y) > 1e-6) ? clamp((topY - p0.y) / d.y, t, tStepEnd) : t;
                hitPos = p0 + d * tHit;
                hitNormal = vec3(0.0, 1.0, 0.0);
            } else {
                hitPos = p0 + d * t;
                if (lastAxis == 0) {
                    hitNormal = vec3(dg.x > 0.0 ? -1.0 : 1.0, 0.0, 0.0);
                } else if (lastAxis == 1) {
                    hitNormal = vec3(0.0, 0.0, dg.y > 0.0 ? -1.0 : 1.0);
                } else {
                    hitNormal = vec3(0.0, 1.0, 0.0);
                }
            }
            hitCell = cell;
            hitFlags = flags;
            hitTopY = topY;
            hit = true;
            break;
        }
    }

    if (!hit) {
        discard;
    }

    vec3 albedo = texelFetch(ColorTex, clamp(hitCell, ivec2(0), ivec2(511)), 0).rgb;
    vec3 sunVec = uSunDirStrength.xyz;
    float sunLen = length(sunVec);
    vec3 sunDir = sunLen > 1e-5 ? sunVec / sunLen : vec3(0.0, 1.0, 0.0);
    float ndl = max(dot(hitNormal, sunDir), 0.0);

    float shadowVisibility = 1.0;
    if (uClipParams.z > 0.5 && uSunDirStrength.w > 0.001 && ndl > 0.0) {
        shadowVisibility = traceHeightfieldShadow(
            hitPos, hitNormal, sunDir, gridOrigin, stride, minY, maxY
        );
    }

    float nightFactor = clamp(uAmbientColor.w, 0.0, 1.0);
    float blockGlow = float((hitFlags >> 2) & 0xF) / 15.0;
    float shadowDarkening = uSunDirStrength.w * (1.0 - shadowVisibility);
    shadowDarkening *= 1.0 - 0.75 * blockGlow;
    float directVisibility = 1.0 - shadowDarkening;

    float ao = computeHeightfieldAo(hitCell, hitTopY, hitPos.y, hitNormal, minY, stride);
    vec3 direct = uSunColor.rgb * (ndl * directVisibility);
    vec3 ambient = uAmbientColor.rgb;
    vec3 warmGlow = uGlowFogEnd.rgb * (blockGlow * mix(0.35, 1.0, nightFactor));
    vec3 lighting = (direct + ambient) * ao + warmGlow;
    vec3 color = albedo * lighting;

    // Match oblique_terrain.fsh view-forward fog so near meshes and mid/far DDA blend seamlessly.
    vec3 fwdRow = vec3(uViewProj[0][2], uViewProj[1][2], uViewProj[2][2]);
    float fwdLen = length(fwdRow);
    vec3 camForward = fwdLen > 1e-7 ? fwdRow / fwdLen : vec3(0.0, -1.0, 0.0);
    float viewDistance = max(0.0, dot(hitPos - uCameraPosPitch.xyz, camForward));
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

    // Exact depth matching oblique_terrain.vsh across both OpenGL [-1,1] and Vulkan [0,1].
    vec4 clipPos = uViewProj * vec4(hitPos, 1.0);
    float ndcZ = clipPos.z / clipPos.w;
    gl_FragDepth = clamp(ndcZ * 0.5 + 0.5 + uHeightParams.z, 0.0, 1.0);
    fragColor = vec4(color, 1.0);
}
