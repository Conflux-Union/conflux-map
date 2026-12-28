package cn.net.rms.confluxmap.mc.oblique.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.oblique.mesh.MeshVertexFormat;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Verifies the GL 3.2+ (GLSL 150 core) and native 26.2-26.4 oblique terrain shader sources against
 * the M2 vertex format and the shared std140 uniform contract.
 */
class ObliqueShaderSourcesTest {
    private static final String NATIVE_VERTEX_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_terrain.vsh";
    private static final String NATIVE_FRAGMENT_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_terrain.fsh";
    private static final String NATIVE_OPAQUE_FRAGMENT_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_terrain_opaque.fsh";
    private static final String NATIVE_SHADOW_OPAQUE_VERTEX_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_shadow_opaque.vsh";
    private static final String NATIVE_SHADOW_OPAQUE_FRAGMENT_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_shadow_opaque.fsh";
    private static final String NATIVE_SHADOW_CUTOUT_VERTEX_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_shadow_cutout.vsh";
    private static final String NATIVE_SHADOW_CUTOUT_FRAGMENT_RESOURCE =
        "assets/confluxmap/shaders/core/oblique_shadow_cutout.fsh";

    private static final List<String> FRAME_MEMBERS = Arrays.asList(
        "mat4 uViewProj",
        "mat4 uLightViewProj",
        "vec4 uSunDirStrength",
        "vec4 uSunColor",
        "vec4 uAmbientColor",
        "vec4 uFogColorDensity",
        "vec4 uCameraPosPitch",
        "vec4 uClipParams",
        "vec4 uGlowFogEnd",
        "vec4 uAtmosParams",
        "vec4 uSkyZenithExposure",
        "vec4 uShadowTintGround"
    );

    private static final List<String> REQUIRED_NAMES = Arrays.asList(
        "ObliqueFrame",
        "ObliqueDraw",
        "uViewProj",
        "uLightViewProj",
        "uChunkOrigin"
    );

