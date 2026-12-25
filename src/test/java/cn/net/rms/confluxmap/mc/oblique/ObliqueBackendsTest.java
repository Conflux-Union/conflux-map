package cn.net.rms.confluxmap.mc.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueMeshFeed;
import cn.net.rms.confluxmap.core.oblique.ObliqueShadowMath;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;

/**
 * Router behavior tests for {@link ObliqueBackends}; all routes use pure-Java request/projection
 * data and injected backend doubles, so no GL context or Minecraft client is needed.
 */
final class ObliqueBackendsTest {
    private static final MapProjection CPU_PROJECTION = MapProjection.oblique25d(
        0.0, 64.0, 0.0, CardinalYaw.NORTH, 320.0, 200.0, 0.5
    );
    private static final MapProjection FALLBACK_PROJECTION = MapProjection.oblique25d(
        16.0, 72.0, -16.0, CardinalYaw.EAST, 320.0, 200.0, 0.5
    );
    private static final FreeOrbitProjection FREE_ORBIT = new FreeOrbitProjection(
        FreeOrbitCamera.of(16.0, 72.0, -16.0, 30.0, 45.0, 320.0, 200.0, 0.5)
    );
    private static final ObliqueRenderBackend.FrameStats CPU_STATS =
        new ObliqueRenderBackend.FrameStats(
            DaylightAtmosphere.presetForHour(14), 3, false, 2, 6, 5
        );
    private static final ObliqueRenderBackend.FrameStats GPU_STATS =
        new ObliqueRenderBackend.FrameStats(
            DaylightAtmosphere.presetForHour(6), 1, true, 0, 9, 8
        );

