import hashlib
import unittest
from pathlib import Path

from tools.impact_fingerprint import (
    FingerprintError,
    build_baseline,
    bucket_delta,
    class_file,
    decide,
    digest_entries,
    github_output,
    is_build_input,
    lane_kinds,
    loaded_class_files,
    normalized_build_input,
    normalized_resource,
    read_tree,
    render_summary,
    version_number,
)

VERSION = "1.21.4"


def fingerprint_of(classes=None, resources=None, build="build-a", version=VERSION):
    buckets = {bucket: {f"pkg/{bucket.capitalize()}.class": bucket}
               for bucket in ("main", "gametest", "common", "quality", "api")}
    for bucket, entries in (classes or {}).items():
        buckets[bucket].update(entries)
    files = {bucket: {} for bucket in buckets}
    for bucket, entries in (resources or {}).items():
        files[bucket].update(entries)
    return {"format": 1, "version": version, "build": build, "classes": buckets, "resources": files}


def traced(*class_files):
    """A complete trace for VERSION: every lane loaded exactly these classes."""
    return {VERSION: {
        "gametest": list(class_files),
        "client-gametest": list(class_files),
        "client-waypoint": list(class_files),
    }}


def baseline_of(*documents, loads=None):
    return build_baseline({document["version"]: document for document in documents}, loads or {}, "base-sha")[0]


class ResourceNormalizationTest(unittest.TestCase):
    def test_version_bump_keeps_the_digest(self):
        old = b'{"version": "1.0", "depends": {"fabricloader": "*"}, "custom": {"api": {"version": "1.0"}}}'
        new = '{ "custom" : {"api" : { "version" : "2.0" }}, "depends":{"fabricloader":"*"}, "version":"2.0" }'.encode()
        self.assertEqual(
            digest_entries([("fabric.mod.json", old)], normalized_resource),
            digest_entries([("fabric.mod.json", new)], normalized_resource),
        )

    def test_any_other_change_moves_the_digest(self):
        old = b'{"version": "1.0", "depends": {"fabricloader": ">=0.14"}}'
        new = b'{"version": "2.0", "depends": {"fabricloader": ">=0.15"}}'
        self.assertNotEqual(
            digest_entries([("fabric.mod.json", old)], normalized_resource),
            digest_entries([("fabric.mod.json", new)], normalized_resource),
        )

    def test_unparsable_metadata_is_hashed_as_is(self):
        raw = b"{ not json"
        self.assertEqual(
            digest_entries([("fabric.mod.json", raw)], normalized_resource)["fabric.mod.json"],
            hashlib.sha256(raw).hexdigest(),
        )

    def test_other_resources_are_hashed_verbatim(self):
        raw = b"\x00\x01binary"
        self.assertEqual(digest_entries([("icon.png", raw)], normalized_resource)["icon.png"], hashlib.sha256(raw).hexdigest())


class BuildInputTest(unittest.TestCase):
    def test_only_the_mod_version_line_is_dropped(self):
        data = b"version=1.0\norg.gradle.parallel=true\nminecraft_versions=1.21.4\n"
        self.assertEqual(normalized_build_input("gradle.properties", data), b"org.gradle.parallel=true\nminecraft_versions=1.21.4\n")
        self.assertEqual(normalized_build_input("versions/1.21.4/gradle.properties", data), b"org.gradle.parallel=true\nminecraft_versions=1.21.4\n")

    def test_other_build_inputs_stay_verbatim(self):
        data = b"version=1.0\n"
        self.assertEqual(normalized_build_input("common.gradle", data), data)

    def test_build_inputs_are_gradle_files_and_properties(self):
        for path in ("build.gradle", "common.gradle", "native/native.gradle",
                     "gradle.properties", "versions/1.21.4/gradle.properties",
                     "gradle/wrapper/gradle-wrapper.properties"):
            self.assertTrue(is_build_input(path), path)
        for path in ("docs/index.md", "gradle.properties.bak", "tools/test_gen_config_ref.py"):
            self.assertFalse(is_build_input(path), path)