    @Test
    void glSourcesDeclareMeshFormatAndUniformContract() {
        final String vertex = ObliqueShaderSources.GL_VERTEX;
        final String fragment = ObliqueShaderSources.GL_FRAGMENT;
        final String opaqueFragment = ObliqueShaderSources.GL_FRAGMENT_OPAQUE;

        assertNotNull(vertex);
        assertNotNull(fragment);
        assertNotNull(opaqueFragment);
        assertTrue(vertex.startsWith("#version 150 core\n"), "GL vertex must be GLSL 150 core");
        assertTrue(fragment.startsWith("#version 150 core\n"), "GL fragment must be GLSL 150 core");
        assertTrue(opaqueFragment.startsWith("#version 150 core\n"), "GL opaque fragment must be GLSL 150 core");
        assertFalse(vertex.contains("layout(location ="), "GL 3.2 vertex must not use layout(location)");
        assertFalse(fragment.contains("layout(location ="), "GL 3.2 fragment must not use layout(location)");
        assertFalse(opaqueFragment.contains("layout(location ="), "GL 3.2 opaque fragment must not use layout(location)");
        assertFalse(opaqueFragment.contains("discard;"), "Early-Z opaque fragment shader must not discard");

        assertTrue(vertex.contains("in vec3 Position;"));
        assertTrue(vertex.contains("in uint Packed;"));
        assertTrue(vertex.contains("in vec4 Color;"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("uniform sampler2D ShadowMap;"));
        assertTrue(fragment.contains("uniform sampler2D OpaqueColorTex;"));
        assertTrue(fragment.contains("uniform sampler2D OpaqueDepthTex;"));
        assertTrue(fragment.contains("out vec4 fragColor;"));
        assertTrue(opaqueFragment.contains("uniform sampler2D ShadowMap;"));
        assertTrue(opaqueFragment.contains("out vec4 fragColor;"));

        for (final String name : REQUIRED_NAMES) {
            assertTrue(vertex.contains(name), "GL vertex shader missing " + name);
            assertTrue(fragment.contains(name), "GL fragment shader missing " + name);
            assertTrue(opaqueFragment.contains(name), "GL opaque fragment shader missing " + name);
        }
    }

    @Test
    void nativeResourcesLoadAndDeclareSameContract() throws IOException {
        final String vertex = readResource(NATIVE_VERTEX_RESOURCE);
        final String fragment = readResource(NATIVE_FRAGMENT_RESOURCE);
        final String opaqueFragment = readResource(NATIVE_OPAQUE_FRAGMENT_RESOURCE);

        assertTrue(vertex.startsWith("#version 450\n"), "Native vertex must be GLSL 450");
        assertTrue(fragment.startsWith("#version 450\n"), "Native fragment must be GLSL 450");
        assertTrue(opaqueFragment.startsWith("#version 450\n"), "Native opaque fragment must be GLSL 450");
        assertFalse(opaqueFragment.contains("discard;"), "Native Early-Z opaque fragment must not discard");
        // 26.2 uses #moj_import while 26.3+ uses #include; standalone sources work on all three.
        for (final String src : Arrays.asList(vertex, fragment, opaqueFragment)) {
            assertFalse(src.contains("#moj_import"));
            assertFalse(src.contains("#include"));
        }

        assertTrue(vertex.contains("layout(location = 0) in vec3 Position;"));
        assertTrue(vertex.contains("layout(location = 1) in uint Packed;"));
        assertTrue(vertex.contains("layout(location = 2) in vec4 Color;"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("uniform sampler2D ShadowMap;"));
        assertTrue(fragment.contains("layout(location = 0) out vec4 fragColor;"));
        assertTrue(opaqueFragment.contains("uniform sampler2D ShadowMap;"));
        assertTrue(opaqueFragment.contains("layout(location = 0) out vec4 fragColor;"));

        for (final String name : REQUIRED_NAMES) {
            assertTrue(vertex.contains(name), "Native vertex shader missing " + name);
            assertTrue(fragment.contains(name), "Native fragment shader missing " + name);
            assertTrue(opaqueFragment.contains(name), "Native opaque fragment shader missing " + name);
        }

        // Vertex outputs and fragment inputs must agree on locations, types and names.
        final Pattern outPattern = Pattern.compile(
            "layout\\(location = (\\d+)\\) out (\\w+) (\\w+);");
        final Pattern inPattern = Pattern.compile(
            "layout\\(location = (\\d+)\\) in (\\w+) (\\w+);");
        final List<String> outputs = collect(outPattern, vertex);
        final List<String> inputs = collect(inPattern, fragment);
        final List<String> opaqueInputs = collect(inPattern, opaqueFragment);
        assertEquals(outputs, inputs);
        assertEquals(outputs, opaqueInputs);
        assertFalse(outputs.isEmpty());
    }

    @Test
    void minimalShadowShadersDeclareMatchingContracts() throws IOException {
        final String glShOpV = ObliqueShaderSources.GL_SHADOW_OPAQUE_VERTEX;
        final String glShOpF = ObliqueShaderSources.GL_SHADOW_OPAQUE_FRAGMENT;
        final String glShCutV = ObliqueShaderSources.GL_SHADOW_CUTOUT_VERTEX;
        final String glShCutF = ObliqueShaderSources.GL_SHADOW_CUTOUT_FRAGMENT;
        final String natShOpV = readResource(NATIVE_SHADOW_OPAQUE_VERTEX_RESOURCE);
        final String natShOpF = readResource(NATIVE_SHADOW_OPAQUE_FRAGMENT_RESOURCE);
        final String natShCutV = readResource(NATIVE_SHADOW_CUTOUT_VERTEX_RESOURCE);
        final String natShCutF = readResource(NATIVE_SHADOW_CUTOUT_FRAGMENT_RESOURCE);

        for (final String gl : Arrays.asList(glShOpV, glShOpF, glShCutV, glShCutF)) {
            assertTrue(gl.startsWith("#version 150 core\n"));
            assertFalse(gl.contains("layout(location ="));
        }
        for (final String nat : Arrays.asList(natShOpV, natShOpF, natShCutV, natShCutF)) {
            assertTrue(nat.startsWith("#version 450\n"));
            assertFalse(nat.contains("#include"));
            assertFalse(nat.contains("#moj_import"));
        }
        for (final String src : Arrays.asList(glShOpV, glShCutV, natShOpV, natShCutV)) {
            assertEquals(FRAME_MEMBERS, blockMembers(src, "ObliqueFrame"));
            assertEquals(Arrays.asList("vec4 uChunkOrigin"), blockMembers(src, "ObliqueDraw"));
            assertTrue(src.contains("uLightViewProj * vec4(worldPos, 1.0)"));
        }
        assertFalse(glShOpF.contains("discard;"));
        assertFalse(natShOpF.contains("discard;"));
        assertTrue(glShCutF.contains("plantCutoutOpaque(vQuadUv)"));
        assertTrue(natShCutF.contains("plantCutoutOpaque(vQuadUv)"));

        final Pattern outPattern = Pattern.compile("layout\\(location = (\\d+)\\) out (\\w+) (\\w+);");
        final Pattern inPattern = Pattern.compile("layout\\(location = (\\d+)\\) in (\\w+) (\\w+);");
        assertEquals(collect(outPattern, natShCutV), collect(inPattern, natShCutF));
    }

    @Test
    void uniformBlocksMatchStd140Contract() throws IOException {
        final String nativeVertex = readResource(NATIVE_VERTEX_RESOURCE);
        final String nativeFragment = readResource(NATIVE_FRAGMENT_RESOURCE);
        final String nativeOpaqueFragment = readResource(NATIVE_OPAQUE_FRAGMENT_RESOURCE);
        final List<String> sources = Arrays.asList(
            ObliqueShaderSources.GL_VERTEX,
            ObliqueShaderSources.GL_FRAGMENT,
            ObliqueShaderSources.GL_FRAGMENT_OPAQUE,
            nativeVertex,
            nativeFragment,
            nativeOpaqueFragment
        );

        for (final String source : sources) {
            final List<String> frameMembers = blockMembers(source, "ObliqueFrame");
            assertEquals(FRAME_MEMBERS, frameMembers);
            assertEquals(288, std140Size(frameMembers), "ObliqueFrame must be 288 bytes");

            final List<String> drawMembers = blockMembers(source, "ObliqueDraw");
            assertEquals(Arrays.asList("vec4 uChunkOrigin"), drawMembers);
            assertEquals(16, std140Size(drawMembers), "ObliqueDraw must be 16 bytes");
        }
    }

    @Test
    void vertexDecodingMatchesMeshVertexFormat() throws IOException {
        final String nativeVertex = readResource(NATIVE_VERTEX_RESOURCE);
        for (final String vertex : Arrays.asList(ObliqueShaderSources.GL_VERTEX, nativeVertex)) {
            assertTrue(
                vertex.contains("Packed & " + hexMask(MeshVertexFormat.FACE_DIR_MASK)),
                "face direction mask mismatch"
            );
            assertTrue(
                vertex.contains("(Packed >> " + MeshVertexFormat.AO_SHIFT + "u) & "
                    + hexMask(MeshVertexFormat.AO_MASK)),
                "AO shift/mask mismatch"
            );
            assertTrue(
                vertex.contains("(Packed >> " + MeshVertexFormat.BLOCK_LIGHT_SHIFT + "u) & "
                    + hexMask(MeshVertexFormat.BLOCK_LIGHT_MASK)),
                "blockLight shift/mask mismatch"
            );
            assertTrue(
                vertex.contains(hexMask(MeshVertexFormat.ATTR_CUTOUT)),
                "cutout bit mismatch"
            );
            assertTrue(
                vertex.contains(hexMask(MeshVertexFormat.ATTR_TRANSLUCENT)),
                "translucent bit mismatch"
            );
            assertTrue(
                vertex.contains(hexMask(MeshVertexFormat.ATTR_FLUID)),
                "fluid bit mismatch"
            );
            assertTrue(
                vertex.contains(hexMask(MeshVertexFormat.ATTR_EMISSIVE)),
                "emissive bit mismatch"
            );
            assertTrue(
                vertex.contains(hexMask(MeshVertexFormat.QUAD_U_BIT)),
                "cutout quadU bit mismatch"
            );
            assertTrue(
                vertex.contains(hexMask(MeshVertexFormat.QUAD_V_BIT)),
                "cutout quadV bit mismatch"
            );
            assertTrue(
                vertex.contains("(Packed >> " + MeshVertexFormat.WATER_DEPTH_SHIFT + "u) & "
                    + hexMask(MeshVertexFormat.WATER_DEPTH_MASK)),
                "waterDepth shift/mask mismatch"
            );
            assertTrue(
                vertex.contains("(Packed >> " + MeshVertexFormat.MAT_CLASS_SHIFT + "u) & "
                    + hexMask(MeshVertexFormat.MAT_CLASS_MASK)),
                "matClass shift/mask mismatch"
            );
            assertTrue(vertex.contains("vQuadUv"), "vertex shader must output vQuadUv");
            assertTrue(vertex.contains("vMatParams"), "vertex shader must output vMatParams");
            assertEquals(~0x1FFFFFF, MeshVertexFormat.RESERVED_MASK);
            assertTrue(vertex.contains("float(ao) / 3.0"), "AO must map 4 levels");
            assertTrue(
                vertex.contains("float(blockLight) / " + formatFloat(MeshVertexFormat.BLOCK_LIGHT_MASK)),
                "blockLight must be normalized to [0..1]"
            );

            // MeshVertexFormat stores ARGB as a little-endian int, so the 4-byte attribute
            // arrives in memory order (B, G, R, A); the shader must swap red and blue back.
            assertTrue(vertex.contains("Color.bgr"), "color byte order must be BGR -> RGB");
            assertTrue(vertex.contains("Color.a"), "alpha must come from the fourth byte");

            final List<float[]> normals = faceNormals(vertex);
            assertEquals(MeshVertexFormat.FACE_DIR_COUNT, normals.size());
            for (int dir = 0; dir < MeshVertexFormat.FACE_DIR_COUNT; dir++) {
                final float[] normal = normals.get(dir);
                assertEquals(MeshVertexFormat.normalX(dir), normal[0], 1e-6f, "normal X " + dir);
                assertEquals(MeshVertexFormat.normalY(dir), normal[1], 1e-6f, "normal Y " + dir);
                assertEquals(MeshVertexFormat.normalZ(dir), normal[2], 1e-6f, "normal Z " + dir);
            }
        }
    }

    @Test
    void fragmentShadingFeaturesMatchContract() throws IOException {
        final String glFragment = ObliqueShaderSources.GL_FRAGMENT;
        final String glOpaqueFragment = ObliqueShaderSources.GL_FRAGMENT_OPAQUE;
        final String nativeFragment = readResource(NATIVE_FRAGMENT_RESOURCE);
        final String nativeOpaqueFragment = readResource(NATIVE_OPAQUE_FRAGMENT_RESOURCE);

        for (final String fragment : Arrays.asList(glFragment, nativeFragment)) {
            assertTrue(fragment.contains("vColor.a < 0.1"), "cutout alpha discard");
            assertTrue(fragment.contains("plantCutoutOpaque(vQuadUv)"), "botanical cutout silhouette discard");
            assertTrue(fragment.contains("discard;"));
            assertTrue(
                fragment.contains("vFlags.y > 0.5 ? vColor.a : 1.0"),
                "opaque/cutout fragments must clamp alpha to 1.0"
            );
            assertTrue(fragment.contains("evalWaterNormal("), "physical multi-octave water normals");
            assertTrue(fragment.contains("evalCaustics("), "animated underwater caustics");
            assertTrue(fragment.contains("evalGGX("), "GGX water sun/moon specular");
            assertTrue(fragment.contains("evalProceduralSky("), "procedural sky/cloud reflection");
        }
        // GL33 water outputs linear HDR (resolved via post-processing + AgX); native outputs AgX sRGB directly.
        assertTrue(glFragment.contains("fragColor = vec4(waterLit, 1.0);"), "GL33 HDR physical refracted water output");
        assertTrue(glFragment.contains("texture(OpaqueDepthTex"), "GL33 water samples opaque depth for optical depth & SSR");
        assertTrue(glFragment.contains("texture(OpaqueColorTex"), "GL33 water samples opaque color for refraction & SSR");
        assertTrue(nativeFragment.contains("fragColor = vec4(srgbWater, waterAlpha);"), "native water depth+Fresnel alpha");

        for (final String fragment : Arrays.asList(
            glFragment, glOpaqueFragment, nativeFragment, nativeOpaqueFragment
        )) {
            assertTrue(fragment.contains("smoothstep(0.0, 0.08, edgeDist)"), "shadow frustum edge fade");
            assertTrue(fragment.contains("uClipParams.z > 0.5 && uSunDirStrength.w > 0.001"));
            assertTrue(fragment.contains("uClipParams.y"), "shadow map texel size");
            assertTrue(fragment.contains("uSunColor.w"), "shadow bias");
            assertTrue(fragment.contains("texture(ShadowMap"), "shadow map sampling");
            assertTrue(fragment.contains("VOGEL_OFFSETS"), "12-tap PCSS-lite Vogel PCF");
            assertTrue(fragment.contains("evalCloudShadow("), "projected volumetric cloud shadows");
            assertTrue(fragment.contains("evalNightGlow("), "calibrated blackbody night glow");
            assertTrue(fragment.contains("evalHemisphere("), "3-part hemisphere sky + ground bounce");
            assertTrue(fragment.contains("uAmbientColor.w"), "night factor");
            assertTrue(fragment.contains("uFogColorDensity.rgb"), "fog color");
            assertTrue(fragment.contains("uSkyZenithExposure"), "sky zenith & exposure");
            assertTrue(fragment.contains("uShadowTintGround"), "colored sky shadow tint & ground bounce");
        }

        // Single-pass native 26.2-26.4 shaders apply atmospheric fog and AgX tonemapping directly.
        for (final String nativeFrag : Arrays.asList(nativeFragment, nativeOpaqueFragment)) {
            assertTrue(nativeFrag.contains("uFogColorDensity.w"), "native fog density");
            assertTrue(nativeFrag.contains("uClipParams.w"), "native fog start");
            assertTrue(nativeFrag.contains("uGlowFogEnd.w"), "native fog end");
            assertTrue(nativeFrag.contains("uCameraPosPitch.xyz"), "native camera position");
            assertTrue(nativeFrag.contains("uCameraPosPitch.w"), "native camera pitch");
            assertTrue(nativeFrag.contains("applyAtmosphericFog("), "native atmospheric fog + valley mist");
            assertTrue(nativeFrag.contains("toneMapAgX("), "native AgX filmic tonemap");
            assertTrue(
                nativeFrag.contains("dot(worldPos - uCameraPosPitch.xyz, camForward)"),
                "native fog distance must project along camera forward axis"
            );
        }
    }

    @Test
    void glPostProcessingShadersMatchHdrPipelineContract() {
        final String postVert = ObliqueShaderSources.GL_POST_VERTEX;
        final String skyFrag = ObliqueShaderSources.GL_SKY_FRAGMENT;
        final String atmosFrag = ObliqueShaderSources.GL_POST_ATMOS_FRAGMENT;
        final String bloomDown = ObliqueShaderSources.GL_BLOOM_DOWN_FRAGMENT;
        final String bloomUp = ObliqueShaderSources.GL_BLOOM_UP_FRAGMENT;
        final String tonemap = ObliqueShaderSources.GL_TONEMAP_FRAGMENT;

        for (final String src : Arrays.asList(postVert, skyFrag, atmosFrag, bloomDown, bloomUp, tonemap)) {
            assertTrue(src.startsWith("#version 150 core\n"), "Post shader must be GLSL 150 core");
            assertFalse(src.contains("layout(location ="), "GL 3.2 post shader must not use layout(location)");
        }

        final List<String> expectedPostMembers = Arrays.asList(
            "mat4 uInvViewProj",
            "vec4 uPostParams",
            "vec4 uPostExtra"
        );
        for (final String postUboShader : Arrays.asList(skyFrag, atmosFrag)) {
            assertEquals(FRAME_MEMBERS, blockMembers(postUboShader, "ObliqueFrame"));
            final List<String> postMembers = blockMembers(postUboShader, "ObliquePost");
            assertEquals(expectedPostMembers, postMembers);
            assertEquals(ObliqueShaderSources.POST_UBO_BYTES, std140Size(postMembers), "ObliquePost must be 96 bytes");
        }
        assertEquals(FRAME_MEMBERS, blockMembers(tonemap, "ObliqueFrame"));

        assertTrue(skyFrag.contains("evalProceduralSky("), "sky shader evaluates Rayleigh/Mie sky");
        assertTrue(skyFrag.contains("sampleCloudVolume("), "sky shader raymarches 3D volumetric clouds");
        assertTrue(skyFrag.contains("hgPhase("), "sky shader uses Henyey-Greenstein phase function");

        assertTrue(atmosFrag.contains("uniform sampler2D HdrColorTex;"));
        assertTrue(atmosFrag.contains("uniform sampler2D SceneDepthTex;"));
        assertTrue(atmosFrag.contains("uniform sampler2D ShadowMap;"));
        assertTrue(atmosFrag.contains("AO_DIRS"), "post atmos implements 8-tap depth-space SSAO");
        assertTrue(atmosFrag.contains("VOL_STEPS"), "post atmos raymarches volumetric god-rays & valley mist");
        assertTrue(atmosFrag.contains("uFogColorDensity.w"), "post atmos fog density");
        assertTrue(atmosFrag.contains("uClipParams.w"), "post atmos fog start");
        assertTrue(atmosFrag.contains("uGlowFogEnd.w"), "post atmos fog end");
        assertTrue(atmosFrag.contains("uCameraPosPitch.xyz"), "post atmos camera position");
        assertTrue(atmosFrag.contains("uCameraPosPitch.w"), "post atmos camera pitch");
        assertTrue(
            atmosFrag.contains("dot(hitPos - uCameraPosPitch.xyz, rayDir)"),
            "post atmos fog distance must project along view ray"
        );

        assertTrue(bloomDown.contains("uniform sampler2D SrcTex;"));
        assertTrue(bloomDown.contains("uniform vec4 uBloomParams;"));
        assertTrue(bloomDown.contains("karisWeight("), "bloom prefilter uses Karis average");
        assertTrue(bloomDown.contains("softThreshold("), "bloom prefilter uses soft knee threshold");

        assertTrue(bloomUp.contains("uniform sampler2D SrcTex;"));
        assertTrue(bloomUp.contains("uniform vec4 uBloomParams;"));

        assertTrue(tonemap.contains("uniform sampler2D HdrColorTex;"));
        assertTrue(tonemap.contains("uniform sampler2D BloomTex;"));
        assertTrue(tonemap.contains("toneMapAgX("), "final pass applies AgX filmic tonemap");
        assertTrue(tonemap.contains("applySrgbVibrance("), "final pass applies gentle display-space vibrance");
        assertTrue(tonemap.contains("interleavedGradientNoise("), "final pass applies 1/255 IGN dithering");
    }

    @Test
    void heightfieldDdaShadersMatchUniformAndOutputContract() throws IOException {
        final String glVert = ObliqueShaderSources.GL_HEIGHTFIELD_VERTEX;
        final String glFrag = ObliqueShaderSources.GL_HEIGHTFIELD_FRAGMENT;
        final String nativeVert = readResource("assets/confluxmap/shaders/core/oblique_heightfield.vsh");
        final String nativeFrag = readResource("assets/confluxmap/shaders/core/oblique_heightfield.fsh");

        assertTrue(glVert.startsWith("#version 150 core\n"));
        assertTrue(glFrag.startsWith("#version 150 core\n"));
        assertFalse(glVert.contains("layout(location ="));
        assertFalse(glFrag.contains("layout(location ="));

        assertTrue(nativeVert.startsWith("#version 450\n"));
        assertTrue(nativeFrag.startsWith("#version 450\n"));
        assertFalse(nativeVert.contains("#include"));
        assertFalse(nativeVert.contains("#moj_import"));
        assertFalse(nativeFrag.contains("#include"));
        assertFalse(nativeFrag.contains("#moj_import"));

        final Pattern outPattern = Pattern.compile("layout\\(location = (\\d+)\\) out (\\w+) (\\w+);");
        final Pattern inPattern = Pattern.compile("layout\\(location = (\\d+)\\) in (\\w+) (\\w+);");
        assertEquals(collect(outPattern, nativeVert), collect(inPattern, nativeFrag));

        final List<String> expectedHfMembers = Arrays.asList(
            "mat4 uInvViewProj",
            "vec4 uGridOriginStride",
            "vec4 uHeightParams",
            "vec4 uNearParams",
            "vec4 uAtlasBounds"
        );
        for (final String frag : Arrays.asList(glFrag, nativeFrag)) {
            assertEquals(FRAME_MEMBERS, blockMembers(frag, "ObliqueFrame"));
            final List<String> hfMembers = blockMembers(frag, "ObliqueHeightfield");
            assertEquals(expectedHfMembers, hfMembers);
            assertEquals(128, std140Size(hfMembers), "ObliqueHeightfield must be 128 bytes");
            assertTrue(frag.contains("uniform sampler2D HeightTex;"));
            assertTrue(frag.contains("uniform sampler2D ColorTex;"));
            assertTrue(frag.contains("traceHeightfieldShadow("));
            assertTrue(frag.contains("evalCloudShadow("));
            assertTrue(frag.contains("computeSlopeNormal("));
        }
        assertTrue(glFrag.contains("gl_FragDepth ="), "GL33 DDA must write depth for SSAO & volumetric fog");
        assertTrue(glFrag.contains("fragColor = vec4(litLin, 1.0);"), "GL33 DDA must output linear HDR");
        assertTrue(nativeFrag.contains("applyAtmosphericFog("), "native DDA applies atmospheric fog & valley mist");
        assertTrue(nativeFrag.contains("toneMapAgX("), "native DDA applies AgX filmic tonemapping");
        assertTrue(nativeFrag.contains("fragColor = vec4(clamp(srgb + vec3(dither), 0.0, 1.0), 1.0);"));
    }

    private static String readResource(final String path) throws IOException {
        final ClassLoader loader = ObliqueShaderSources.class.getClassLoader();
        try (InputStream stream = loader.getResourceAsStream(path)) {
            assertNotNull(stream, "Missing classpath resource: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String hexMask(final int mask) {
        return "0x" + Integer.toHexString(mask).toUpperCase(Locale.ROOT) + "u";
    }

    private static String formatFloat(final int value) {
        return value + ".0";
    }

    private static List<String> collect(final Pattern pattern, final String source) {
        final Matcher matcher = pattern.matcher(source);
        final List<String> found = new ArrayList<>();
        while (matcher.find()) {
            found.add(matcher.group(1) + ":" + matcher.group(2) + " " + matcher.group(3));
        }
        return found;
    }

    private static List<String> blockMembers(final String source, final String blockName) {
        final Pattern block = Pattern.compile(
            "layout\\(std140\\)\\s+uniform\\s+" + Pattern.quote(blockName) + "\\s*\\{([^}]*)\\};");
        final Matcher matcher = block.matcher(source);
        assertTrue(matcher.find(), "Missing uniform block " + blockName);
        final Pattern member = Pattern.compile("(?:mat4|vec4)\\s+(\\w+)\\s*;");
        final Matcher memberMatcher = member.matcher(matcher.group(1));
        final List<String> members = new ArrayList<>();
        while (memberMatcher.find()) {
            members.add(memberMatcher.group().replace(";", "").replaceAll("\\s+", " ").trim());
        }
        return members;
    }

    private static int std140Size(final List<String> members) {
        int size = 0;
        for (final String member : members) {
            if (member.startsWith("mat4 ")) {
                size += 64;
            } else if (member.startsWith("vec4 ")) {
                size += 16;
            } else {
                throw new AssertionError("Unsupported member type: " + member);
            }
        }
        return size;
    }

    private static List<float[]> faceNormals(final String vertex) {
        final Matcher table = Pattern.compile(
            "FACE_NORMALS\\[10\\]\\s*=\\s*vec3\\[10\\]\\(([^;]*)\\);").matcher(vertex);
        assertTrue(table.find(), "Missing FACE_NORMALS table");
        final Matcher entry = Pattern.compile(
            "vec3\\(\\s*([-+]?\\d*\\.?\\d+)\\s*,\\s*([-+]?\\d*\\.?\\d+)\\s*,\\s*([-+]?\\d*\\.?\\d+)\\s*\\)"
        ).matcher(table.group(1));
        final List<float[]> normals = new ArrayList<>();
        while (entry.find()) {
            normals.add(new float[] {
                Float.parseFloat(entry.group(1)),
                Float.parseFloat(entry.group(2)),
                Float.parseFloat(entry.group(3))
            });
        }
        return normals;
    }
}