    @Test
    void nonFull3dRequestNeverProbesGpuAndDelegatesToCpuUnchanged() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final AtomicInteger factoryCalls = new AtomicInteger();
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            factoryCalls.incrementAndGet();
            throw new AssertionError("GPU factory must not be probed for non-full-3D frames");
        });
        final ObliqueRenderRequest request = request(false);

        router.render(request);

        assertEquals(0, factoryCalls.get());
        assertEquals(1, cpu.requests.size());
        assertSame(request, cpu.requests.get(0));
        assertEquals("cpu", router.id());
        assertTrue(router.isOperational());
        assertFalse(router.isGpuDisabled());
        assertEquals("", router.disabledReason());
        assertSame(CPU_STATS, router.lastStats());
    }

    @Test
    void requestWithFreeOrbitButNullMeshFeedStaysOnCpuPath() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final AtomicInteger factoryCalls = new AtomicInteger();
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            factoryCalls.incrementAndGet();
            return new RecordingBackend("gl33");
        });
        final ObliqueRenderRequest request = new ObliqueRenderRequest(
            null, CPU_PROJECTION, FREE_ORBIT, FALLBACK_PROJECTION,
            SessionGuard.Session.NONE, null, null, null, null, null, null,
            false, 320, 200, 0xFF101010
        );

        assertFalse(request.full3d());
        router.render(request);

        assertEquals(0, factoryCalls.get());
        assertEquals(1, cpu.requests.size());
        assertSame(request, cpu.requests.get(0));
    }

    @Test
    void factoryFailureDisablesGpuPermanentlyAndFallsBackToCpuProjection() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final AtomicInteger factoryCalls = new AtomicInteger();
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            factoryCalls.incrementAndGet();
            throw new IllegalStateException("no GL context");
        });
        final ObliqueRenderRequest request = request(true);
        assertTrue(request.full3d());

        router.render(request);

        assertEquals(1, factoryCalls.get());
        assertTrue(router.isGpuDisabled());
        assertEquals("IllegalStateException: no GL context", router.disabledReason());
        assertEquals("cpu", router.id());
        assertEquals(1, cpu.requests.size());
        final ObliqueRenderRequest fallback = cpu.requests.get(0);
        assertFalse(fallback.full3d());
        assertNull(fallback.freeOrbit());
        assertNull(fallback.meshFeed());
        assertSame(FALLBACK_PROJECTION, fallback.projection());
        assertSame(FALLBACK_PROJECTION, fallback.cpuFallbackProjection());
        assertEquals(320, fallback.viewportWidth());
        assertEquals(200, fallback.viewportHeight());
        assertEquals(0xFF101010, fallback.backgroundColorArgb());
        assertSame(CPU_STATS, router.lastStats());

        router.render(request(true));
        assertEquals(1, factoryCalls.get(), "factory must stay permanently disabled after one failure");
        assertEquals(2, cpu.requests.size());
    }

    @Test
    void renderFailureClosesGpuQuietlyFallsBackAndLogsDisabledOnce() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final FaultyGpu gpu = new FaultyGpu("gl33", new RuntimeException("pipeline lost"));
        gpu.closeFailure = new IllegalStateException("close failed too");
        final AtomicInteger factoryCalls = new AtomicInteger();
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            factoryCalls.incrementAndGet();
            return gpu;
        });
        final org.apache.logging.log4j.core.Logger logger =
            (org.apache.logging.log4j.core.Logger) LogManager.getLogger("ConfluxMap");
        final List<LogEvent> recordedEvents = new CopyOnWriteArrayList<>();
        final AbstractAppender appender = new AbstractAppender(
            "ObliqueBackendsTestCapture", null, null, true, Property.EMPTY_ARRAY
        ) {
            @Override
            public void append(final LogEvent event) {
                recordedEvents.add(event.toImmutable());
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            router.render(request(true));

            assertEquals(1, factoryCalls.get());
            assertEquals(1, gpu.renderCalls);
            assertEquals(1, gpu.closeCalls);
            assertTrue(router.isGpuDisabled());
            assertEquals("RuntimeException: pipeline lost", router.disabledReason());
            assertEquals("cpu", router.id());
            assertEquals(1, cpu.requests.size());
            assertNull(cpu.requests.get(0).freeOrbit());
            assertSame(FALLBACK_PROJECTION, cpu.requests.get(0).projection());
            assertSame(CPU_STATS, router.lastStats());

            router.render(request(true));

            assertEquals(1, factoryCalls.get());
            assertEquals(1, gpu.renderCalls, "failed GPU must never be called again");
            assertEquals(1, gpu.closeCalls);
            assertEquals(2, cpu.requests.size());

            final long warnings = recordedEvents.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .filter(event -> event.getMessage().getFormattedMessage()
                    .contains("Full-3D GPU backend disabled"))
                .count();
            assertEquals(1, warnings, "GPU disable must be logged exactly once per session");
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }
    }

    @Test
    void nullFactoryBackendDisablesGpuAndFallsBack() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final AtomicInteger factoryCalls = new AtomicInteger();
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            factoryCalls.incrementAndGet();
            return null;
        });

        router.render(request(true));

        assertEquals(1, factoryCalls.get());
        assertTrue(router.isGpuDisabled());
        assertEquals("probe returned unavailable", router.disabledReason());
        assertEquals(1, cpu.requests.size());
        assertNull(cpu.requests.get(0).freeOrbit());

        router.render(request(true));
        assertEquals(1, factoryCalls.get());
        assertEquals(2, cpu.requests.size());
    }

    @Test
    void nonOperationalFactoryBackendIsClosedAndFallsBack() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final RecordingBackend gpu = new RecordingBackend("gl33");
        gpu.operational = false;
        final AtomicInteger factoryCalls = new AtomicInteger();
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            factoryCalls.incrementAndGet();
            return gpu;
        });

        router.render(request(true));

        assertEquals(1, factoryCalls.get());
        assertEquals(0, gpu.renderCalls);
        assertEquals(1, gpu.closeCalls);
        assertTrue(router.isGpuDisabled());
        assertEquals("probe returned unavailable", router.disabledReason());
        assertEquals(1, cpu.requests.size());
        assertSame(FALLBACK_PROJECTION, cpu.requests.get(0).projection());
    }

    @Test
    void operationalGpuConsumesFull3dRequestAndRoutesPlannerResetAndClose() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final RecordingBackend gpu = new RecordingBackend("gl33");
        gpu.stats = GPU_STATS;
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> gpu);
        final ObliqueRenderRequest request = request(true);

        router.render(request);

        assertEquals(0, cpu.requests.size());
        assertEquals(1, gpu.requests.size());
        assertSame(request, gpu.requests.get(0));
        assertEquals("gl33", router.id());
        assertSame(GPU_STATS, router.lastStats());
        assertFalse(router.isGpuDisabled());

        router.resetPlanners();
        assertEquals(1, cpu.resetCalls);
        assertEquals(1, gpu.resetCalls);

        router.close();
        assertEquals(1, gpu.closeCalls);
        assertFalse(router.isGpuDisabled(), "Intentional close must not permanently disable GPU");

        // Re-opening after an intentional close re-probes the GPU backend cleanly.
        router.render(request);
        assertEquals(2, gpu.requests.size());
        assertEquals("gl33", router.id());
    }

    @Test
    void virtualMachineErrorIsRethrownInsteadOfSwallowed() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> {
            throw new OutOfMemoryError("simulated OOM");
        });
        org.junit.jupiter.api.Assertions.assertThrows(
            OutOfMemoryError.class, () -> router.render(request(true))
        );
    }

    @Test
    void resetFailureDisablesGpuAndStillResetsCpu() {
        final RecordingBackend cpu = new RecordingBackend("cpu");
        final FaultyGpu gpu = new FaultyGpu("native-gpu", null);
        gpu.resetFailure = new IllegalStateException("planner reset failed");
        final ObliqueBackends router = new ObliqueBackends(cpu, () -> gpu);
        router.render(request(true));

        router.resetPlanners();

        assertEquals(1, cpu.resetCalls);
        assertEquals(1, gpu.closeCalls);
        assertTrue(router.isGpuDisabled());
        assertEquals("IllegalStateException: planner reset failed", router.disabledReason());

        router.render(request(true));
        assertEquals(1, cpu.requests.size());
    }

    @Test
    void publicCpuConstructorSmokeAndFallbackRequestFactory() {
        final CpuObliqueBackend cpu = new CpuObliqueBackend();
        final ObliqueBackends router = new ObliqueBackends(cpu);
        assertEquals("cpu", cpu.id());
        assertTrue(cpu.isOperational());
        assertTrue(router.isOperational());
        assertEquals("cpu", router.id());
        assertSame(cpu.lastStats(), router.lastStats());
        router.resetPlanners();
        router.close();
        cpu.close();

        final ObliqueRenderRequest request = request(true);
        final ObliqueRenderRequest fallback = request.forCpuFallback();
        assertEquals(request.matrices(), fallback.matrices());
        assertEquals(request.session(), fallback.session());
        assertEquals(request.baseLayer(), fallback.baseLayer());
        assertEquals(request.config(), fallback.config());
        assertEquals(request.obliqueService(), fallback.obliqueService());
        assertEquals(request.textures(), fallback.textures());
        assertEquals(request.shadowPool(), fallback.shadowPool());
        assertEquals(request.updateViewport(), fallback.updateViewport());
        assertEquals(request.viewportWidth(), fallback.viewportWidth());
        assertEquals(request.viewportHeight(), fallback.viewportHeight());
        assertEquals(request.backgroundColorArgb(), fallback.backgroundColorArgb());
        assertFalse(fallback.full3d());
    }

    @Test
    void gpuLodCurveAndShadowFrustumCullingBehaveConsistently() {
        // Default opening zoom and close-in views stay at LOD 0 up to 1.35 bpp at BALANCED quality.
        assertEquals(0, ObliqueRenderBackend.selectGpuObliqueLod(0.5, ConfluxConfig.MapQuality.BALANCED));
        assertEquals(0, ObliqueRenderBackend.selectGpuObliqueLod(1.35, ConfluxConfig.MapQuality.BALANCED));
        assertEquals(1, ObliqueRenderBackend.selectGpuObliqueLod(2.0, ConfluxConfig.MapQuality.BALANCED));
        assertEquals(2, ObliqueRenderBackend.selectGpuObliqueLod(4.0, ConfluxConfig.MapQuality.BALANCED));
        assertEquals(3, ObliqueRenderBackend.selectGpuObliqueLod(8.0, ConfluxConfig.MapQuality.BALANCED));
        assertEquals(4, ObliqueRenderBackend.selectGpuObliqueLod(16.0, ConfluxConfig.MapQuality.BALANCED));
        assertEquals(0, ObliqueRenderBackend.selectGpuObliqueLod(1.8, ConfluxConfig.MapQuality.QUALITY),
            "QUALITY preset retains full ChunkShell detail further out");
        assertEquals(0, ObliqueRenderBackend.selectGpuObliqueLod(2.0, ConfluxConfig.MapQuality.ULTRA_QUALITY),
            "ULTRA_QUALITY preset retains LOD 0 at default 2.0 bpp opening scale");

        final float[] shadowMatrix = ObliqueShadowMath.computeStableSceneShadowMatrix(
            FREE_ORBIT.camera(), -64.0, 320.0, 0.55f, 0.75f, 0.35f, 2048, null
        );
        assertTrue(ObliqueRenderBackend.intersectsClipFrustum(
            shadowMatrix, 16.0, 40.0, -16.0, 32.0, 96.0, 0.0
        ), "Chunk at camera center must intersect shadow frustum");
        assertFalse(ObliqueRenderBackend.intersectsClipFrustum(
            shadowMatrix, 8000.0, 40.0, 8000.0, 8016.0, 96.0, 8016.0
        ), "Far off-frustum chunk must be culled from the shadow pass");
    }

    private static ObliqueRenderRequest request(final boolean full3d) {
        return new ObliqueRenderRequest(
            null,
            CPU_PROJECTION,
            full3d ? FREE_ORBIT : null,
            FALLBACK_PROJECTION,
            SessionGuard.Session.NONE,
            null,
            null,
            null,
            null,
            null,
            full3d ? EMPTY_MESH_FEED : null,
            false,
            320,
            200,
            0xFF101010
        );
    }

    private static final ObliqueMeshFeed EMPTY_MESH_FEED = new ObliqueMeshFeed() {
        @Override
        public void collectVisible(
            final DimensionId dimension,
            final MapLayer.Type layerType,
            final FreeOrbitProjection projection,
            final int lod,
            final int minY,
            final int maxY,
            final long contentEpoch,
            final Consumer<MeshEntry> sink
        ) {}

        @Override
        public void invalidateRegion(
            final DimensionId dimension, final MapLayer.Type layerType, final int regionX, final int regionZ
        ) {}

        @Override
        public void clear() {}
    };

    private static class RecordingBackend implements ObliqueRenderBackend {
        private final String id;
        final List<ObliqueRenderRequest> requests = new ArrayList<>();
        boolean operational = true;
        int renderCalls;
        int resetCalls;
        int closeCalls;
        FrameStats stats = CPU_STATS;

        RecordingBackend(final String id) {
            this.id = id;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public boolean isOperational() {
            return operational;
        }

        @Override
        public FrameStats lastStats() {
            return stats;
        }

        @Override
        public void resetPlanners() {
            resetCalls++;
        }

        @Override
        public void render(final ObliqueRenderRequest request) {
            renderCalls++;
            requests.add(request);
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }

    private static final class FaultyGpu extends RecordingBackend {
        final RuntimeException renderFailure;
        RuntimeException resetFailure;
        RuntimeException closeFailure;

        FaultyGpu(final String id, final RuntimeException renderFailure) {
            super(id);
            this.renderFailure = renderFailure;
        }

        @Override
        public void render(final ObliqueRenderRequest request) {
            renderCalls++;
            if (renderFailure != null) {
                throw renderFailure;
            }
        }

        @Override
        public void resetPlanners() {
            resetCalls++;
            if (resetFailure != null) {
                throw resetFailure;
            }
        }

        @Override
        public void close() {
            closeCalls++;
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }
}
