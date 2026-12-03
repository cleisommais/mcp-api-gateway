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
started_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
capture_fingerprint() {
    python3 - "$1" <<'PY'
import datetime
import hashlib
import json
import pathlib
import subprocess
import sys

output = pathlib.Path(sys.argv[1])
def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True).stdout

status = git("status", "--porcelain=v1", "--untracked-files=all").decode("utf-8").splitlines()
tracked_diff = git("diff", "--binary", "HEAD", "--")
pathspec = ["src", "scripts", "fixtures", "pom.xml"]
pathspec.extend(name for name in (
    "compose.yaml", "compose.override.yaml", "compose.tools.yaml", ".mvn"
) if pathlib.Path(name).exists())
untracked_paths = git("ls-files", "--others", "--exclude-standard", "--", *pathspec)
untracked = []
for name in sorted(untracked_paths.decode("utf-8").splitlines()):
    path = pathlib.Path(name)
    if path.is_file():
        content = path.read_bytes()
        untracked.append({
            "path": name,
            "sizeBytes": len(content),
            "sha256": hashlib.sha256(content).hexdigest(),
        })
fingerprint = {
    "gitCommit": git("rev-parse", "HEAD").decode("ascii").strip(),
    "workingTreeDirty": bool(status),
    "gitStatusPorcelain": status,
    "trackedDiffSha256": hashlib.sha256(tracked_diff).hexdigest(),
    "relevantUntrackedSourceInputs": untracked,
    "capturedAtUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
}
identity = {key: value for key, value in fingerprint.items() if key != "capturedAtUtc"}
fingerprint["fingerprintSha256"] = hashlib.sha256(
    json.dumps(identity, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
).hexdigest()
output.write_text(json.dumps(fingerprint, indent=2) + "\n", encoding="utf-8")
PY
}
capture_fingerprint "$run_directory/pre-execution-fingerprint.json"
export TEST_RUN_ID="$run_id"
if [[ -n "${WSL_INTEROP:-}" && ":${WSLENV:-}:" != *":TEST_RUN_ID/w:"* ]]; then
    export WSLENV="${WSLENV:+$WSLENV:}TEST_RUN_ID/w"
fi
if tools_compose run --rm checks 2>&1 | tee "$run_directory/maven-output.log"; then
    test_exit_code=0
else
    test_exit_code=$?
fi
ended_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
capture_fingerprint "$run_directory/post-execution-fingerprint.json"
python3 - "$run_directory" "$run_id" "$java_runtime" "$maven_version" \
    "$started_at" "$ended_at" "$test_exit_code" <<'PY'
import hashlib
import json
import pathlib
import sys
import xml.etree.ElementTree as ET

directory = pathlib.Path(sys.argv[1])
run_id, java_runtime, maven_version, started, ended = sys.argv[2:7]
exit_code = int(sys.argv[7])
pre_fingerprint_path = directory / "pre-execution-fingerprint.json"
post_fingerprint_path = directory / "post-execution-fingerprint.json"
pre_fingerprint = json.loads(pre_fingerprint_path.read_text(encoding="utf-8"))
post_fingerprint = json.loads(post_fingerprint_path.read_text(encoding="utf-8"))
source_inputs_changed = pre_fingerprint["fingerprintSha256"] != post_fingerprint["fingerprintSha256"]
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
evidence_complete = (
    bool(reports)
    and not exit_code
    and not totals["failed"]
    and not totals["errored"]
    and not totals["skipped"]
    and totals["postgresExecuted"] == 9
)
metadata = {
    "executionId": run_id,
    "gitCommit": pre_fingerprint["gitCommit"],
    "preExecutionFingerprintFile": pre_fingerprint_path.name,
    "preExecutionFingerprint": pre_fingerprint,
    "postExecutionFingerprintFile": post_fingerprint_path.name,
    "postExecutionFingerprint": post_fingerprint,
    "sourceInputsChangedDuringExecution": source_inputs_changed,
    "executionEvidencePotentiallyInconsistent": source_inputs_changed,
    "executionEvidenceComplete": evidence_complete,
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
    "testCommandExitCode": exit_code,
    "exitCode": 0 if evidence_complete else 1,
}
(directory / "execution.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
print("Test evidence:", directory)
print("Tests={executed}, failures={failed}, errors={errored}, skipped={skipped}, PostgreSQL={postgresExecuted}".format(**totals))
if not evidence_complete:
    raise SystemExit(1)
PY