class ClassLoadLogTest(unittest.TestCase):
    def test_class_names_map_to_files(self):
        self.assertEqual(class_file("cn.net.rms.confluxmap.core.Foo"), "cn/net/rms/confluxmap/core/Foo.class")
        self.assertEqual(class_file("cn.net.rms.confluxmap.core.Foo$Bar"), "cn/net/rms/confluxmap/core/Foo$Bar.class")
        self.assertEqual(class_file("cn.net.rms.confluxmap.core.Foo$$Lambda$12/0x00001234"), "cn/net/rms/confluxmap/core/Foo$$Lambda$12.class")

    def test_log_keeps_only_fingerprinted_classes(self):
        log = "\n".join([
            "[0.013s][info][class,load] java.lang.Object source: shared objects file",
            "[1.2s][info][class,load] cn.net.rms.confluxmap.core.Foo source: file:/x/",
            "[1.3s][info][class,load] cn.net.rms.confluxmap.core.Foo$1 source: file:/x/",
            "[1.4s][info][class,load] cn.net.rms.confluxmap.core.Gone$$Lambda$2/0x1 source: cn.net.rms.confluxmap.core.Gone",
            "some unrelated log line",
        ])
        known = {"cn/net/rms/confluxmap/core/Foo.class", "cn/net/rms/confluxmap/core/Foo$1.class",
                 "cn/net/rms/confluxmap/core/Untouched.class"}
        self.assertEqual(loaded_class_files(log, known),
                         {"cn/net/rms/confluxmap/core/Foo.class", "cn/net/rms/confluxmap/core/Foo$1.class"})


class LaneKindsTest(unittest.TestCase):
    def test_version_numbers_match_common_gradle(self):
        self.assertEqual(version_number("1.17.1"), 11701)
        self.assertEqual(version_number("1.21.4"), 12104)
        self.assertEqual(version_number("26.1.2"), 260102)

    def test_smoke_processes_per_version(self):
        self.assertEqual(lane_kinds("smoke", "1.17.1"), ("server", "client-legacy"))
        self.assertEqual(lane_kinds("smoke", "1.18.2"), ("server", "client-smoke"))
        self.assertEqual(lane_kinds("smoke", "1.21.3"), ("server", "client-smoke"))
        self.assertEqual(lane_kinds("smoke", "1.21.4"), ("client-gametest", "client-waypoint"))
        self.assertEqual(lane_kinds("smoke", "26.1.2"), ("client-gametest",))
        self.assertEqual(lane_kinds("smoke", "26.4.1"), ("client-gametest", "client-waypoint"))

    def test_gametest_server_runs_everywhere(self):
        self.assertEqual(lane_kinds("gametest", "1.17.1"), ("gametest",))
        self.assertEqual(lane_kinds("gametest", "26.4.1"), ("gametest",))


class BucketDeltaTest(unittest.TestCase):
    def test_added_removed_and_changed_are_sorted(self):
        added, removed, changed = bucket_delta(
            {"b": "1", "c": "2", "d": "3"}, {"a": "0", "c": "1", "d": "3"})
        self.assertEqual((added, removed, changed), (["b"], ["a"], ["c"]))


