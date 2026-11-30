# PR Review Agent

Java 21 service that reviews GitHub and Bitbucket Cloud pull requests and GitLab merge requests, then publishes a summary comment with file, line and severity. Saved reports include exact code evidence. PostgreSQL holds the queue; Ollama runs inference locally. [Architecture](architecture.md) covers requirements, security, code entrypoints and the database. [open-api.yaml](open-api.yaml) defines the HTTP contract. [Plan](plan.md) lists remaining work.

## How the orchestrator works

The application controls the review loop. It pins the PR's base/head commits and destination branch, enumerates the files, and builds one bounded file/segment input at a time. The model cannot choose tools, execute PR code, publish results or approve a merge.

```mermaid
flowchart TD
    Request[API or authenticated webhook] --> Queue[(Durable job queue)]
    Queue --> Snapshot[Revalidate pinned snapshot]
    Snapshot --> Plan[Order files and split large patches]
    Plan --> Loop[Review next bounded segment]
    Loop --> Audit[Audit zero-candidate output]
    Audit --> Verify[Verify candidates when enabled]
    Verify --> Map[Merge results by file]
    Map -->|More work| Loop
    Map -->|Finished or budget exhausted| Summary[Synthesize PR summary]
    Summary --> Publish[Reconcile comments and complete check]
```

1. Persist and deduplicate an eligible open, non-draft snapshot. The worker claims it with a renewable lease and starts the GitHub check when enabled.
2. Prioritize code, then configuration, tests and documentation. New files supply their added patch; modified files supply the before/after diff, supplemented with immutable file contents when they fit.
3. Split large patches without dropping changed lines. Preserve added-line coordinates and nearby overlap; pack small adjacent hunks into the same bounded input.
4. Run the primary review. Malformed JSON gets at most one same-role retry; invalid evidence is still rejected except for the narrowly audited coordinate correction in verified mode described below. Zero-candidate executable changes receive a second correctness pass; explicit documentation, test and lockfile-only batches may skip it. Every model call, retry and verification shares the call/deadline budget.
5. In verified mode, send the verifier only each candidate's file, line, exact evidence and concise defect claim, excluding the primary explanation and proposed severity. Both models independently classify the claim. Multiple-occurrence claims require two distinct matching full lines in the pinned head, including the candidate line; a runtime claim also requires pinned code evidence and a causal explanation. These checks do not prove scope, causality or correctness. Unsupported or uncertain candidates are withheld and leave coverage partial.
6. Merge accepted findings, behavioral descriptions and coverage into `fileReviews`. Each file and the PR receive the highest accepted severity; incomplete coverage is tracked separately.
7. Synthesize the behavioral overview and change bullets. Invalid overview JSON/content gets one retry. Failed synthesis remains explicit; internal model control text is not published as prose.
8. Save the report, reconcile the owned summary and inline comments, finish the check, then record the terminal job state. A changed snapshot cannot receive a passing current review.

In verified mode, `promptVersion` appends `+claim-classification-v1` to the underlying review profile version; `verification.primaryClassificationVersion`, `verification.promptVersion` (`candidate-verifier-v1`) and `verification.contractVersion` (`candidate-verification-v1`) separately identify the classification prompt, verifier prompt and evidence contract. Single-mode prompt versions are unchanged.

Verified mode may correct only an incorrect positive line coordinate when the unchanged quotation matches one complete added line in the supplied segment of the same file. On GitHub, leading/trailing whitespace differences are allowed, but the exact selected line must occur at that coordinate in the pinned head and there must be exactly one matching line in the entire head after the same whitespace comparison. Other platforms retain literal matching. A quotation that is a fragment of the originally cited head line is not repaired. The original quotation and coordinates are retained in the report, and the corrected candidate still requires verifier approval. Ambiguous, unavailable or mismatching evidence remains withheld with partial coverage. For large GitHub files, an opt-in bounded full-blob integrity-checked scan can prove uniqueness without returning the file; it does not prove a defect or turn excerpts into complete file context.

