#!/usr/bin/env python3
"""Affected-scope fingerprint for the Check lanes that boot Minecraft.

Each lane that boots the game costs minutes per Minecraft version: the
dedicated-server gametest and the client connection smoke. A pull request
rarely changes what those processes execute, so CI compares what a version
compiles to against the baseline that the default branch published after its
last full run, and skips a version's lane when the outcome cannot differ from
that run. A lane is skipped only when

- every class and resource it reads is byte-identical to the baseline, or
- the baseline traced which classes the lane loaded (``-PimpactTrace``) and no
  class that differs was among them.

Anything else runs the lane: a changed Gradle build input, a changed resource,
a class that was added or removed (unchanged code may reach a new class by
name), a baseline or trace that is missing.

Usage:
    python3 tools/impact_fingerprint.py fingerprint <version>
    python3 tools/impact_fingerprint.py loads --fingerprint fp-<version>.json < class-load.log
    python3 tools/impact_fingerprint.py decide --lane smoke --versions 1.21.4 26.4.1 --pieces DIR [--baseline FILE]
    python3 tools/impact_fingerprint.py baseline --pieces DIR --versions-dir versions --sha SHA

``fingerprint`` and ``decide`` never fail a job: a problem is reported as a
warning and every version runs. ``loads`` and ``baseline`` serve the default
branch only and exit 2 on a problem, because publishing half a baseline would
silently disable skipping for every pull request.

Exit codes: 0 done, 2 usage or IO error.
"""

import argparse
import hashlib
import json
import os
import re
import sys
from pathlib import Path, PurePosixPath

FORMAT = 1
LANES = ("smoke", "gametest")

# The shared buckets are the same for every version: each fingerprint carries them
# and the baseline stores them once.
SHARED_BUCKETS = ("common", "quality", "api")
VERSION_BUCKETS = ("main", "gametest")
# (classes, resources), relative to the repository root or, for the version
# buckets, to versions/<version>/build. None: the source set has no resources.
BUCKETS = {
    "common": ("common/build/classes/java/main", "common/build/resources/main"),
    "quality": ("common/build/classes/java/quality", None),
    "api": ("api/build/classes/java/main", "api/build/resources/main"),
    "main": ("classes/java/main", "resources/main"),
    "gametest": ("classes/java/gametest", "resources/gametest"),
}

PRUNED_DIRS = {".git", ".gradle", "build", "run", "runs"}
BUILD_INPUT_NAMES = ("gradle.properties", "gradle-wrapper.properties")

VERSION_NAME = re.compile(r"\d+\.\d+(?:\.\d+)?")
# A line of -Xlog:class+load=info: the class name follows the decorations.
CLASS_LOAD_LINE = re.compile(r"^\[[^\]]*\]\[info\]\[class,load\] (\S+)")

# Mirrors the connection-smoke step in check.yml and the -PimpactTrace log
# names common.gradle gives the run configurations.
CLIENT_GAMETEST_MIN_VERSION = 12104
LEGACY_WAYPOINT_SMOKE_VERSION = "1.17.1"
WAYPOINT_SMOKE_VERSIONS = ("26.4.1", "1.21.4")


class FingerprintError(Exception):
    """A tree that cannot be fingerprinted."""


def drop_key(value, key):
    if isinstance(value, dict):
        return {name: drop_key(item, key) for name, item in value.items() if name != key}
    if isinstance(value, list):
        return [drop_key(item, key) for item in value]
    return value


