package cn.net.rms.confluxmap.nativepredict;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link CubiomesContext}'s accessor-level contracts that need no full pipeline: the voronoi
 * sha accessor serves the context's stored sha, and the Java derivation over the seed
 * (cubiomes' {@code getVoronoiSHA}) is the independent reference. Skips where the native
 * library cannot load, like {@link CubiomesNativeTest}.
 */
class CubiomesContextTest {
    /** Same fixed seed the prediction integration tests use. */
    private static final long SEED = 146008555L;

    @BeforeEach
    void requireNativeLibrary() {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
    }

    @Test
    void voronoiShaAccessorMatchesJavaDerivation() throws NoSuchAlgorithmException {
        final CubiomesContext ctx = CubiomesContexts.get(
            McVersions.toCubiomes("1.21.4").orElseThrow(), SEED, PredictionDimensions.OVERWORLD, 0
        );
        assertEquals(
            voronoiSha(SEED), ctx.voronoiSha(),
            "the sha accessor must return the context's stored voronoi sha"
        );
    }

    /**
     * cubiomes' {@code getVoronoiSHA}: SHA-256 over the seed's little-endian
     * bytes, with the first 8 digest bytes read back little-endian.
     */
    private static long voronoiSha(final long seed) throws NoSuchAlgorithmException {
        final byte[] message = new byte[8];
        for (int i = 0; i < 8; i++) {
            message[i] = (byte) (seed >>> (8 * i));
        }
        final byte[] digest = MessageDigest.getInstance("SHA-256").digest(message);
        long sha = 0;
        for (int i = 7; i >= 0; i--) {
            sha = (sha << 8) | (digest[i] & 0xffL);
        }
        return sha;
    }
}