class DecideTest(unittest.TestCase):
    def test_runs_without_a_baseline(self):
        document = fingerprint_of()
        self.assertEqual(decide(document, None, "smoke")["reason"], "no-baseline")
        self.assertEqual(decide(document, None, "gametest")["skip"], False)

    def test_runs_when_the_fingerprint_failed(self):
        baseline = baseline_of(fingerprint_of())
        for broken in (None, {}, {"format": 1, "version": VERSION}):
            self.assertEqual(decide(broken, baseline, "smoke")["reason"], "fingerprint-unavailable")

    def test_runs_when_a_bucket_is_missing(self):
        baseline = baseline_of(fingerprint_of())
        head = fingerprint_of(classes={"common": {"pkg/Common.class": "changed"}})
        del head["classes"]["common"]
        self.assertEqual(decide(head, baseline, "smoke")["reason"], "fingerprint-unavailable")
        with self.assertRaises(FingerprintError):
            baseline_of(head)

    def test_runs_on_a_format_mismatch(self):
        baseline = baseline_of(fingerprint_of())
        baseline["format"] = 2
        self.assertEqual(decide(fingerprint_of(), baseline, "smoke")["reason"], "baseline-format")

    def test_runs_for_a_version_the_baseline_does_not_know(self):
        baseline = baseline_of(fingerprint_of())
        self.assertEqual(decide(fingerprint_of(version="26.5"), baseline, "smoke")["reason"], "no-baseline")

    def test_runs_when_a_build_input_changed(self):
        baseline = baseline_of(fingerprint_of(build="old"))
        result = decide(fingerprint_of(build="new"), baseline, "smoke")
        self.assertEqual((result["skip"], result["reason"]), (False, "build-inputs-changed"))

    def test_runs_when_a_shared_resource_changed(self):
        baseline = baseline_of(fingerprint_of())
        changed = fingerprint_of(resources={"common": {"mappings.json": "moved"}})
        self.assertEqual(decide(changed, baseline, "gametest")["reason"], "resources-changed")

    def test_runs_when_a_version_resource_changed(self):
        baseline = baseline_of(fingerprint_of(resources={"main": {"assets/icon.png": "a"}}))
        changed = fingerprint_of(resources={"main": {"assets/icon.png": "b"}})
        self.assertEqual(decide(changed, baseline, "gametest")["reason"], "resources-changed")

    def test_runs_when_a_class_was_added_or_removed(self):
        baseline = baseline_of(fingerprint_of(), loads=traced("pkg/Main.class"))
        added = fingerprint_of(classes={"main": {"pkg/New.class": "new"}})
        removed = fingerprint_of()
        removed["classes"]["quality"] = {}
        self.assertEqual(decide(added, baseline, "smoke")["reason"], "classes-added-or-removed")
        self.assertEqual(decide(removed, baseline, "smoke")["reason"], "classes-added-or-removed")

    def test_skips_a_byte_identical_build_without_a_trace(self):
        baseline = baseline_of(fingerprint_of())
        for lane in ("smoke", "gametest"):
            self.assertEqual(decide(fingerprint_of(), baseline, lane), {"skip": True, "reason": "unchanged", "changed": 0, "loaded_changed": 0})

    def test_runs_when_a_changed_class_is_loaded_by_the_lane(self):
        baseline = baseline_of(fingerprint_of(), loads=traced("pkg/Common.class"))
        changed = fingerprint_of(classes={"common": {"pkg/Common.class": "changed"}})
        result = decide(changed, baseline, "smoke")
        self.assertEqual((result["skip"], result["reason"], result["loaded_changed"]), (False, "changed-classes-loaded", 1))

    def test_skips_when_no_changed_class_is_loaded_by_the_lane(self):
        baseline = baseline_of(fingerprint_of(), loads=traced("pkg/Common.class"))
        changed = fingerprint_of(classes={"main": {"pkg/Main.class": "changed"}, "quality": {"pkg/Quality.class": "changed"}})
        result = decide(changed, baseline, "smoke")
        self.assertEqual((result["skip"], result["reason"], result["changed"]), (True, "changed-classes-unloaded", 2))

    def test_lanes_judge_the_same_change_independently(self):
        loads = {VERSION: {"gametest": ["pkg/Gametest.class"], "client-gametest": [], "client-waypoint": []}}
        baseline = baseline_of(fingerprint_of(), loads=loads)
        changed = fingerprint_of(classes={"gametest": {"pkg/Gametest.class": "changed"}})
        self.assertEqual(decide(changed, baseline, "gametest")["skip"], False)
        self.assertEqual(decide(changed, baseline, "smoke")["skip"], True)

    def test_runs_when_the_lane_has_no_trace(self):
        loads = {VERSION: {"gametest": ["pkg/Gametest.class"]}}
        baseline, warnings = build_baseline({VERSION: fingerprint_of()}, loads, "base-sha")
        changed = fingerprint_of(classes={"main": {"pkg/Main.class": "changed"}})
        result = decide(changed, baseline, "smoke")
        self.assertEqual((result["skip"], result["reason"]), (False, "load-set-missing"))
        self.assertEqual(decide(changed, baseline, "gametest")["skip"], True)
        self.assertTrue(any("smoke lane has no complete class-load trace" in warning for warning in warnings))


