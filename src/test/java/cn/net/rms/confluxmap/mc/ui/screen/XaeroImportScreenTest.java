package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.Progress;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService.State;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;

class XaeroImportScreenTest {
    private static Map<String, String> translations(final String locale) {
        final String resource = "/assets/confluxmap/lang/" + locale + ".json";
        final InputStream stream = XaeroImportScreenTest.class.getResourceAsStream(resource);
        assertNotNull(stream, "missing language resource " + resource);
        return new Gson().fromJson(
            new InputStreamReader(stream, StandardCharsets.UTF_8),
            new TypeToken<Map<String, String>>() { }.getType()
        );
    }

    private static String render(final Map<String, String> translations, final XaeroImportStatus.Line line) {
        assertNotNull(line);
        final String template = translations.get(line.key());
        assertNotNull(template, "missing translation for " + line.key());
        return String.format(Locale.ROOT, template, line.args());
    }

    @Test
    void statusCopyReportsMergedAndSkippedChunksAcrossAllStates() {
        final Map<String, Map<String, String>> locales = new LinkedHashMap<>();
        locales.put("en_us", translations("en_us"));
        locales.put("zh_cn", translations("zh_cn"));

        assertNull(XaeroImportStatus.line(Progress.idle()));

        final Progress running = new Progress(
            State.RUNNING, DimensionId.OVERWORLD, 4, 2, 10, 3, null
        );
        final Progress repeatDone = new Progress(
            State.DONE, DimensionId.NETHER, 1, 1, 5, 0, null
        );
        final Progress partialDone = new Progress(
            State.DONE, DimensionId.NETHER, 1, 1, 5, 2, null
        );
        final Progress cancelled = new Progress(
            State.CANCELLED, DimensionId.NETHER, 2, 1, 5, 2, null
        );
        final Progress failed = new Progress(
            State.FAILED, DimensionId.NETHER, 1, 0, 1, 0, "disk full"
        );

        assertEquals(
            "minecraft:overworld: region 2/4 · 3 chunks merged, 7 skipped",
            render(locales.get("en_us"), XaeroImportStatus.line(running))
        );
        assertEquals(
            "minecraft:overworld：区域 2/4 · 已并入 3 个区块，跳过 7 个区块",
            render(locales.get("zh_cn"), XaeroImportStatus.line(running))
        );

        assertEquals(
            "Import finished: 0 chunks merged, 5 skipped",
            render(locales.get("en_us"), XaeroImportStatus.line(repeatDone))
        );
        assertEquals(
            "导入完成：已并入 0 个区块，跳过 5 个区块",
            render(locales.get("zh_cn"), XaeroImportStatus.line(repeatDone))
        );
        assertEquals(
            "Import finished: 2 chunks merged, 3 skipped",
            render(locales.get("en_us"), XaeroImportStatus.line(partialDone))
        );

        assertEquals(
            "Import cancelled: 2 chunks merged, 3 skipped before stopping",
            render(locales.get("en_us"), XaeroImportStatus.line(cancelled))
        );
        assertEquals(
            "导入已取消：停止前已并入 2 个区块，跳过 3 个区块",
            render(locales.get("zh_cn"), XaeroImportStatus.line(cancelled))
        );

        assertEquals(
            "Import failed: disk full",
            render(locales.get("en_us"), XaeroImportStatus.line(failed))
        );
        assertEquals(
            "导入失败：disk full",
            render(locales.get("zh_cn"), XaeroImportStatus.line(failed))
        );
    }

    @Test
    void planRowCopyShowsDimensionLayerAndRegionCount() {
        final Map<String, Map<String, String>> locales = new LinkedHashMap<>();
        locales.put("en_us", translations("en_us"));
        locales.put("zh_cn", translations("zh_cn"));
        for (final Map<String, String> locale : locales.values()) {
            final String template = locale.get("confluxmap.screen.map_import.plan");
            final String multiContainerTemplate = locale.get("confluxmap.screen.map_import.plan_container");
            assertNotNull(template, "missing plan row template");
            assertNotNull(multiContainerTemplate, "missing multi-container plan row template");
            assertEquals("minecraft:overworld", locale.get("confluxmap.screen.map_import.dimension")
                .replace("%s:%s", "minecraft:overworld"));
            final String regions = locale.get("confluxmap.screen.map_import.regions").replace("%s", "3");
            assertEquals(
                "minecraft:overworld · Resource World · " + regions,
                String.format(Locale.ROOT, template, "minecraft:overworld", "Resource World", regions)
            );
            assertEquals(
                "Multiplayer_play.example.org · minecraft:overworld · Resource World · " + regions,
                String.format(Locale.ROOT, multiContainerTemplate,
                    "Multiplayer_play.example.org", "minecraft:overworld", "Resource World", regions)
            );
        }
    }

    @Test
    void mergedAndSkippedAlwaysSumToScannedChunks() {
        final Progress progress = new Progress(
            State.RUNNING, DimensionId.OVERWORLD, 8, 3, 42, 17, null
        );
        assertEquals(42, progress.keptChunks() + progress.skippedChunks());
        assertEquals(17, progress.keptChunks());
        assertEquals(25, progress.skippedChunks());
    }
}