The [architecture's loop and sequence diagrams](architecture.md#detailed-review-orchestrator) document branch conditions, budgets, data maps, publication order and recovery. The loop is bounded, not an autonomous recursive agent. One worker/model inference is active by default; queued jobs wait their turn. More files and additional passes can take several minutes or longer.

`GET /api/reviews/{jobId}` returns nullable `progress` independently of the final `report`. Progress identifies the model role, current files, call state/counters and last activity, without code or prompts. Counters count model requests rather than files, and a returned response can still fail validation. A running job can have a null report until analysis ends. Progress is not a per-file resume checkpoint: an interrupted analysis restarts after lease recovery. A duplicate POST reuses the snapshot job; explicit administrative `reanalyze` is required to recompute a terminal result.

Inference attempts record the files in their input for per-file call and timing analysis; a shared batch must not be counted as exclusive time for every file. When Ollama reports model loading time, an attempt includes `modelLoadMillis`. This measures Ollama's reported load duration, not GPU swapping; unavailable values are omitted.

Job state and merge outcome are different. `succeeded` means a complete analysis was published; HIGH/CRITICAL findings can still fail `MCP PR review`. Like hosted PR reviewers, the bot only comments on candidates it can prove; candidates the verifier refutes or cannot prove are withheld (counted in the report) and never block. Partial coverage from technical failures (model errors, timeouts, unavailable pinned context) fails the check. LOW/MEDIUM findings remain recommendations. Branch protection must require this App's check to enforce merge policy. No review result proves that the code is correct.

## Start locally

For the temporary Oracle VPS deployment with GPT, PostgreSQL and reactive callbacks, see
[OCI deployment](deploy/oci/README.md). [Live webhook evidence](docs/evaluation/oci/README.md)
records PR creation and subsequent local fix commits on all three platforms.

Run commands from the repository root. Install Git and [Docker with Compose](https://docs.docker.com/compose/install/): Docker Desktop with Linux containers on Windows/macOS, or Docker Engine plus the Compose plugin on Linux. Start Docker before continuing; `docker version` and `docker compose version` must succeed. On Linux, configure your account's [Docker access](https://docs.docker.com/engine/install/linux-postinstall/) so the commands below work without `sudo`.

Windows uses Windows PowerShell 5.1 or later. macOS/Linux uses Bash 3.2 or later and Python 3.9 or later (standard library only; no `pip` packages). For example, install Python with `brew install python` on macOS with [Homebrew](https://brew.sh/), or `sudo apt-get install git python3 curl` on Debian/Ubuntu after `sudo apt-get update`. Other Linux distributions can use their package manager. Check `bash --version` and `python3 --version`. No host Java or Maven is required to build, run or test containers.

The default Compose configuration uses CPU inference on Windows, Linux and macOS, including Apple Silicon. The default model is `gpt-oss:20b` with low reasoning (about 14 GB of model storage; previously tested with 16 GB NVIDIA VRAM). Allocate enough RAM and disk to Docker for the model, context and services. CPU inference can be substantially slower; adjust `REVIEW_TIMEOUT_SECONDS` and `REVIEW_TOTAL_SECONDS` in `.env` if needed. This Docker setup does not expose Apple's Metal GPU to Ollama. Optional NVIDIA acceleration is described below.

Windows PowerShell:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Initialize-LocalEnvironment.ps1
# Configure credentials below, then:
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Start-Local.ps1
Invoke-RestMethod http://localhost:18081/health
```

macOS/Linux Bash:

```bash
bash scripts/Initialize-LocalEnvironment.sh
# Configure credentials below, then:
bash scripts/Start-Local.sh
curl --fail http://localhost:18081/health
```

Both initializers create `.env` from `.env.example` only when missing. The Bash scripts use Python for credential generation and authenticated HTTP requests. Every `.ps1` entrypoint has a matching `.sh` entrypoint; PowerShell is not required on macOS/Linux. Invoking the shell files with `bash` avoids requiring an executable-bit change.

The startup script builds the application, starts PostgreSQL and Ollama, downloads the selected model if missing, and starts all three Java services. Normal startup needs no profiles. After source changes, run the same command again. Startup preserves database and model volumes. Use `-NoBuild` (PowerShell) or `--no-build` (Bash) to reuse an existing application image.

For **optional NVIDIA acceleration on Windows/Linux**, first configure [Windows WSL 2 GPU support](https://docs.docker.com/desktop/features/gpu/) or the [Linux NVIDIA Container Toolkit](https://docs.ollama.com/docker). Before startup, copy the GPU configuration once:

```powershell
# Windows PowerShell; preserve an existing custom override.
if (!(Test-Path compose.override.yaml)) { Copy-Item compose.gpu.yaml compose.override.yaml }
```

```bash
# Linux Bash; preserve an existing custom override.
if [ ! -e compose.override.yaml ]; then cp compose.gpu.yaml compose.override.yaml; fi
```

`compose.override.yaml` is ignored by Git and automatically loaded by normal `docker compose` commands. Startup, test and model-regression scripts honor it. CPU-only machines and Macs should leave this NVIDIA override absent. Existing NVIDIA users must opt in with this copy when updating to the portable configuration.

## Configuration

`.env` contains settings. All credentials are ignored files in **`secrets/`**, mounted individually only into services that need them. The initializer preserves existing credentials and generates local database, API, MCP and webhook secrets. Never commit these files.

On macOS/Linux, initialization creates private secret files and appends `LOCAL_UID`/`LOCAL_GID` to `.env` if absent. Java containers run as that user so file-backed secrets are readable and `reports/` is writable on Linux. Run initialization as your normal user. If moving the checkout to another Unix account, update those IDs using `id -u` and `id -g` and ensure that account owns `secrets/` and `reports/`.

| File or setting | Purpose |
| --- | --- |
| `secrets/github-app.pem` | GitHub App private key, downloaded from the App settings |
| `.env`: `GITHUB_APP_ID`, `GITHUB_INSTALLATION_ID` | App identity and installation; numeric values, not secrets |
| `secrets/gitlab-read-token` | GitLab token with `read_api` and access to configured projects |
| `secrets/gitlab-publish-token` | GitLab token with `api` and permission to comment |
| `secrets/bitbucket-read-token` | Bitbucket API token with `read:repository:bitbucket` and `read:pullrequest:bitbucket` |
| `secrets/bitbucket-publish-token` | Bitbucket publication token with repository/PR read, `write:pullrequest:bitbucket` and `read:user:bitbucket` |
| `.env`: `BITBUCKET_EMAIL` | Atlassian account email associated with the Bitbucket API tokens |
| `secrets/api-token` | Bearer token for manual review requests and status |
| `secrets/mcp-gateway-token` | Internal MCP authentication |
| `secrets/github-webhook-secret` | GitHub webhook HMAC secret |
| `secrets/database-password` | PostgreSQL password; preserve it while reusing the database volume |
| `secrets/openai-api-key` | Optional external provider key; unused by default |

For a GitHub App: Settings -> Developer settings -> GitHub Apps -> create/select App. Grant repository **Contents: read**, **Pull requests: read and write** (summary publication), and **Metadata: read**. Install it on the selected repositories, download its PEM into `secrets/github-app.pem`, and enter the App and installation IDs in `.env`. Subscribe to **Pull request** events when enabling its webhook. Restart services after changing credentials.

For Bitbucket Cloud, create scoped [API tokens](https://support.atlassian.com/bitbucket-cloud/docs/using-api-tokens/) for an account with access to the private repository. Put the account email in `.env` as `BITBUCKET_EMAIL` and the tokens in the files above. The client uses email/token Basic authentication when an email is configured, otherwise Bearer authentication. Keep the MCP token limited to reads; only the worker receives the publication token. Repository metadata alone is insufficient: missing pull-request read scope returns HTTP 403. Restart/recreate services after changing credentials. [Bitbucket details](docs/bitbucket-platform.md) describe retrieval, publication and validation limits.

`config/repositories.json` controls allowed repositories and queue repository IDs. Source and destination branch names never filter a PR review. `config/gateway.json` independently controls MCP routing and repository access. Update both when adding a repository. Bitbucket uses UUIDs remotely; its positive numeric `id` here is a local queue key, unique among configured Bitbucket repositories. The current configuration targets the three management-massage GitHub repositories listed below.

## Run a review

The current `config/repositories.json` and `config/gateway.json` allow these three
private GitHub repositories: `cleisommais/management-massage-api-gateway`,
`cleisommais/management-massage-service` and `cleisommais/management-massage-ui`.
Install the configured GitHub App on all three with Contents read and Pull requests
read/write. Set `GITHUB_APP_ID` and `GITHUB_INSTALLATION_ID` in `.env` and place its
private key in `secrets/github-app.pem`; OAuth Client ID/Client Secret are not used.
Recreate the services after changing credentials. For manual-only local use, leave
the App webhook inactive and do not start the optional tunnel.

For Postman, import [the local review collection](config/local-reviews.postman_collection.json).
Set collection variable `apiToken` to the contents of `secrets/api-token`, set
`prNumber` to an open, non-draft PR, and send the request for its repository.
The response saves `jobId` for the status request. Each request targets one PR in
one repository and causes the worker to publish/update a summary comment.
The fixture commands below are historical examples; their repositories must be
explicitly configured again before running fixture campaigns.

Windows PowerShell:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Invoke-Review.ps1 -Platform github -Repository cleisommais/pr-test-repo -Number 1
# Private GitHub:
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Invoke-Review.ps1 -Platform github -Repository cleisommais/pr-test-repo-private -Number 1
# GitLab:
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Invoke-Review.ps1 -Platform gitlab -Repository cleisommais/pr-test-repo -Number 1
# Bitbucket Cloud (replace 1 with an existing open PR number):
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Invoke-Review.ps1 -Platform bitbucket -Repository cleisommais/pr-test-repo -Number 1
```

macOS/Linux Bash:

```bash
bash scripts/Invoke-Review.sh --platform github --repository cleisommais/pr-test-repo --number 1
# Private GitHub:
bash scripts/Invoke-Review.sh --platform github --repository cleisommais/pr-test-repo-private --number 1
# GitLab:
bash scripts/Invoke-Review.sh --platform gitlab --repository cleisommais/pr-test-repo --number 1
# Bitbucket Cloud (replace 1 with an existing open PR number):
bash scripts/Invoke-Review.sh --platform bitbucket --repository cleisommais/pr-test-repo --number 1
```

This submits, polls and returns the report plus `commentUrl`. Publication is required in the normal worker path, including a zero-findings summary. Repeated requests for the same base/head reuse the existing job. Partial analysis is explicitly reported; a failed or uncertain job is not a successful review.

To change the endpoint or polling deadline, use `-BaseUrl`/`-TimeoutSeconds` in PowerShell or `--base-url`/`--timeout-seconds` in Bash. The review deadline defaults to 1800 seconds.

Equivalent HTTP request:

```powershell
$headers = @{ Authorization = 'Bearer ' + (Get-Content secrets/api-token -Raw).Trim() }
$body = '{"platform":"github","repository":"cleisommais/pr-test-repo","number":1}'
$job = Invoke-RestMethod http://localhost:18081/api/reviews -Method Post -Headers $headers -ContentType application/json -Body $body
Invoke-RestMethod ("http://localhost:18081" + $job.statusUrl) -Headers $headers
```

```bash
token=$(cat secrets/api-token)
job=$(curl --fail --silent --show-error http://localhost:18081/api/reviews \
  -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  --data '{"platform":"github","repository":"cleisommais/pr-test-repo","number":1}')
status_url=$(printf '%s' "$job" | python3 -c 'import json,sys; print(json.load(sys.stdin)["statusUrl"])')
curl --fail --silent --show-error "http://localhost:18081$status_url" -H "Authorization: Bearer $token"
```

For reactive reviews, expose the API gateway through HTTPS and configure provider webhooks. GitHub App or repository hooks use `/webhooks/github`, JSON, Pull request events and the configured GitHub webhook secret. An optional local tunnel starts with `docker compose -f compose.yaml -f compose.webhook.yaml up -d`; read its URL with `docker compose -f compose.yaml -f compose.webhook.yaml logs tunnel`. GitLab uses `/webhooks/gitlab` with Merge request events and a dedicated secret token. Bitbucket uses `/webhooks/bitbucket` with PR created/updated and repository push events, authenticated by HMAC-SHA256. The new routes require their webhook secrets to be mounted/configured; [VPS setup](deploy/oci/README.md) provides those mounts and instructions. There is no repository polling service. The worker updates its existing summary when the next commit is reviewed.

The tunnel and debug commands use explicit `-f` files, which disable automatic override loading. If using the NVIDIA override, insert `-f compose.override.yaml` immediately after `-f compose.yaml` in those commands. These Docker commands work in both PowerShell and Bash.

## Inspect, debug and test

```text
docker compose ps
docker compose logs -f api-gateway agent-worker mcp-gateway
```

Windows PowerShell:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Test-Project.ps1
```

macOS/Linux Bash:

```bash
bash scripts/Test-Project.sh
```

Initialize the environment before running tests, even if you are not starting the application. The test command runs the whole suite with real PostgreSQL; database tests use disposable schemas. Results are generated under ignored `reports/tests/`. Live review reports are also in PostgreSQL and `reports/job-*.json`. Runtime logs include job IDs and MCP routing decisions.

The separate script-portability checks use an isolated checkout, mock HTTP server and mock Docker CLI; they do not use credentials or publish comments. On macOS/Linux, run `python3 -m unittest discover -s scripts/tests -v`. To run those checks from either PowerShell or Bash using a Linux container:

```text
docker run --rm --mount "type=bind,source=$PWD,target=/workspace,readonly" --workdir /workspace --env PYTHONDONTWRITEBYTECODE=1 python:3.12-slim python3 -m unittest discover -s scripts/tests -v
```

The live fixture check submits the nine configured test PRs/MRs, checks their expected findings and reads back each remote comment. Run it only when you intend to publish/update comments in those test repositories:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Test-LiveReviews.ps1
```

```bash
bash scripts/Test-LiveReviews.sh
```

Both versions accept the endpoint and timeout options described above; the live deadline defaults to 3600 seconds. The Bash version writes the same `reports/live-jobs.json` and `reports/live-results.json` artifacts as PowerShell.

For the private Bitbucket fixture, populate its baseline and five independent PRs, then select only those cases. Setup reuses matching existing branches/PRs and refuses to overwrite different fixture content. These commands create remote commits/PRs and publish/update review comments:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Initialize-BitbucketFixture.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Test-LiveReviews.ps1 -Platform bitbucket -Label local-original -ExpectedPromptVersion review-original-v3
```

```bash
bash scripts/Initialize-BitbucketFixture.sh
bash scripts/Test-LiveReviews.sh --platform bitbucket --label local-original --expected-prompt-version review-original-v3
```

The setup credential also needs `write:repository:bitbucket` to create fixture commits and `write:pullrequest:bitbucket` to open PRs. The fixture manifest is under `reports/bitbucket/`. The [current all-repository comparison](docs/evaluation/current/README.md) contains fresh local/GPT results for all four configured repositories. [The Bitbucket guide](docs/bitbucket-platform.md#explicit-gpt-api-comparison) gives the isolated GPT API comparison commands and their repository/budget limits.

The previously recorded automated baseline passed **134 Java tests, zero skipped**, including real PostgreSQL and 22 Bitbucket adapter/publication/gateway tests, plus **18 Linux script/fixture/comparison checks**. Those results predate the clean-review audit below.

[Live iterative review evidence](docs/evaluation/lifecycle/README.md) records **20 accepted real revisions** across public/private GitHub, GitLab and Bitbucket: bug, unrelated commit, fix, regression and final fix on each target. Actual remote comments were read back and retained one summary identity per PR/MR. Earlier failures and corrections are preserved. This acceptance run used real platform/model responses, not mock tests. Webhook configuration was left unchanged; reviews were triggered through the review API (the first public GitHub review used signed replay).

## Detailed review budgets and publication

[Detailed live GitHub validation](docs/evaluation/detailed/README.md) records the three management-massage PRs, release profile, real publication checks and failures retained during development.

Zero-candidate executable batches receive a second correctness pass before producing a clean result. Documentation-only, test-only and lockfile-only batches may skip this pass; malformed or unknown context keeps it enabled. Local audit defaults are `CLEAN_AUDIT_THINK=medium`, `CLEAN_AUDIT_CONTEXT_LENGTH=32768` and `CLEAN_AUDIT_OUTPUT_TOKENS=8192`. An Ollama audit that reaches its output limit gets one retry with `think=low`, unless the audit already uses `low`. After that first output-limit event, `clean-review-audit-v4` uses the lower-thinking audit for the remaining eligible batches in that review; the report records the adaptation and low-risk skips. The retry uses the same model, schema, pinned input and shared call/deadline limits; both attempts count toward usage. A failed retry produces partial coverage. A clean audit is a separate pass, not an independent model, and does not guarantee that all defects are found.

The coverage update (`engineVersion=review-engine-v3`) defaults to a 16,384-token primary context, one file per batch, 100 batches, 300 model calls and a 3,600-second total inference deadline. These controls are passed to the worker by Compose and can be overridden in `.env`, including `REVIEW_FILES_PER_BATCH` for explicit grouping experiments. The conservative context estimator reserves output/instruction capacity and counts serialized UTF-8 input bytes, including the added-line evidence mapping; the default input budget is 11,288 bytes. This is deliberately smaller than the runtime token window. Reviews can take longer and use more memory than the previous 8,192-token/four-batch configuration. Single-file calls prioritize coverage and do not imply a comprehensive cross-file dependency analysis.

Patches exceeding one input budget are split at diff lines, retaining original line coordinates and up to three lines of overlap. Adjacent hunks and slices are packed back into bounded contexts, so a 26-hunk file does not imply 26 model calls. Code is queued before configuration, tests and documentation. A file is analyzed only after all its segments produce validated output; failures and unreviewed tails keep coverage incomplete. `patchSegments` and warnings disclose split files because cross-segment interactions may be missed. Unsupported diffs, individual lines exceeding the budget, binary/truncated platform patches, and exhausted budgets remain pending. Published comments group the pending reasons and include the first three inference/validation errors.

Set `APP_IMAGE_TAG` in `.env` to keep a named local build, then run `docker compose up -d --build --wait mcp-gateway api-gateway agent-worker`. Manual requests for the same pinned PR snapshot are deduplicated; a new commit creates a fresh review job. To explicitly recompute a terminal job at the same snapshot, first save its API result, then run `docker compose exec -T agent-worker java -cp '/app/mcp-api-gateway.jar:/app/lib/*' com.prreview.tools.QueueAdminCli reanalyze JOB_UUID`. Reanalysis replaces that job's saved report and updates its existing bot comment. Jobs not explicitly reanalyzed retain their historical results.

Ollama receives the same recursively ordered schema in its prompt and native format constraint, making schema serialization stable across JVM processes. Malformed JSON in primary/audit/verifier output receives one retry through `JsonRetryModel`; `jsonRetries` records recovery or failure, and both calls count toward shared limits. This does not repair findings or relax exact evidence checks.

Detailed reviews use `review-detailed-v2`: each analyzed file or patch segment supplies a behavioral change description alongside correctness findings. Findings also separate a concise defect claim for blind verification from their supporting explanation. A separate bounded synthesis call produces the PR overview and change bullets from those descriptions. Prose containing internal model control markers is rejected; an invalid overview gets at most one retry under the same call/deadline limits. `fileReviews` retains coverage, descriptions, validated findings and the maximum severity for each file. `overallSeverity` is computed deterministically as the highest finding severity across all files (`NONE`, `LOW`, `MEDIUM`, `HIGH`, `CRITICAL`); incomplete coverage is tracked separately. Published summaries show the assessment, overview, severity counts, pinned code links, per-file descriptions and coverage limitations. The file table includes more than 50 files when the comment fits; platform-length limits can shorten the presentation, while the API report keeps the complete map. Findings explain their trigger, expected/actual behavior, impact and a grounded correction. GitHub publication also creates inline COMMENT review threads at validated added lines; stable owned markers reconcile retries on the same commit. A finding no longer retained on that same revision is labeled as withdrawn in its existing thread. Set `GITHUB_INLINE_COMMENTS_ENABLED=false` to disable inline publication. These assessments do not constitute an approval. Automatic resolved/newly missed issue tracking between revisions is not implemented.

Optional GitHub merge gating is disabled by default. Grant the App **Checks: read and write**, accept the installation permission update, set `GITHUB_CHECKS_ENABLED=true` in `.env`, and recreate the worker with `docker compose up -d agent-worker`. The worker starts an `MCP PR review` check on the pinned head commit before analysis. Completed current reviews without HIGH/CRITICAL findings pass; HIGH/CRITICAL findings, partial/outdated coverage from technical failures and model errors fail; unproven candidates are withheld without failing. LOW/MEDIUM findings remain visible recommendations. Unexpected failures attempt to finalize the check as failed; a pending/missing required check also prevents merge.

Publishing a check alone does not enforce merge policy. In each target repository's **Settings → Rules → Rulesets** or branch protection settings, require `MCP PR review` from this GitHub App on the destination branches (for these repositories, `develop` and `main`), require the branch to be up to date, and configure bypass/admin behavior to match the desired policy. Preserve existing required checks. [GitHub requires a recent successful, skipped or neutral completion](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks) before a check is available as required. A configuration-only neutral check may register the integration on the destination branch; it must explicitly state that it did not review code and must not replace the real result on an open PR head. Both the App configuration and its installation must include Checks permission. No remote protection rule was changed by this update; the local App token lacks Administration permission. Enabling Checks does not itself grant Administration permission. Repository visibility and GitHub plan may limit rule availability.

The earlier paired benchmark used one fresh local analysis and one fresh GPT API analysis for each of 14 PRs/MRs across public GitHub, private GitHub, GitLab and Bitbucket. Both providers use the same verified prompt and commit pairs. [Current results](docs/evaluation/current/README.md) separate defect/clean checks, strict severity grading and publication/read-back. Raw current reports are under `reports/current/`; superseded reports were backed up under ignored `reports/archive/` and removed from the active result tables. These synthetic fixtures do not establish general model accuracy. Replaying that historical fixture cohort requires its explicit repository configuration; the current local allowlists target the three management-massage repositories.

To collect or verify the complete cohort, use `-Platform all` / `--platform all`. `-SubmitOnly -RequireFresh` / `--submit-only --require-fresh` rejects deduplicated jobs in a new evaluation schema; `-Resume` / `--resume` polls and verifies that exact submitted cohort without posting new requests. Specify the expected prompt version and model. Compare the two queues' pinned commits before starting the GPT worker. Run `python3 scripts/summarize_review_comparison.py` after both cohorts finish to regenerate the single current result table; the script rejects mismatched snapshots, models or prompt settings. The fresh comparison records its schemas and settings in `reports/current/campaign.json`.

To compare the local provider with the GPT API on frozen public fixtures:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Test-ModelRegression.ps1 -Provider openai -Label api-check
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/Test-ModelRegression.ps1 -Provider ollama -Label local-check
```

```bash
bash scripts/Test-ModelRegression.sh --provider openai --label api-check
bash scripts/Test-ModelRegression.sh --provider ollama --label local-check
```

Labels must be unique. This opt-in check never publishes comments, permits only the fixed public test repository, and shares a persistent USD 0.10 reservation cap across API runs. Reports are under `reports/model-regression/`. Its outputs are separate from the current all-repository live comparison.

Start the application first for either comparison; the API comparison also needs a key in `secrets/openai-api-key`.

For step-through debugging on any of the three operating systems, install a [Java 21 JDK](https://adoptium.net/temurin/releases/?version=21) matching your host architecture and VS Code Extension Pack for Java. Confirm `java -version` reports 21, open this repository in VS Code, then:

```text
docker compose -f compose.yaml -f compose.debug.yaml up -d
```

Use the checked-in VS Code attach configurations (API 5005, MCP 5006, worker 5007). Start at `ReviewController.handle`, `ReviewRequestService.create`, `PostgresJobRepository.claim`, `ReviewWorker.once`, `ReviewEngine.review`, and the platform publisher's `publish` method. [Architecture](architecture.md) gives the call sequence. Debug ports bind to loopback.

To retry a failed job after fixing its cause:

```text
docker compose exec agent-worker java -cp '/app/mcp-api-gateway.jar:/app/lib/*' com.prreview.tools.QueueAdminCli retry JOB_UUID
```

To recompute a terminal job after a model/configuration change, use `reanalyze JOB_UUID` in the same administrative command; its existing comment is updated. `retry` reuses a saved report when available.

Stop with `docker compose down`. Do not add `-v` unless intentionally deleting this project's database and downloaded models.

## Model settings

The local detailed-review validation uses this explicit profile with two locally installed models; it differs from the clean-audit defaults:

```dotenv
REVIEW_MODE=verified
OLLAMA_MODEL=gpt-oss:20b
OLLAMA_THINK=low
VERIFIER_PROVIDER=ollama
VERIFIER_MODEL=qwen3:14b
VERIFIER_THINK=true
VERIFIER_OUTPUT_TOKENS=4096
CLEAN_AUDIT_THINK=low
CLEAN_AUDIT_OUTPUT_TOKENS=4096
GITHUB_CHECKS_ENABLED=true
```

The verifier uses a different local model to check primary proposals. This can reduce correlated errors but does not guarantee accuracy. With one model resident at a time, switching models can add load/swap latency. Keep the GitHub App/installation permissions and required branch checks configured before enabling Checks. Pin a built image using `APP_IMAGE_TAG` and recreate the three Java services after settings change.

Set `OLLAMA_MODEL`, `OLLAMA_THINK`, `OLLAMA_CONTEXT_LENGTH` and `REVIEW_OUTPUT_TOKENS` in `.env`. `REVIEW_PROMPT_PROFILE=original` is the retained default; `calibrated` explicitly adds severity definitions for experiments. The worker and regression tool both receive that setting. `REVIEW_MODE=verified` enables a second candidate-verification pass using `VERIFIER_MODEL` (default `qwen3:14b`; download with `docker compose exec ollama ollama pull qwen3:14b`). Each primary finding must separate a concise, falsifiable defect claim from its supporting explanation. The verifier receives only candidate file, line, exact evidence and that claim—not the primary explanation or proposed severity—and independently tries to falsify the allegation against the pinned change. Before candidate verification, the orchestrator retrieves the same file at the pinned head through MCP. Declaration excerpts take priority over earlier references when a full file cannot fit. Relevant declarations from changed relative imports and bounded local OpenAPI component references may supplement the same-file context. Matching operations from changed OpenAPI JSON contracts provide pinned response/header semantics; selection and size remain application-controlled. Candidate line numbers and evidence must also match the pinned head. It supplies the complete file when it fits. Otherwise, numbered neighborhoods around every candidate location are mandatory before optional symbol excerpts, with declaration-first selection and whole-file occurrence counts. Overlapping neighborhoods are merged; their radius shrinks from 24 to 12, 6 or 2 lines to fit the same byte budget. If any location cannot fit, verification fails and withholds the candidates. Partial excerpts cannot establish absence; unavailable imported context is flagged. The original patch and findings are preserved in diagnostics, and retrieval/verification failures remain visible. Verification failures withhold candidates from published findings while preserving original candidates and decisions in the report; the review remains partial. This increases latency and may reject valid findings; it does not guarantee higher accuracy. Repository reads use MCP; inference calls the provider directly.

External inference requires explicit enablement, a repository allowlist and a positive campaign budget; it is disabled by default. Keep private code local unless you explicitly authorize its transmission. Model findings require human judgment; this service does not approve or merge changes.

`REVIEW_INVESTIGATION` (default `true`, GitHub only) lets the verifier request up to six bounded lookups before each decision: literal searches across the text files of the pinned head tree, including unchanged files, and reads of a file around a line. The application executes them and supplies numbered snippets within the same input budget; it adds one short model call per verified batch. Set it to `false` to verify with the diff, the same-file context and the contract excerpts only. `REVIEW_PUBLICATION_GATE` selects when a supported candidate is published: `agreement` (default) requires both models to assign the same claim classification; `evidence` requires a concrete trigger, execution path and effect plus a verified pinned line other than the candidate line. Each report records what the evidence gate would have concluded, so compare both on a replay before switching. In the recorded replay with `qwen3:14b` as verifier the evidence gate would have published a false HIGH finding that the agreement gate withheld; a cited line and a plausible causal account do not prove the interpretation.

The Ollama primary, clean-audit and overview roles share a resident 32K runtime context to avoid reloading the same weights between calls; the primary input planner keeps its configured smaller byte budget. Job status includes persisted progress with the current role/files, call state, call counters and last activity, without prompt/code content. Progress resets on a new attempt; interrupted model analysis is restarted rather than resumed from an individual file checkpoint. Known binary images with no textual diff are explicitly excluded from source-code review, while missing source patches remain pending.
