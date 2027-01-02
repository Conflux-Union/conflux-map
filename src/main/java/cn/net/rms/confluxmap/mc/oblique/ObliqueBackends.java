package cn.net.rms.confluxmap.mc.oblique;

import cn.net.rms.confluxmap.ConfluxMapMod;
//#if MC<260200
import cn.net.rms.confluxmap.mc.oblique.gpu.Gl33ObliqueBackend;
//#else
//$$ import cn.net.rms.confluxmap.mc.oblique.gpu.NativeGpuObliqueBackend;
//#endif
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Fault-isolated backend router for ConfluxMap Full Mode (M5).
 *
 * <p>Non-Full-3D requests delegate directly to the CPU backend, preserving the exact existing
 * 2D/Lite Mode path and never probing the GPU factory. The first Full-3D request lazily probes
 * the GPU factory; any {@link Throwable} during probe/init or rendering permanently disables the
 * GPU for the rest of the session, closes the failed backend quietly, logs once, and transparently
 * falls back to the CPU backend on the frame's CPU-2.5D projection.
 */
public final class ObliqueBackends implements ObliqueRenderBackend {
    private final ObliqueRenderBackend cpu;
    private final Supplier<ObliqueRenderBackend> gpuFactory;
    private ObliqueRenderBackend gpu;
    private boolean gpuAttempted;
    private boolean gpuDisabled;
    private String disabledReason = "";
    private FrameStats lastStats;

    public ObliqueBackends(final CpuObliqueBackend cpu) {
        this((ObliqueRenderBackend) Objects.requireNonNull(cpu, "cpu"), ObliqueBackends::createGpuBackend);
    }

    ObliqueBackends(final CpuObliqueBackend cpu, final Supplier<ObliqueRenderBackend> gpuFactory) {
        this((ObliqueRenderBackend) Objects.requireNonNull(cpu, "cpu"), gpuFactory);
    }

    /** Test seam: accepts any CPU-shaped backend so router tests need no GL context. */
    ObliqueBackends(final ObliqueRenderBackend cpu, final Supplier<ObliqueRenderBackend> gpuFactory) {
        this.cpu = Objects.requireNonNull(cpu, "cpu");
        this.gpuFactory = Objects.requireNonNull(gpuFactory, "gpuFactory");
        this.lastStats = cpu.lastStats();
    }

    private static ObliqueRenderBackend createGpuBackend() {
        //#if MC<260200
        return Gl33ObliqueBackend.create();
        //#else
        //$$ return NativeGpuObliqueBackend.create();
        //#endif
    }

    @Override
    public void render(final ObliqueRenderRequest request) {
        if (!request.full3d()) {
            cpu.render(request);
            lastStats = cpu.lastStats();
            return;
        }
        if (!gpuAttempted) {
            gpuAttempted = true;
            try {
                gpu = gpuFactory.get();
                if (gpu == null || !gpu.isOperational()) {
                    disableGpu("probe returned unavailable", null);
                }
            } catch (final Throwable error) {
                if (error instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                disableGpu(describe(error), error);
            }
        }
        if (!gpuDisabled && gpu != null) {
            try {
                gpu.render(request);
                lastStats = gpu.lastStats();
                return;
            } catch (final Throwable error) {
                if (error instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                // Never crash the game on a GPU/GL/pipeline failure: release and permanently use CPU this session.
                disableGpu(describe(error), error);
            }
        }
        cpu.render(request.forCpuFallback());
        lastStats = cpu.lastStats();
    }

    private void disableGpu(final String reason, final Throwable error) {
        gpuDisabled = true;
        disabledReason = reason;
        if (gpu != null) {
            try {
                gpu.close();
            } catch (final Throwable ignored) {
            }
            gpu = null;
        }
        try {
            if (error != null) {
                ConfluxMapMod.LOGGER.warn(
                    "ConfluxMap Full-3D GPU backend disabled ({}); using CPU 2.5D fallback",
                    reason,
                    error
                );
            } else {
                ConfluxMapMod.LOGGER.warn(
                    "ConfluxMap Full-3D GPU backend disabled ({}); using CPU 2.5D fallback", reason
                );
            }
        } catch (final Throwable ignored) {
        }
    }

    private static String describe(final Throwable t) {
        final StringBuilder out = new StringBuilder();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (depth > 0) {
                out.append(" <- ");
            }
            final String message = cur.getMessage();
            out.append(cur.getClass().getSimpleName());
            if (message != null && !message.isEmpty()) {
                out.append(": ").append(message);
            }
            final Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
            depth++;
        }
        return out.toString();
    }

    /** True once the GPU backend failed probing or rendering and the session is pinned to CPU. */
    public boolean isGpuDisabled() {
        return gpuDisabled;
    }

    /** Human-readable failure reason recorded when the GPU backend was disabled; empty otherwise. */
    public String disabledReason() {
        return disabledReason;
    }

    @Override
    public String id() {
        return gpu != null && !gpuDisabled ? gpu.id() : cpu.id();
    }

    @Override
    public boolean isOperational() {
        return true;
    }

    @Override
    public FrameStats lastStats() {
        return lastStats;
    }

    @Override
    public void resetPlanners() {
        cpu.resetPlanners();
        if (gpu != null) {
            try {
                gpu.resetPlanners();
            } catch (final Throwable error) {
                if (error instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                disableGpu(describe(error), error);
            }
        }
    }

    @Override
    public void close() {
        if (gpu != null) {
            try {
                gpu.close();
            } catch (final Throwable ignored) {
            }
            gpu = null;
        }
        // An explicit close (e.g. disabling Full 3D or closing the screen) frees GPU resources
        // cleanly without permanently pinning the router to CPU fallback.
        if (!gpuDisabled) {
            gpuAttempted = false;
        }
    }
}
