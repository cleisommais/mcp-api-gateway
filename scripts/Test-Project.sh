#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/common.sh"
if [[ $# -ne 0 ]]; then echo 'Usage: bash scripts/Test-Project.sh' >&2; exit 2; fi
require_command docker
require_command python3
image=maven:3.9.11-eclipse-temurin-21
run_id="$(python3 -c 'import datetime, uuid; print(datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ") + "-" + uuid.uuid4().hex[:8])')"
run_directory="reports/tests/$run_id"
report_directory="$run_directory/surefire-reports"
if [[ -e "$run_directory" ]]; then
    echo "Test evidence directory already exists: $run_directory" >&2
    exit 1
fi
mkdir -p "$report_directory"
java_runtime="$(docker run --rm "$image" java -version 2>&1)"
maven_version="$(docker run --rm "$image" mvn -version 2>&1)"
git_commit="$(git rev-parse HEAD)"
started_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
export TEST_RUN_ID="$run_id"
if tools_compose run --rm checks 2>&1 | tee "$run_directory/maven-output.log"; then
    test_exit_code=0
else
    test_exit_code=$?
fi
ended_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
python3 - "$run_directory" "$run_id" "$git_commit" "$java_runtime" "$maven_version" \
    "$started_at" "$ended_at" "$test_exit_code" <<'PY'
import hashlib
import json
import pathlib
import subprocess
import sys
import xml.etree.ElementTree as ET

directory = pathlib.Path(sys.argv[1])
run_id, commit, java_runtime, maven_version, started, ended = sys.argv[2:8]
exit_code = int(sys.argv[8])
report_directory = directory / "surefire-reports"
reports = sorted(report_directory.glob("TEST-*.xml"))
totals = {"executed": 0, "failed": 0, "errored": 0, "skipped": 0, "postgresExecuted": 0}
for report in reports:
    root = ET.parse(report).getroot()
    suites = [root] if root.tag.endswith("testsuite") else list(root.iter("testsuite"))
    for suite in suites:
        tests = int(suite.attrib.get("tests", 0))
        totals["executed"] += tests
        totals["failed"] += int(suite.attrib.get("failures", 0))
        totals["errored"] += int(suite.attrib.get("errors", 0))
        totals["skipped"] += int(suite.attrib.get("skipped", 0))
        if suite.attrib.get("name") == "com.prreview.persistence.repository.PostgresJobRepositoryTest":
            totals["postgresExecuted"] += tests
output = directory / "maven-output.log"
git_status = subprocess.run(
    ["git", "status", "--porcelain=v1", "--untracked-files=all"],
    check=True, capture_output=True,
).stdout.decode("utf-8").splitlines()
git_diff = subprocess.run(
    ["git", "diff", "--binary", "HEAD", "--"],
    check=True, capture_output=True,
).stdout
metadata = {
    "executionId": run_id,
    "gitCommit": commit,
    "workingTreeDirty": bool(git_status),
    "gitStatusPorcelain": git_status,
    "gitDiffSha256": hashlib.sha256(git_diff).hexdigest(),
    "javaRuntime": java_runtime,
    "mavenVersion": maven_version,
    "startedAtUtc": started,
    "endedAtUtc": ended,
    "command": "docker compose run --rm checks",
    "mavenOutput": output.name,
    "mavenOutputSha256": hashlib.sha256(output.read_bytes()).hexdigest() if output.exists() else None,
    "surefireReportsDirectory": "surefire-reports",
    "xmlReports": [report.name for report in reports],
    "totals": totals,
    "exitCode": exit_code,
}
(directory / "execution.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
print("Test evidence:", directory)
print("Tests={executed}, failures={failed}, errors={errored}, skipped={skipped}, PostgreSQL={postgresExecuted}".format(**totals))
if not reports or exit_code or totals["failed"] or totals["errored"] or totals["skipped"] or totals["postgresExecuted"] != 9:
    raise SystemExit(1)
PY
