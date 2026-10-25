#!/usr/bin/env python3
"""Check that ambient-connection source consumers and Android entries are inventoried."""
from __future__ import annotations

import json
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ANDROID = ROOT / "android"
MANIFEST = ANDROID / "app/src/main/AndroidManifest.xml"
LEDGER = ANDROID / "multi-server/consumer-inventory.json"
AREAS = ("main/java", "test/java", "androidTest/java")
VALID_CLASSIFICATIONS = {"app-global", "server-owned", "lane-owned", "immutable", "legacy-to-remove"}
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def source_files() -> list[Path]:
    result: list[Path] = []
    for area in AREAS:
        directory = ANDROID / "app/src" / area
        if directory.exists():
            result.extend(directory.rglob("*.kt"))
            result.extend(directory.rglob("*.java"))
    return result


def main() -> int:
    ledger = json.loads(LEDGER.read_text())
    pattern = re.compile(ledger["detector_patterns"], re.IGNORECASE)
    rows = ledger["consumer_rows"]
    by_path: dict[str, dict] = {}
    errors: list[str] = []
    for row in rows:
        path = str((ROOT / row.get("path", "")).resolve())
        if path in by_path:
            errors.append(f"duplicate consumer row: {path}")
        by_path[path] = row
        if row.get("classification") not in VALID_CLASSIFICATIONS:
            errors.append(f"invalid/missing classification for {path}")
        for field in ("consumer", "planned_disposition", "downstream_owner"):
            if not row.get(field):
                errors.append(f"missing {field} for {path}")
        if not (ROOT / path).is_file():
            errors.append(f"stale inventory path: {path}")

    detected: set[str] = set()
    for file in source_files():
        if pattern.search(file.read_text(errors="ignore")):
            detected.add(str(file.resolve()))
    for path in sorted(detected - by_path.keys()):
        errors.append(f"unexplained ambient consumer (add disposition to ledger): {path}")
    for path in sorted(by_path.keys() - detected):
        errors.append(f"ledger row no longer matches detector; review/remove: {path}")

    manifest_root = ET.parse(MANIFEST).getroot()
    # FileProvider declarations share a library class but have distinct authorities and
    # path grants. Count declarations rather than collapsing them by component class.
    actual_components: Counter[tuple[str, str, str, str]] = Counter()
    for kind in ("activity", "activity-alias", "service", "receiver", "provider"):
        for node in manifest_root.findall(f".//{kind}"):
            name = node.get(ANDROID_NS + "name")
            if not name:
                continue
            authority = node.get(ANDROID_NS + "authorities", "") if kind == "provider" else ""
            paths = next((meta.get(ANDROID_NS + "resource", "") for meta in node.findall("meta-data")
                          if meta.get(ANDROID_NS + "name") == "android.support.FILE_PROVIDER_PATHS"), "")
            actual_components[(kind, name, authority, paths)] += 1
    recorded_components = Counter(
        (component.get("kind"), component.get("manifest_name"),
         component.get("manifest_authorities", ""), component.get("file_provider_paths", ""))
        for component in ledger["manifest_components"]
    )
    for component, count in sorted((actual_components - recorded_components).items()):
        errors.append(f"uninventoried manifest entry point: {component} (declarations: {count})")
    for component, count in sorted((recorded_components - actual_components).items()):
        errors.append(f"stale manifest entry point: {component} (declarations: {count})")
    for component in ledger["manifest_components"]:
        path = component.get("source_path")
        if path and not (ROOT / path).is_file():
            errors.append(f"manifest component source missing: {component.get('manifest_name')}: {path}")
        for field in ("entry_role", "classification", "downstream_owner", "routing_disposition"):
            if not component.get(field):
                errors.append(f"manifest component lacks {field}: {component.get('manifest_name')}")

    if errors:
        print("consumer inventory check: FAIL")
        for error in errors:
            print(f"  - {error}")
        return 1
    categories = {name: sum(row["classification"] == name for row in rows) for name in sorted(VALID_CLASSIFICATIONS)}
    print(f"consumer inventory check: PASS ({len(detected)} detected source files; {sum(actual_components.values())} manifest declarations)")
    print("source classifications: " + ", ".join(f"{key}={value}" for key, value in categories.items()))
    print("coverage: production, JVM tests, instrumented tests, manifest activities/services/receivers/providers")
    return 0


if __name__ == "__main__":
    sys.exit(main())
