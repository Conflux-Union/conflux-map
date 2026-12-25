package cn.net.rms.confluxmap.core.quality;

import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.store.MapWorld;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Guards the core module's one-way layering by inspecting compiled class-file constant pools.
 * Only actual bytecode references count, so unused imports cannot trip the guard.
 */
class ModuleBoundaryGuardTest {
    private static final String CORE = "cn/net/rms/confluxmap/core/";
    private static final String MODEL = CORE + "model/";
    private static final String STORE = CORE + "store/";
    private static final String CACHE = CORE + "cache/";
    private static final String TILE = CORE + "tile/";
    private static final String PREDICT = CORE + "predict/";
    private static final String OBLIQUE = CORE + "oblique/";
    private static final String WAYPOINT = CORE + "waypoint/";
    private static final String ANNOTATION = CORE + "annotation/";
    private static final String EXPORT = CORE + "export/";
    private static final String API = CORE + "api/";
    private static final String XAEROIMPORT = CORE + "xaeroimport/";
    private static final String BACKFILL = CORE + "backfill/";
    private static final String PYRAMID = CORE + "pyramid/";

    @Test
    void coreLayersNeverReferenceHigherLevelPackages() throws IOException {
        final Path root = compiledClassesRoot();
        final List<String> violations = new ArrayList<>();
        int scanned = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (final Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                scanned++;
                final String owner = className(root, file);
                for (final String referenced : referencedClasses(file)) {
                    final String violation = check(owner, referenced);
                    if (violation != null) {
                        violations.add(violation);
                    }
                }
            }
        }
        assertTrue(scanned > 0, () -> "No compiled .class files found under " + root);
        assertTrue(
            violations.isEmpty(),
            () -> "Module boundary violations:\n" + String.join("\n", violations)
        );
    }

    /**
     * The plane-agnostic parts of {@code core.pyramid}: they must not reference any concrete
     * plane package (2D real/predicted tile service, predict, oblique). {@code TileUpdate} is the
     * only {@code core.tile} type the upload boundary carries.
     */
    private static final java.util.Set<String> PYRAMID_BASE = java.util.Set.of(
        "TileNode", "TilePyramid", "TileScheduler", "FramePlanner", "UploadMailbox",
        "TilePlane", "TileUploadBus", "AdmissionPolicy", "TileSource", "DemandRegistry",
        "InputEpochs", "RealAdmission", "PredictedAdmission", "SchedulerCapacity",
        "ViewportRect", "ViewportRegionPrefetch", "DirtyWork"
    );

    private static String check(final String owner, final String referenced) {
        final String target = normalizeClassName(referenced);
        if (isUnder(owner, MODEL) || isUnder(owner, STORE) || isUnder(owner, CACHE)) {
            if (isUnder(target, TILE) || isUnder(target, PREDICT) || isUnder(target, OBLIQUE)
                || isUnder(target, PYRAMID) || isUnder(target, WAYPOINT)
                || isUnder(target, ANNOTATION)
                || isUnder(target, EXPORT) || isUnder(target, API)) {
                return owner + " must not reference " + target;
            }
        }
        if (isUnder(owner, XAEROIMPORT) || isUnder(owner, BACKFILL)) {
            if (isUnder(target, TILE) || isUnder(target, PREDICT)
                || isUnder(target, OBLIQUE)) {
                return owner + " must not reference " + target;
            }
        }
        if (isUnder(owner, PYRAMID) && isPyramidBase(owner)) {
            if (isUnder(target, OBLIQUE) || isUnder(target, PREDICT)) {
                return owner + " must not reference " + target;
            }
            if (isUnder(target, TILE) && !isTileUpdate(target)) {
                return owner + " must not reference concrete tile type " + target;
            }
        }
        if (isUnder(owner, PYRAMID) && isUnder(target, OBLIQUE)) {
            return owner + " must not reference " + target;
        }
        if ((owner.equals(TILE + "TileService") || owner.startsWith(TILE + "TileService$"))
            && isUnder(target, PREDICT)
            && target.startsWith(PREDICT + "PredictionTileService")) {
            return owner + " must not reference sibling plane " + target;
        }
        return null;
    }

    private static boolean isPyramidBase(final String owner) {
        final String relative = owner.substring(PYRAMID.length());
        final int nested = relative.indexOf('$');
        final String simple = nested < 0 ? relative : relative.substring(0, nested);
        return PYRAMID_BASE.contains(simple);
    }

    private static boolean isTileUpdate(final String target) {
        return target.equals(TILE + "TileUpdate") || target.startsWith(TILE + "TileUpdate$");
    }

    private static boolean isUnder(final String internalName, final String packagePrefix) {
        return internalName.startsWith(packagePrefix);
    }

    private static String normalizeClassName(final String name) {
        int start = 0;
        while (start < name.length() && name.charAt(start) == '[') {
            start++;
        }
        if (start > 0 && start < name.length() && name.charAt(start) == 'L'
            && name.endsWith(";")) {
            return name.substring(start + 1, name.length() - 1);
        }
        return start == 0 ? name : name.substring(start);
    }

    private static String className(final Path root, final Path classFile) {
        final String relative = root.relativize(classFile).toString().replace('\\', '/');
        return relative.substring(0, relative.length() - ".class".length());
    }

    private static Path compiledClassesRoot() {
        try {
            return Paths.get(
                MapWorld.class.getProtectionDomain().getCodeSource().getLocation().toURI()
            );
        } catch (final URISyntaxException e) {
            throw new IllegalStateException("Cannot resolve compiled classes root", e);
        }
    }

    private static List<String> referencedClasses(final Path classFile) throws IOException {
        try (InputStream raw = Files.newInputStream(classFile);
             DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
            if (in.readInt() != 0xCAFEBABE) {
                throw new IOException("Not a class file: " + classFile);
            }
            in.readUnsignedShort();
            in.readUnsignedShort();
            final int count = in.readUnsignedShort();
            final String[] utf8 = new String[count];
            final List<Integer> classNameIndices = new ArrayList<>();
            for (int index = 1; index < count; index++) {
                final int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[index] = in.readUTF();
                    case 3, 4 -> in.skipNBytes(4L);
                    case 5, 6 -> {
                        in.skipNBytes(8L);
                        index++;
                    }
                    case 7 -> classNameIndices.add(in.readUnsignedShort());
                    case 8, 16, 19, 20 -> in.skipNBytes(2L);
                    case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4L);
                    case 15 -> in.skipNBytes(3L);
                    default -> throw new IOException(
                        "Unsupported constant pool tag " + tag + " in " + classFile
                    );
                }
            }
            final List<String> names = new ArrayList<>(classNameIndices.size());
            for (final int nameIndex : classNameIndices) {
                final String name = utf8[nameIndex];
                if (name != null) {
                    names.add(name);
                }
            }
            return names;
        }
    }
}