def normalized_resource(relative_path: str, data: bytes) -> bytes:
    """Compares mod metadata by content: fabric.mod.json carries the build version in two places, and a version bump changes nothing a game process reads."""
    if relative_path != "fabric.mod.json":
        return data
    try:
        document = json.loads(data.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return data
    return json.dumps(drop_key(document, "version"), sort_keys=True, separators=(",", ":")).encode("utf-8")


def digest_entries(entries, normalize=lambda path, data: data) -> dict:
    return {path: hashlib.sha256(normalize(path, data)).hexdigest() for path, data in sorted(entries)}


def is_build_input(relative_path: str) -> bool:
    return relative_path.endswith(".gradle") or PurePosixPath(relative_path).name in BUILD_INPUT_NAMES


def normalized_build_input(relative_path: str, data: bytes) -> bytes:
    # The mod version is the one build input a release bump changes on its own.
    if PurePosixPath(relative_path).name != "gradle.properties":
        return data
    lines = data.decode("utf-8").splitlines(keepends=True)
    return "".join(line for line in lines if not line.startswith("version=")).encode("utf-8")


def build_digest(root: Path) -> str:
    entries = []
    for directory, subdirectories, names in os.walk(root):
        subdirectories[:] = sorted(name for name in subdirectories if name not in PRUNED_DIRS)
        for name in sorted(names):
            path = Path(directory) / name
            relative = path.relative_to(root).as_posix()
            if is_build_input(relative):
                entries.append((relative, path.read_bytes()))
    digests = digest_entries(entries, normalized_build_input)
    return hashlib.sha256(json.dumps(digests, sort_keys=True).encode("utf-8")).hexdigest()


def read_tree(directory: Path, required: bool, normalize=lambda path, data: data) -> dict:
    if not directory.is_dir():
        if required:
            raise FingerprintError(f"{directory} is missing")
        return {}
    entries = [(path.relative_to(directory).as_posix(), path.read_bytes())
               for path in sorted(p for p in directory.rglob("*") if p.is_file())]
    return digest_entries(entries, normalize)


def fingerprint(root: Path, version: str) -> dict:
    version_build = root / "versions" / version / "build"
    classes, resources = {}, {}
    for bucket in VERSION_BUCKETS + SHARED_BUCKETS:
        classes_dir, resources_dir = BUCKETS[bucket]
        base = version_build if bucket in VERSION_BUCKETS else root
        classes[bucket] = read_tree(base / classes_dir, required=True)
        resources[bucket] = {} if resources_dir is None else read_tree(
            base / resources_dir, required=False, normalize=normalized_resource)
    return {
        "format": FORMAT,
        "version": version,
        "build": build_digest(root),
        "classes": classes,
        "resources": resources,
    }


def fingerprint_classes(document: dict) -> set:
    return set().union(*document["classes"].values())


def has_every_bucket(document) -> bool:
    """A bucket that is missing altogether would compare as unchanged, so only a complete document may decide."""
    return isinstance(document, dict) and document.get("format") == FORMAT and all(
        isinstance(document.get(kind), dict) and set(document[kind]) == set(BUCKETS) for kind in ("classes", "resources"))


def class_file(binary_name: str) -> str:
    """Maps a class name from -Xlog:class+load to its file. A hidden class is logged as ``Outer$$Lambda$12/0x...``: only the part before the slash can name a file."""
    return binary_name.partition("/")[0].replace(".", "/") + ".class"


def loaded_class_files(log_text: str, class_files) -> set:
    names = {match.group(1) for match in map(CLASS_LOAD_LINE.match, log_text.splitlines()) if match}
    return {class_file(name) for name in names} & set(class_files)


def version_number(version: str) -> int:
    """1.21.4 -> 12104 and 26.1.2 -> 260102, the same number common.gradle derives from a project name."""
    parts = version.split(".")
    return int(parts[0] + parts[1].zfill(2) + (parts[2] if len(parts) > 2 else "0").zfill(2))


def lane_kinds(lane: str, version: str) -> tuple:
    """Game processes the lane boots for this version, by -PimpactTrace log name."""
    if lane == "gametest":
        return ("gametest",)
    if version_number(version) >= CLIENT_GAMETEST_MIN_VERSION:
        kinds = ["client-gametest"]
        if version in WAYPOINT_SMOKE_VERSIONS:
            kinds.append("client-waypoint")
    else:
        kinds = ["server", "client-legacy" if version == LEGACY_WAYPOINT_SMOKE_VERSION else "client-smoke"]
    return tuple(kinds)


def lane_of_kind(kind: str) -> str:
    return "gametest" if kind == "gametest" else "smoke"


def build_baseline(fingerprints: dict, loads: dict, sha: str) -> tuple:
    """Folds per-version fingerprints and traced class loads into one document. ``loads`` maps version -> log name -> traced class files."""
    if not fingerprints:
        raise FingerprintError("no fingerprints")
    reference_version = next(iter(fingerprints))
    reference = fingerprints[reference_version]
    for version, document in fingerprints.items():
        if not has_every_bucket(document) or document["version"] != version:
            raise FingerprintError(f"{version} has no usable fingerprint")
        if document["build"] != reference["build"]:
            raise FingerprintError(f"{version} and {reference_version} were built from different Gradle inputs")
        for kind in ("classes", "resources"):
            for bucket in SHARED_BUCKETS:
                if document[kind][bucket] != reference[kind][bucket]:
                    raise FingerprintError(f"{version} and {reference_version} built different {kind} in the shared {bucket} bucket")

    versions, warnings = {}, []
    for version in sorted(fingerprints, key=version_number):
        document = fingerprints[version]
        version_loads = loads.get(version, {})
        expected = {kind for lane in LANES for kind in lane_kinds(lane, version)}
        for kind in sorted(set(version_loads) - expected):
            warnings.append(f"{version}: class-load trace `{kind}` belongs to no lane this tool knows; it still counts")
        loaded = {}
        for lane in LANES:
            kinds = lane_kinds(lane, version)
            missing = [kind for kind in kinds if kind not in version_loads]
            if missing:
                loaded[lane] = None
                warnings.append(
                    f"{version}: the {lane} lane has no complete class-load trace ({', '.join(missing)} missing); "
                    "only a byte-identical build can skip it")
                continue
            traced = set().union(*(set(version_loads[kind]) for kind in version_loads if lane_of_kind(kind) == lane))
            loaded[lane] = sorted(traced & fingerprint_classes(document))
        versions[version] = {
            "classes": {bucket: document["classes"][bucket] for bucket in VERSION_BUCKETS},
            "resources": {bucket: document["resources"][bucket] for bucket in VERSION_BUCKETS},
            "loaded": loaded,
        }
    baseline = {
        "format": FORMAT,
        "sha": sha,
        "build": reference["build"],
        "shared": {kind: {bucket: reference[kind][bucket] for bucket in SHARED_BUCKETS} for kind in ("classes", "resources")},
        "versions": versions,
    }
    return baseline, warnings


def bucket_delta(head: dict, base: dict) -> tuple:
    added = sorted(head.keys() - base.keys())
    removed = sorted(base.keys() - head.keys())
    changed = sorted(name for name in head.keys() & base.keys() if head[name] != base[name])
    return added, removed, changed


def compare(document: dict, baseline: dict, version: str) -> tuple:
    """Per-bucket differences between a fingerprint and the baseline."""
    entry = baseline["versions"][version]
    added, removed, changed = [], [], []
    resources_changed = 0
    for kind in ("classes", "resources"):
        for bucket, head in document[kind].items():
            base = baseline["shared"][kind].get(bucket, {}) if bucket in SHARED_BUCKETS else entry[kind].get(bucket, {})
            bucket_added, bucket_removed, bucket_changed = bucket_delta(head, base)
            if kind == "resources":
                resources_changed += len(bucket_added) + len(bucket_removed) + len(bucket_changed)
            else:
                added += bucket_added
                removed += bucket_removed
                changed += bucket_changed
    return resources_changed, added, removed, changed


def decide(document, baseline, lane: str) -> dict:
    """Whether one version may skip ``lane``. ``document`` and ``baseline`` may be None."""
    def decision(skip: bool, reason: str, changed: int = 0, loaded_changed: int = 0) -> dict:
        return {"skip": skip, "reason": reason, "changed": changed, "loaded_changed": loaded_changed}

    if baseline is None:
        return decision(False, "no-baseline")
    if not has_every_bucket(document):
        return decision(False, "fingerprint-unavailable")
    if not isinstance(baseline, dict) or baseline.get("format") != FORMAT:
        return decision(False, "baseline-format")
    version = document["version"]
    if version not in baseline["versions"]:
        return decision(False, "no-baseline")
    if document["build"] != baseline["build"]:
        return decision(False, "build-inputs-changed")
    resources_changed, added, removed, changed = compare(document, baseline, version)
    if resources_changed:
        return decision(False, "resources-changed", len(changed))
    if added or removed:
        return decision(False, "classes-added-or-removed", len(changed) + len(added) + len(removed))
    if not changed:
        return decision(True, "unchanged")
    loaded = baseline["versions"][version]["loaded"][lane]
    if loaded is None:
        return decision(False, "load-set-missing", len(changed))
    loaded_changed = set(changed) & set(loaded)
    if loaded_changed:
        return decision(False, "changed-classes-loaded", len(changed), len(loaded_changed))
    return decision(True, "changed-classes-unloaded", len(changed))


EXPLANATIONS = {
    "no-baseline": "no baseline covers this version",
    "fingerprint-unavailable": "fingerprinting failed, see the warning",
    "baseline-format": "baseline format mismatch",
    "build-inputs-changed": "a Gradle build input changed",
    "resources-changed": "a resource changed",
    "classes-added-or-removed": "classes were added or removed",
    "unchanged": "byte-identical build",
    "load-set-missing": "the baseline has no class-load trace for this lane",
    "changed-classes-loaded": "changed classes that this lane loads",
    "changed-classes-unloaded": "changed classes, none of them loaded by this lane",
}


def explain(result: dict) -> str:
    text = EXPLANATIONS[result["reason"]]
    if result["loaded_changed"]:
        return f"{text} ({result['loaded_changed']} of {result['changed']} changed)"
    if result["changed"]:
        return f"{text} ({result['changed']} changed)"
    return text


def render_summary(lane: str, reference: str, decisions) -> str:
    lines = [f"## Affected scope: {lane} lane", "", f"Compared against {reference}.", "",
             "| Version | Decision | Why |", "| --- | --- | --- |"]
    for version, result in decisions:
        verdict = "skipped" if result["skip"] else "runs"
        lines.append(f"| {version} | {verdict} | {explain(result)} |")
    return "\n".join(lines)


def github_output(skipped: list, ran: list, summary: str) -> str:
    return "\n".join([
        f"skipped={json.dumps(skipped)}",
        f"ran={json.dumps(ran)}",
        "summary<<impact_summary",
        summary.rstrip("\n"),
        "impact_summary",
    ]) + "\n"


def compact(document) -> str:
    return json.dumps(document, sort_keys=True, separators=(",", ":"))


def read_json(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def fingerprint_command(args) -> int:
    print(compact(fingerprint(Path.cwd(), args.version)))
    return 0


def loads_command(args) -> int:
    known = fingerprint_classes(read_json(args.fingerprint))
    for name in sorted(loaded_class_files(sys.stdin.read(), known)):
        print(name)
    return 0


def decide_command(args) -> int:
    baseline, reference = None, "no impact baseline"
    if args.baseline:
        try:
            baseline = read_json(args.baseline)
        except (OSError, ValueError) as error:
            print(f"::warning::impact baseline unreadable ({error}); every version runs", file=sys.stderr)
        if isinstance(baseline, dict) and isinstance(baseline.get("sha"), str):
            reference = f"baseline `{baseline['sha'][:12]}`"
    skipped, ran, decisions = [], [], []
    for version in args.versions:
        try:
            document = read_json(args.pieces / f"fp-{version}.json")
        except (OSError, ValueError) as error:
            print(f"::warning::impact fingerprint for {version} unreadable ({error}); the version runs", file=sys.stderr)
            document = None
        result = decide(document, baseline, args.lane)
        decisions.append((version, result))
        (skipped if result["skip"] else ran).append(version)
        if result["skip"]:
            print(f"::notice::Skipping the {args.lane} lane for Minecraft {version}: {explain(result)}", file=sys.stderr)
    print(github_output(skipped, ran, render_summary(args.lane, reference, decisions)), end="")
    return 0


def baseline_command(args) -> int:
    versions = sorted(name for name in os.listdir(args.versions_dir) if VERSION_NAME.fullmatch(name))
    fingerprints, loads = {}, {}
    for version in versions:
        piece = args.pieces / f"fp-{version}.json"
        try:
            fingerprints[version] = read_json(piece)
        except (OSError, ValueError) as error:
            raise FingerprintError(f"{version}: fingerprint piece unreadable ({error})") from error
        load_dir = args.pieces / "loads" / version
        if load_dir.is_dir():
            loads[version] = {
                path.stem: [line for line in path.read_text(encoding="utf-8").splitlines() if line]
                for path in sorted(load_dir.glob("*.txt"))
            }
    baseline, warnings = build_baseline(fingerprints, loads, args.sha)
    for warning in warnings:
        print(f"::warning::{warning}", file=sys.stderr)
    print(compact(baseline))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    command = commands.add_parser("fingerprint", help="print one version's fingerprint")
    command.add_argument("version")
    command.set_defaults(handler=fingerprint_command)

    command = commands.add_parser("loads", help="filter a class-load log down to the fingerprinted classes")
    command.add_argument("--fingerprint", type=Path, required=True)
    command.set_defaults(handler=loads_command)

    command = commands.add_parser("decide", help="print which versions may skip a lane")
    command.add_argument("--lane", choices=LANES, required=True)
    command.add_argument("--versions", nargs="+", required=True)
    command.add_argument("--pieces", type=Path, required=True, help="directory holding fp-<version>.json")
    command.add_argument("--baseline", type=Path, help="baseline document; without it every version runs")
    command.set_defaults(handler=decide_command)

    command = commands.add_parser("baseline", help="fold the default branch's pieces into one baseline document")
    command.add_argument("--pieces", type=Path, required=True, help="directory holding fp-<version>.json and loads/")
    command.add_argument("--versions-dir", type=Path, required=True)
    command.add_argument("--sha", required=True)
    command.set_defaults(handler=baseline_command)

    args = parser.parse_args()
    try:
        return args.handler(args)
    except Exception as error:
        # The pull-request commands degrade to running everything instead of failing a job.
        if args.command in ("fingerprint", "decide"):
            print(f"::warning::impact {args.command} failed ({type(error).__name__}: {error}); every version runs", file=sys.stderr)
            return 0
        print(f"::error::impact {args.command} failed ({type(error).__name__}: {error})", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
