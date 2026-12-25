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
        "vec4 uReserved"
    );

    private static final List<String> REQUIRED_NAMES = Arrays.asList(
        "ObliqueFrame",
        "ObliqueDraw",
        "ShadowMap",
        "uViewProj",
        "uLightViewProj",
        "uChunkOrigin"
    );

    @Test
    void glSourcesDeclareMeshFormatAndUniformContract() {
        final String vertex = ObliqueShaderSources.GL_VERTEX;
        final String fragment = ObliqueShaderSources.GL_FRAGMENT;

        assertNotNull(vertex);
        assertNotNull(fragment);
        assertTrue(vertex.startsWith("#version 150 core\n"), "GL vertex must be GLSL 150 core");
        assertTrue(fragment.startsWith("#version 150 core\n"), "GL fragment must be GLSL 150 core");
        assertFalse(
            vertex.contains("layout(location ="),
            "GL 3.2 vertex shader must not use layout(location)"
        );
        assertFalse(
            fragment.contains("layout(location ="),
            "GL 3.2 fragment shader must not use layout(location)"
        );

        assertTrue(vertex.contains("in vec3 Position;"));
        assertTrue(vertex.contains("in uint Packed;"));
        assertTrue(vertex.contains("in vec4 Color;"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("uniform sampler2D ShadowMap;"));
        assertTrue(fragment.contains("out vec4 fragColor;"));

        for (final String name : REQUIRED_NAMES) {
            assertTrue(vertex.contains(name), "GL vertex shader missing " + name);
            assertTrue(fragment.contains(name), "GL fragment shader missing " + name);
        }
    }

    @Test
    void nativeResourcesLoadAndDeclareSameContract() throws IOException {
        final String vertex = readResource(NATIVE_VERTEX_RESOURCE);
        final String fragment = readResource(NATIVE_FRAGMENT_RESOURCE);

        assertTrue(vertex.startsWith("#version 450\n"), "Native vertex must be GLSL 450");
        assertTrue(fragment.startsWith("#version 450\n"), "Native fragment must be GLSL 450");
        // 26.2 uses #moj_import while 26.3+ uses #include; standalone sources work on all three.
        assertFalse(vertex.contains("#moj_import"));
        assertFalse(vertex.contains("#include"));
        assertFalse(fragment.contains("#moj_import"));
        assertFalse(fragment.contains("#include"));

        assertTrue(vertex.contains("layout(location = 0) in vec3 Position;"));
        assertTrue(vertex.contains("layout(location = 1) in uint Packed;"));
        assertTrue(vertex.contains("layout(location = 2) in vec4 Color;"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(vertex.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueFrame {"));
        assertTrue(fragment.contains("layout(std140) uniform ObliqueDraw {"));
        assertTrue(fragment.contains("uniform sampler2D ShadowMap;"));
        assertTrue(fragment.contains("layout(location = 0) out vec4 fragColor;"));

        for (final String name : REQUIRED_NAMES) {
            assertTrue(vertex.contains(name), "Native vertex shader missing " + name);
            assertTrue(fragment.contains(name), "Native fragment shader missing " + name);
        }

        // Vertex outputs and fragment inputs must agree on locations, types and names.
        final Pattern outPattern = Pattern.compile(
            "layout\\(location = (\\d+)\\) out (\\w+) (\\w+);");
        final Pattern inPattern = Pattern.compile(
            "layout\\(location = (\\d+)\\) in (\\w+) (\\w+);");
        final List<String> outputs = collect(outPattern, vertex);
        final List<String> inputs = collect(inPattern, fragment);
        assertEquals(outputs, inputs);
        assertFalse(outputs.isEmpty());
    }

    @Test
    void uniformBlocksMatchStd140Contract() throws IOException {
        final String nativeVertex = readResource(NATIVE_VERTEX_RESOURCE);
        final String nativeFragment = readResource(NATIVE_FRAGMENT_RESOURCE);
        final List<String> sources = Arrays.asList(
            ObliqueShaderSources.GL_VERTEX,
            ObliqueShaderSources.GL_FRAGMENT,
            nativeVertex,
            nativeFragment
        );

        for (final String source : sources) {
            final List<String> frameMembers = blockMembers(source, "ObliqueFrame");
            assertEquals(FRAME_MEMBERS, frameMembers);
            assertEquals(256, std140Size(frameMembers), "ObliqueFrame must be 256 bytes");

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
                vertex.contains(hexMask(MeshVertexFormat.ATTR_DOUBLE_SIDED)),
                "doubleSided bit mismatch"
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
            assertTrue(vertex.contains("vQuadUv"), "vertex shader must output vQuadUv");
            assertEquals(~0x1FFFF, MeshVertexFormat.RESERVED_MASK);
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
        final String nativeFragment = readResource(NATIVE_FRAGMENT_RESOURCE);
        for (final String fragment : Arrays.asList(
            ObliqueShaderSources.GL_FRAGMENT, nativeFragment
        )) {
        assertTrue(fragment.contains("vColor.a < 0.1"), "cutout alpha discard");
            assertTrue(fragment.contains("plantCutoutOpaque(vQuadUv)"), "botanical cutout silhouette discard");
            assertTrue(fragment.contains("smoothstep(0.0, 0.08, edgeDist)"), "shadow frustum edge fade");
            assertTrue(fragment.contains("discard;"));
            assertTrue(fragment.contains("uClipParams.z > 0.5 && uSunDirStrength.w > 0.001"));
            assertTrue(fragment.contains("uClipParams.y"), "shadow map texel size");
            assertTrue(fragment.contains("uSunColor.w"), "shadow bias");
            assertTrue(fragment.contains("texture(ShadowMap"), "shadow map sampling");
            assertTrue(fragment.contains("return lit / 9.0;"), "3x3 PCF");
            assertTrue(fragment.contains("uAmbientColor.w"), "night factor");
            assertTrue(fragment.contains("uGlowFogEnd.rgb"), "warm block light glow");
            assertTrue(fragment.contains("uFogColorDensity.rgb"), "fog color");
            assertTrue(fragment.contains("uFogColorDensity.w"), "fog density");
            assertTrue(fragment.contains("uClipParams.w"), "fog start");
            assertTrue(fragment.contains("uGlowFogEnd.w"), "fog end");
            assertTrue(fragment.contains("uCameraPosPitch.xyz"), "camera position");
            assertTrue(fragment.contains("uCameraPosPitch.w"), "camera pitch");
            assertTrue(
                fragment.contains("vFlags.y > 0.5 ? vColor.a : 1.0"),
                "opaque/cutout fragments must clamp alpha to 1.0"
            );
            assertTrue(
                fragment.contains("dot(vWorldPos - uCameraPosPitch.xyz, camForward)"),
                "fog distance must project along camera forward axis"
            );
        }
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
            "vec4 uReservedHf"
        );
        for (final String frag : Arrays.asList(glFrag, nativeFrag)) {
            assertEquals(FRAME_MEMBERS, blockMembers(frag, "ObliqueFrame"));
            final List<String> hfMembers = blockMembers(frag, "ObliqueHeightfield");
            assertEquals(expectedHfMembers, hfMembers);
            assertEquals(128, std140Size(hfMembers), "ObliqueHeightfield must be 128 bytes");
            assertTrue(frag.contains("uniform sampler2D HeightTex;"));
            assertTrue(frag.contains("uniform sampler2D ColorTex;"));
            assertTrue(frag.contains("gl_FragDepth ="));
            assertTrue(frag.contains("traceHeightfieldShadow("));
            assertTrue(frag.contains("fragColor = vec4(color, 1.0);"));
        }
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
