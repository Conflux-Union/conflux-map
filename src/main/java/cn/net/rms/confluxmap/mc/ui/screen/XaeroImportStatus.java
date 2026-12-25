package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.Progress;

/**
 * Maps an import progress snapshot to its translation key and arguments. Running, completed and
 * cancelled states all report the chunks actually merged ({@code keptChunks}) separately from the
 * scanned-but-skipped remainder, so a repeat import never claims chunks were merged. Kept free of
 * Minecraft types so the copy can be unit-tested directly.
 */
final class XaeroImportStatus {
    record Line(String key, Object[] args) {}

    private XaeroImportStatus() {
    }

    static Line line(final Progress progress) {
        return switch (progress.state()) {
            case IDLE -> null;
            case RUNNING -> new Line(
                "confluxmap.screen.map_import.progress",
                new Object[] {
                    progress.dimension().toString(),
                    progress.processedRegions(),
                    progress.totalRegions(),
                    progress.keptChunks(),
                    progress.skippedChunks()
                }
            );
            case DONE -> new Line(
                "confluxmap.screen.map_import.result",
                new Object[] {progress.keptChunks(), progress.skippedChunks()}
            );
            case CANCELLED -> new Line(
                "confluxmap.screen.map_import.cancelled",
                new Object[] {progress.keptChunks(), progress.skippedChunks()}
            );
            case FAILED -> new Line(
                "confluxmap.screen.map_import.failed",
                new Object[] {progress.message() == null ? "" : progress.message()}
            );
        };
    }
}