class BaselineTest(unittest.TestCase):
    def test_shared_buckets_are_stored_once(self):
        loads = {**traced(), "26.4.1": {"gametest": [], "client-gametest": [], "client-waypoint": []}}
        baseline, warnings = build_baseline(
            {VERSION: fingerprint_of(), "26.4.1": fingerprint_of(version="26.4.1")}, loads, "base-sha")
        self.assertEqual(warnings, [])
        self.assertEqual(sorted(baseline["versions"]), [VERSION, "26.4.1"])
        self.assertEqual(sorted(baseline["shared"]["classes"]), ["api", "common", "quality"])
        self.assertEqual(sorted(baseline["versions"][VERSION]["classes"]), ["gametest", "main"])
        self.assertEqual(baseline["sha"], "base-sha")

    def test_traces_are_limited_to_fingerprinted_classes(self):
        loads = {VERSION: {"gametest": ["pkg/Gametest.class", "net/minecraft/Server.class"],
                           "client-gametest": ["pkg/Main.class"], "client-waypoint": ["pkg/Extra.class"]}}
        baseline, warnings = build_baseline({VERSION: fingerprint_of()}, loads, "base-sha")
        self.assertEqual(warnings, [])
        self.assertEqual(baseline["versions"][VERSION]["loaded"], {
            "smoke": ["pkg/Main.class"],
            "gametest": ["pkg/Gametest.class"],
        })

    def test_an_unknown_trace_still_counts_and_is_reported(self):
        loads = {VERSION: {"gametest": [], "client-gametest": [], "client-waypoint": [], "client-debug": ["pkg/Main.class"]}}
        _, warnings = build_baseline({VERSION: fingerprint_of()}, loads, "base-sha")
        self.assertEqual(len(warnings), 1)
        self.assertIn("client-debug", warnings[0])

    def test_incomplete_fingerprints_are_rejected(self):
        with self.assertRaises(FingerprintError):
            baseline_of()
        with self.assertRaises(FingerprintError):
            baseline_of({"format": 1, "version": VERSION})
        with self.assertRaises(FingerprintError):
            build_baseline({"26.4.1": fingerprint_of()}, {}, "base-sha")
        with self.assertRaises(FingerprintError):
            baseline_of(fingerprint_of(build="a"), fingerprint_of(version="26.4.1", build="b"))
        diverged = fingerprint_of(classes={"common": {"pkg/Common.class": "other"}}, version="26.4.1")
        with self.assertRaises(FingerprintError):
            baseline_of(fingerprint_of(), diverged)


class OutputTest(unittest.TestCase):
    def test_github_output_records(self):
        text = github_output([VERSION], ["26.4.1"], "## summary\nrow\n")
        self.assertEqual(text.splitlines(), [
            'skipped=["1.21.4"]',
            'ran=["26.4.1"]',
            "summary<<impact_summary",
            "## summary",
            "row",
            "impact_summary",
        ])

    def test_summary_names_the_baseline(self):
        baseline = baseline_of(fingerprint_of())
        decisions = [(VERSION, decide(fingerprint_of(classes={"main": {"pkg/Main.class": "x"}}), baseline, "smoke"))]
        summary = render_summary("smoke", "baseline `base-sha`", decisions)
        self.assertIn("Compared against baseline `base-sha`.", summary)
        self.assertIn("| 1.21.4 | runs | the baseline has no class-load trace for this lane (1 changed) |", summary)
        self.assertIn("Compared against no impact baseline.", render_summary("smoke", "no impact baseline", decisions))

    def test_explain_counts_loaded_changes_first(self):
        baseline = baseline_of(fingerprint_of(), loads=traced("pkg/Common.class"))
        changed = fingerprint_of(classes={"common": {"pkg/Common.class": "x"}, "quality": {"pkg/Quality.class": "x"}})
        summary = render_summary("gametest", "baseline `base-sha`", [(VERSION, decide(changed, baseline, "gametest"))])
        self.assertIn("changed classes that this lane loads (1 of 2 changed)", summary)


class ReadTreeTest(unittest.TestCase):
    def test_hashes_a_real_tree_by_relative_path(self):
        wrapper = Path(__file__).resolve().parent.parent / "gradle" / "wrapper"
        digests = read_tree(wrapper, required=True)
        self.assertEqual(sorted(digests), ["gradle-wrapper.jar", "gradle-wrapper.properties"])
        self.assertEqual(digests["gradle-wrapper.properties"],
                         hashlib.sha256((wrapper / "gradle-wrapper.properties").read_bytes()).hexdigest())

    def test_a_missing_tree_is_optional_or_an_error(self):
        missing = Path(__file__).resolve().parent / "no-such-dir"
        self.assertEqual(read_tree(missing, required=False), {})
        with self.assertRaises(FingerprintError):
            read_tree(missing, required=True)


if __name__ == "__main__":
    unittest.main()
