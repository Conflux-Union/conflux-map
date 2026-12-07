import unittest

from tools.gen_config_ref import (
    BLOCKLIST,
    SKIP_TOOLTIPS,
    collect_entries,
    format_values,
    is_entry,
    render_page,
    strip_label,
)


class StripLabelTest(unittest.TestCase):
    def test_strips_trailing_percent_s_suffix(self):
        self.assertEqual(strip_label("Zoom: %s"), "Zoom")

    def test_strips_fullwidth_colon_suffix(self):
        self.assertEqual(strip_label("区块网格：%s"), "区块网格")

    def test_keeps_label_without_suffix(self):
        self.assertEqual(
            strip_label("Photo pan and rotation"), "Photo pan and rotation"
        )

    def test_strips_trailing_percent_s_with_unit(self):
        self.assertEqual(strip_label("Map Update Delay: %s ms"), "Map Update Delay")
        self.assertEqual(strip_label("Live Recapture Interval: %s ticks"), "Live Recapture Interval")
        self.assertEqual(strip_label("地图更新延迟：%s 毫秒", "zh_cn"), "地图更新延迟")
        self.assertEqual(strip_label("动态重采间隔：%s tick", "zh_cn"), "动态重采间隔")

    def test_replaces_inline_percent_s_cleanly(self):
        self.assertEqual(
            strip_label("缩放到 %s 以下时隐藏结构图标", "zh_cn"),
            "缩放到阈值以下时隐藏结构图标",
        )
        self.assertEqual(
            strip_label("Hide below %s zoom", "en_us"),
            "Hide below <value> zoom",
        )


class IsEntryTest(unittest.TestCase):
    def test_plain_entry_is_entry(self):
        self.assertTrue(is_entry("confluxmap.config.map.quality", BLOCKLIST))

    def test_key_outside_config_namespace_is_not_entry(self):
        self.assertFalse(is_entry("confluxmap.prediction.backend.cpu", BLOCKLIST))

    def test_blocklisted_key_is_not_entry(self):
        self.assertFalse(
            is_entry(
                "confluxmap.config.player_marker.disabled_by_resource_pack",
                BLOCKLIST,
            )
        )

    def test_tooltip_key_is_not_entry(self):
        self.assertFalse(
            is_entry("confluxmap.config.map.zoom_limit.tooltip", BLOCKLIST)
        )


class CollectEntriesTest(unittest.TestCase):
    def test_groups_and_sorts_entries_with_tooltips(self):
        lang = {
            "confluxmap.config.map.zebra": "Zebra: %s",
            "confluxmap.config.map.alpha": "Alpha: %s",
            "confluxmap.config.map.alpha.tooltip": "Controls alpha.",
            "confluxmap.config.radar.range": "Radar Range: %s",
            "confluxmap.prediction.backend.cpu": "CPU",
        }
        entries = collect_entries(lang)
        self.assertEqual(sorted(entries), ["map", "radar"])
        self.assertEqual(
            entries["map"],
            [("alpha", "Alpha", "Controls alpha."), ("zebra", "Zebra", "")],
        )
        self.assertEqual(entries["radar"], [("range", "Radar Range", "")])

    def test_skips_blocklisted_and_dynamic_tooltip(self):
        lang = {
            "confluxmap.config.player_marker.disabled_by_resource_pack": "msg",
            "confluxmap.config.map.zoom_limit": "Zoom Limit: %s",
            "confluxmap.config.map.zoom_limit.tooltip": "Original limit: %s",
        }
        entries = collect_entries(lang)
        self.assertEqual(
            entries["map"], [("zoom_limit", "Zoom Limit", "")]
        )

    def test_enum_values_attach_to_parent_entry(self):
        lang = {
            "confluxmap.config.minimap.shape": "Shape: %s",
            "confluxmap.config.shape.circle": "Circle",
            "confluxmap.config.shape.square": "Square",
        }
        entries = collect_entries(lang)
        self.assertEqual(sorted(entries), ["minimap"])
        self.assertNotIn("shape", entries)
        self.assertEqual(
            entries["minimap"], [("shape", "Shape", "Values: Circle, Square.")]
        )

    def test_sub_entries_render_as_entries_with_shared_tooltip(self):
        lang = {
            "confluxmap.config.portals.icon_texture.end": "End Portal Icon",
            "confluxmap.config.portals.icon_texture.tooltip": "Custom texture.",
        }
        entries = collect_entries(lang)
        self.assertEqual(
            entries["portals"],
            [("icon_texture.end", "End Portal Icon", "Custom texture.")],
        )

    def test_chinese_locale_localizes_values_and_includes_auto_backend(self):
        lang = {
            "confluxmap.config.prediction.backend": "预测后端：%s",
            "confluxmap.config.prediction.backend.cpu": "CPU",
            "confluxmap.config.prediction.backend.gpu": "GPU（无显卡时自动回退）",
            "confluxmap.config.minimap.shape": "形状：%s",
            "confluxmap.config.shape.circle": "圆形",
            "confluxmap.config.shape.square": "方形",
        }
        rendered = render_page("zh_cn", lang)
        self.assertIn(
            "可选值：AUTO（默认，实测一次后选用更快的一方）、CPU、GPU（无显卡时自动回退）。",
            rendered,
        )
        self.assertIn("可选值：圆形、方形。", rendered)
        self.assertEqual(format_values(["A", "B"], "en_us"), "Values: A, B.")


if __name__ == "__main__":
    unittest.main()
