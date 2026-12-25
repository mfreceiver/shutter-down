#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail

tasks=(
    :core:test :storage:testDebugUnitTest :platform:testDebugUnitTest :app:testDebugUnitTest
    :storage:lintDebug :platform:lintDebug :app:lintDebug
)
usage() {
    printf 'Usage: %s [--release] [--with-android-test-compile]\n' "${0##*/}"
    printf 'Environment: GRADLE_OFFLINE=0 resolves dependencies online (default: offline).\n'
}
for option in "$@"; do
    case "$option" in
        --release)
            tasks+=(:app:assembleRelease)
            ;;
        --with-android-test-compile)
            tasks+=(:app:compileDebugAndroidTestKotlin :storage:compileDebugAndroidTestKotlin
                :platform:compileDebugAndroidTestKotlin)
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            printf 'Unknown option: %s\n' "$option" >&2
            usage >&2
            exit 2
            ;;
    esac
done

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

# 默认离线，只使用本机已缓存的依赖；首次构建或依赖变更后用 GRADLE_OFFLINE=0 联网解析一次。
gradle_flags=(--console=plain)
if [[ "${GRADLE_OFFLINE:-1}" != 0 ]]; then
    gradle_flags=(--offline "${gradle_flags[@]}")
fi

gradle_status=0
./gradlew "${gradle_flags[@]}" "${tasks[@]}" || gradle_status=$?
sqlite_status=0
python3 -B -W always::ResourceWarning storage/src/test/python/vault_constraints_test.py || sqlite_status=$?

if (( gradle_status != 0 )); then
    printf '\nGradle exited with status %s. Reports below may include results from earlier runs.\n' "$gradle_status" >&2
fi

report_status=0
python3 -B - <<'PY' || report_status=$?
from collections import Counter
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

android_modules = ("storage", "platform", "app")
junit_fields = {"tests": "runs", "failures": "failures", "errors": "errors", "skipped": "skipped"}
lint_fields = ("Error", "Warning", "Hint")


def read_report(path, root_tag):
    root = ET.parse(path).getroot()
    if root.tag != root_tag:
        raise ValueError(f"{path}: expected <{root_tag}>, found <{root.tag}>")
    return root


def junit_counts(directory):
    reports = sorted(directory.glob("TEST-*.xml"))
    if not reports:
        raise ValueError(f"{directory}: no JUnit XML reports")
    counts = Counter()
    for report in reports:
        suite = read_report(report, "testsuite")
        for attribute, label in junit_fields.items():
            try:
                count = int(suite.attrib[attribute])
                if count < 0:
                    raise ValueError
            except (KeyError, ValueError):
                raise ValueError(f"{report}: invalid JUnit {attribute} count") from None
            counts[label] += count
    return counts


def lint_counts(report):
    issues = read_report(report, "issues").findall("issue")
    counts = Counter()
    for issue in issues:
        severity = issue.get("severity")
        category = "Error" if severity == "Fatal" else severity
        if category not in lint_fields:
            raise ValueError(f"{report}: unknown Lint severity {severity!r}")
        counts[category] += 1
        location = issue.find("location")
        source = ""
        if location is not None and location.get("file"):
            source = location.get("file")
            if location.get("line"):
                source += f":{location.get('line')}"
            source += " "
        print(f"  {severity} [{issue.get('id')}] {source}{issue.get('message')}")
    return counts


def print_counts(label, counts, fields):
    print(f"  {label:<8} " + "  ".join(f"{field}={counts[field]}" for field in fields))


failed = False
junit_total = Counter()
print("\nJUnit XML")
for module in ("core", *android_modules):
    task = "test" if module == "core" else "testDebugUnitTest"
    directory = Path(module) / "build/test-results" / task
    try:
        counts = junit_counts(directory)
    except (OSError, ValueError, ET.ParseError) as error:
        print(f"  {module}: {error}")
        failed = True
        continue
    print_counts(module, counts, junit_fields.values())
    junit_total.update(counts)
print_counts("TOTAL", junit_total, junit_fields.values())

lint_total = Counter()
print("\nAndroid Lint XML")
for module in android_modules:
    report = Path(module) / "build/reports/lint-results-debug.xml"
    try:
        counts = lint_counts(report)
    except (OSError, ValueError, ET.ParseError) as error:
        print(f"  {module}: {error}")
        failed = True
        continue
    print_counts(module, counts, lint_fields)
    lint_total.update(counts)
print_counts("TOTAL", lint_total, lint_fields)

import re
import subprocess

print("\nArchitecture & Hygiene")
boundary_errors = []

core_gradle = Path("core/build.gradle.kts").read_text(encoding="utf-8")
if re.search(r'project\s*\(\s*":', core_gradle):
    boundary_errors.append("core/build.gradle.kts must not depend on other subprojects")
for kt_file in sorted(Path("core/src/main").rglob("*.kt")):
    for lineno, line in enumerate(kt_file.read_text(encoding="utf-8").splitlines(), 1):
        if re.match(r"^\s*import\s+(android|androidx)\.", line):
            boundary_errors.append(f"{kt_file}:{lineno} forbidden Android import in :core: {line.strip()}")

for mod, forbidden in (("storage", "platform"), ("platform", "storage")):
    mod_gradle = Path(f"{mod}/build.gradle.kts").read_text(encoding="utf-8")
    for ref in re.findall(r'project\s*\(\s*":([^"]+)"\s*\)', mod_gradle):
        if ref != "core":
            boundary_errors.append(f"{mod}/build.gradle.kts forbidden project dependency :{ref}")
    for kt_file in sorted(Path(f"{mod}/src/main").rglob("*.kt")):
        for lineno, line in enumerate(kt_file.read_text(encoding="utf-8").splitlines(), 1):
            if re.match(rf"^\s*import\s+cn\.vectory\.shutterdown\.({forbidden}|ui)\b", line):
                boundary_errors.append(f"{kt_file}:{lineno} forbidden cross-layer import: {line.strip()}")

app_gradle = Path("app/build.gradle.kts").read_text(encoding="utf-8")
for lineno, line in enumerate(app_gradle.splitlines(), 1):
    if "ui.test" in line and not re.search(r"\b(testImplementation|androidTestImplementation)\b", line):
        boundary_errors.append(f"app/build.gradle.kts:{lineno} UI test dependency outside test scope: {line.strip()}")

tracked = subprocess.run(
    ["git", "ls-files", "-z"],
    capture_output=True,
    check=False,
)
if tracked.returncode == 0:
    for item in tracked.stdout.decode("utf-8", errors="replace").split("\0"):
        if not item:
            continue
        if item in ("keystore.properties", "release.keystore") or item.endswith((".keystore", ".jks", ".p12")):
            boundary_errors.append(f"secret/signing material must not be tracked in git: {item}")

if boundary_errors:
    for err in boundary_errors:
        print(f"  FAIL: {err}")
    failed = True
else:
    print("  module-boundaries=OK  test-scope-isolation=OK  tracked-secrets=0")

# Lint applies the repository's explicit exemptions before writing XML.
sys.exit(bool(failed or junit_total["failures"] or junit_total["errors"]
              or lint_total["Error"] or lint_total["Warning"]))
PY

(( gradle_status == 0 && sqlite_status == 0 && report_status == 0 ))
