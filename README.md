# PR Review Agent

The local source includes [Phase 1 deterministic remediation](docs/phase1-remediation.md), Phase 2 pinned context and semantic batching, and Phase 3 corrections with remaining validation limits (see the [Phase 3 report](docs/phase3-remediation.md) and [measured results](docs/phase3-results.md)). The configured theoretical input allowances are 23,552 tokens for normal generation and 19,456 for recovery within a 32,768-token runtime; the current estimator is not a validated upper bound on model tokens. Replay validates snapshot identity and locally initialized capture inventories, and records incomplete search scopes. Historical live results below do not validate the current image's semantic review quality.

Java 21 service that reviews GitHub and Bitbucket Cloud pull requests and GitLab merge requests, then publishes a summary comment with file, line and severity. Saved reports include exact code evidence. PostgreSQL holds the queue; Ollama runs inference locally. [Architecture](architecture.md) covers requirements, security, code entrypoints and the database. [open-api.yaml](open-api.yaml) defines the HTTP contract.

The local-only Phase 2 smoke corpus and human-adjudicated scoring workflow are documented in the [Phase 2 benchmark guide](docs/evaluation/phase2-benchmark.md). Its small fixture set is not evidence of general precision or recall and does not change the deployed image.

## Current validation and rollout

Status as of 2026-12-03:

- **Running locally:** `mcp-api-gateway:review-20261203.6` (image `sha256:356f02c2d8a31391d12d336c5573b6e33daf319bd1b4bbc762b75d502d159b37`; `mcp-gateway`, `api-gateway` and `agent-worker` healthy) with `gpt-oss:20b` (low) as primary and verifier, `REVIEW_MODE=verified`, `REVIEW_EXECUTION_MODE=phase-separated`, `REVIEW_FILES_PER_BATCH=1`, `REVIEW_DISCOVERY_PASS=context`, `REVIEW_INVESTIGATION=false` and the **`recall` publication gate**. The worker and Ollama runtime are configured for 32,768 tokens; primary and recovery output limits are 8,192 and 12,288 tokens, and verifier output is 4,096 tokens. External inference is disabled. The owner chose recall over precision: a missed real defect is worse than a false positive, because the fixing agent triages every comment. The verifier's model verdict, citations, or lexical overlap alone cannot establish refutation. A candidate is marked verified only when its semantic outcome is supported and pinned evidence checks pass; unresolved or unavailable outcomes remain published as `publishedUnverified` under `recall`. No independent factual-counterevidence adjudicator is configured in production, so disputed model decisions remain unresolved rather than suppressing candidates. A primary claim whose quoted code still does not match the diff after the structured retry cannot be posted inline; it is listed in the summary under "Findings without a verified diff line" (`unanchoredCandidates`) instead of being dropped. Expect false positives (the previous image published three on the UI PR). **Reviews never block merges:** inline reviews are posted as `COMMENT`, and the `MCP PR review` check is disabled in the local deployment (`GITHUB_CHECKS_ENABLED=false`). If checks are re-enabled, they are advisory: any non-passing result is reported as `neutral` unless `REVIEW_CHECK_BLOCKING=true`. If a repository ruleset still requires `MCP PR review`, remove that requirement, because a required check that is never reported keeps PRs waiting. This configuration is backed by a small offline sample only, and one model in both roles does not provide independent judgment. The first live round (F1, earlier image with `qwen3:14b`) retained no findings and all three `MCP PR review` checks failed on incomplete coverage.
- **GPU and memory placement (verified 2026-12-03):** The local Compose GPU override exposes one NVIDIA GPU to Ollama; layer placement is automatic. At a 32,768-token context, `ollama ps` reported GPT-OSS 20B as `100% GPU` and Qwen3.5 35B as `2% CPU / 98% GPU`, demonstrating mixed placement when the larger model does not fit entirely in VRAM. CPU placement uses host memory and can be slower; inference can still fail if system RAM is also exhausted. These are hardware-placement checks, not semantic-quality results.
- **Live round on `review-20261130.2` (2026-12-01, `agreement` gate):** api-gateway head `884afd46`: 22/22 files analyzed, 0 partial, 0 published, 6 refuted, 3 withheld (audited: the duplicate-schema and V2 claims are false), check passed. service head `100d31fc`: 1 partial of 33 eligible (verifier response could not be validated), 0 published, 3 refuted, 5 withheld, check failed. ui head `a623913a`: 1 partial (same cause), 18 excluded by policy, **3 published findings, all false positives** (a `UrlTree` guard redirect, a `nextMonthStart` method defined in the same file, and an explicit route redirect), check failed. GPT-OSS as verifier therefore does not prevent false publications on real PRs; the offline 0/8 result did not generalize. `context-unavailable` affected 16 of 35 gateway batches.
- **Deployed source:** Changes after `6083c04` add an opt-in contextual discovery pass and candidate-scoped recovery. Each primary candidate is validated separately; one structured retry covers only the rejected candidates, and valid candidates continue to verification. Missing or invalid verifier decisions are retried once for the affected indexes only; existing valid decisions are never re-asked or overturned. Candidates still unresolved leave their files partial, except under the `recall` gate, where they are published or listed in the summary. A failed discovery pass keeps the first-pass findings, which are still verified, and marks the affected files partial. Lookups that discovery used are re-executed against the pinned head for the verifier. Model-supplied candidate IDs are not trusted as lifecycle keys; only validated frozen replay adapters can preserve recorded IDs. Structured Ollama 0.40.16 HTTP 400 context-overflow messages, including the observed `request (N tokens) exceeds the available context size (M tokens)` form, enter the existing adaptive resegmentation path with requested/available counts and the original provider message preserved; unrelated 400 errors remain explicit provider failures. Test executions record pre/post dirty worktree fingerprints, relevant untracked source hashes and isolated Maven/XML evidence. The latest full PostgreSQL-backed verification passed 311 tests with zero failures, errors or skips, including nine PostgreSQL tests.
- **Earlier offline quality:** With the same frozen candidates (five true and eight false) and investigation disabled, `gpt-oss:20b` (low) retained 4/5 defects in both runs, versus 3/5 and 4/5 with `qwen3:14b`. Neither retained a false finding. GPT-OSS low was then selected and is now deployed as verifier. The earlier end-to-end replay, with candidates generated afresh, retained just 1/5 defects. An empty result is not an approval.
- **Corrective source state:** The verifier contract separates structural evidence validity, semantic outcome and publication disposition. Word overlap and a model's disputed verdict cannot refute a claim; only independently established counterevidence can. A supported result requires pinned evidence validation, while unresolved and unavailable results remain unverified under `recall`. Ollama requests place `truncate:false` at the request root. On Ollama 0.40.16, a 40,067-token request with a 32,768-token context was rejected with HTTP 400 rather than truncated. Changed files outside a review batch can be pinned as supplemental dependencies without transferring primary review ownership. One saved-response replay of the frozen 11-candidate corpus retained all five genuine and all six false candidates as unresolved and published-unverified; zero were supported, refuted or unavailable, and there were zero technical coverage failures. Retaining candidates under recall is not evidence of semantic improvement. Production has no configured independent factual-counterevidence adjudicator. The historical replay used a `qwen3:14b` request with `num_predict=1536` against saved `gpt-oss:20b` responses with `num_predict=4096`; that execution remains unchanged and its mismatch is preserved in its manifest. The harness configuration now matches the reviewed production verifier budget and reasoning settings. Its intentional differences—loopback fake provider with no inference and discovery disabled because no discovery responses were saved—are recorded per corpus run. No replay was rerun for these configuration changes. The replay's raw requests, responses, hashes, source snapshots and adjudications remain preserved locally in an ignored, access-restricted directory.

### Offline discovery experiment

The follow-up used GPT-OSS low in both roles, the `agreement` policy and no verifier investigation. Both configurations generated fresh candidates; the contextual variant added a discovery pass before verification. R1 covered the five defect/fixed pairs, two decoy cases and two new defect/fixed pairs (16 cases). The two new pairs have executable oracles: defective code fails and corrected code passes. The later runs used only four decisive pairs (eight cases), not the full cohort. Final explanations were checked against behavior, not proximity to a changed line.

| Evaluation | Baseline: defects retained / incomplete reports | Contextual: defects retained / incomplete reports | Baseline / contextual elapsed seconds | Baseline / contextual model calls |
| --- | --- | --- | --- | --- |
| V1 full R1: 7 defects, 9 controls | 1/7 / 1 | 1/7 / 5 | 205 / 385 | 50 / 92 |
| V1 repeat: 4 defects, 4 controls | 3/4 / 0 | 0/4 / 4 | 88 / 182 | 24 / 47 |
| V2: 4 defects, 4 controls | 3/4 / 0 | 1/4 / 2 | 80 / 118 | 25 / 39 |

No finding was retained on a control case in these runs, but models did accuse control changes before withholding or failing validation. V1 repeated existing allegations; the verifier then omitted decisions for some multi-candidate batches. V2 supplies existing findings to the discovery model, but still failed on invalid lookup-plan responses and withheld defects whose callers were absent from the verifier's context. Final retained explanations described the defects correctly; some internal short claims still misstated impact magnitude or direction.

**Frozen first pass (after candidate-scoped recovery and discovery handoff).** To isolate the extra pass, both arms replayed the same recorded first-pass candidates (`baseline-v2-r1`) on the four decisive pairs. Only the discovery pass and its handoff to the verifier differed.

| Arm | Defects retained | Controls with a published finding | Incomplete reports | Elapsed seconds |
| --- | --- | --- | --- | --- |
| Without discovery | 3/4 | 0/4 | 0 | 78 |
| With discovery and handoff | 4/4 | 2/4 | 3 | 98 |

The added defect (session TTL) was a first-pass candidate, supported once the discovery lookups reached the verifier. Both control findings were new discovery proposals and were checked as false: a claimed uncaught `T008Error` that the handler maps to its own status, and a correct dollars-to-cents conversion that the executable oracle accepts. The three incomplete reports came from an unreadable discovery response after both discovery calls completed; their first-pass findings were preserved and two were published. This is a single run.

**Separating context from new proposals (A/B/C).** The three arms replayed the same first-pass candidates, and B and C reused the same recorded lookup plans (`REPLAY_FROZEN_LOOKUPS`), so they received identical verifier context. A: no extra context; B: discovery lookups handed to the verifier, no new candidates (`REVIEW_DISCOVERY_PASS=context`); C: the same lookups plus new discovery proposals. Two rounds; the verifier is the only live model in A and B.

| Arm | Defects retained (R1 / R2) | Control findings (R1 / R2) | Incomplete reports | Elapsed seconds (R1 / R2) |
| --- | --- | --- | --- | --- |
| A: frozen candidates only | 3/4 / 2/4 | 0 / 0 | 0 | 45 / 36 |
| B: plus discovery context | 4/4 / 3/4 | 0 / 0 | 0 | 51 / 46 |
| C: plus new proposals | 4/4 / 4/4 | 1 / 0 | 0 | 96 / 91 |

B retained the session-TTL defect in both rounds; A withheld it in both. B's one loss (R2, UI loading) was a validation loss: the verifier supported it and its independent evidence was publishable, but the `agreement` gate withheld it because the verifier labelled the claim nature `other` instead of `runtime`. C's control finding claimed that an Ajv validator throws on `undefined`; it returns `false`, so the finding is false. C roughly doubles elapsed time and calls. The recorded plans hide one cost of live B: obtaining a valid plan took two attempts for one of eight cases, and an invalid plan leaves that file partial.

**No repeatable end-to-end gain was demonstrated for new discovery proposals, which published known false positives on controls. Context-only discovery (B) is the more promising direction but is based on two rounds of four pairs.** The extra pass remains disabled, and F2 is preserved. These are small stochastic fixture evaluations, not a general precision/recall estimate or evidence that different hardware is required. Earlier family-rule labels are not treated as an individually audited gold standard. Elapsed times sum each report once; candidate counts do not multiply shared inference time.

## How the orchestrator works

The application controls the review loop. It pins the PR's base/head commits and destination branch, inventories changed files and patch segments, prepares bounded related-file context from pinned content, and groups related changes into bounded semantic review units. The model can request scoped lookups during verifier investigation but cannot invoke repository tools directly, execute PR code, publish results or approve a merge.

```mermaid
flowchart TD
    Request[API or authenticated webhook] --> Queue[(Durable job queue)]
    Queue --> Snapshot[Revalidate pinned snapshot]
    Snapshot --> Context[Prepare bounded pinned changed-file context]
    Context --> Plan[Group related changes and split oversized patches]
    Plan --> Loop[Review next bounded segment]
    Loop --> Audit[Audit zero-candidate output]
    Audit --> Discovery[Optional contextual discovery pass]
    Discovery --> Stage[Record primary candidates and coverage]
    Stage -->|More work| Loop
    Stage -->|Primary phase complete| Verify[Verify candidates when enabled]
    Verify --> Map[Merge results by file]
    Map --> Summary[Synthesize PR summary]
    Summary --> Publish[Reconcile comments and complete check]
```

1. Persist and deduplicate an eligible open, non-draft snapshot. The worker claims it with a renewable lease and starts the GitHub check when enabled.
2. Prioritize code, then configuration, tests and documentation. Build relationship hints from the changed-file inventory and pinned context; new files supply their added patch and modified files supply the before/after diff.
3. Group related changed files into bounded semantic units. Relationships currently include heuristic Java imports/packages/test names and TypeScript/JavaScript relative imports/test names; they are not confirmed dependency graphs. Split large units without dropping changed lines, preserving coordinates and nearby overlap.
4. Run primary review, zero-candidate audits, candidate repairs and optional contextual discovery for each planned unit. Malformed JSON gets at most one same-role retry. In verified mode, each candidate's evidence and claim are validated separately. Rejected candidates get one structured retry that names only them; candidates still invalid are recorded under `unrecoveredCandidates` and leave their file partial, so the check cannot pass; a batch that loses all its candidates is `invalid-primary-withheld`. Explicit documentation, test and lockfile-only batches may skip the clean audit. All calls and retries share the call/deadline budget.
5. In verified mode, `REVIEW_EXECUTION_MODE=phase-separated` (the default) completes primary work across all units before verification starts; `per-batch` retains the legacy interleaving. The verifier receives the pinned change and each candidate's file, line, exact evidence and concise defect claim, excluding the primary explanation and proposed severity. With the default `agreement` gate, the models must agree on the claim classification. Multiple-occurrence claims require two distinct matching full lines in the pinned head, including the candidate line; a runtime claim also requires pinned code evidence and a causal explanation. These checks do not prove scope, causality or correctness. Refutations with validated counter-evidence and unproven judgments are both withheld and reported separately. Neither makes a file partial by itself; technical verification failures do. Every verification call also shares the review budgets.
6. Merge accepted findings, behavioral descriptions and coverage into `fileReviews`. Each file and the PR receive the highest accepted severity; incomplete coverage is tracked separately.
7. Synthesize the behavioral overview and change bullets. Invalid overview JSON/content gets one retry. Failed synthesis remains explicit; internal model control text is not published as prose.
8. Save the report, reconcile the owned summary and inline comments, finish the check, then record the terminal job state. A changed snapshot cannot receive a passing current review.

In verified mode, `promptVersion` appends `+claim-classification-v1` to the underlying review profile version; `verification.primaryClassificationVersion`, `verification.promptVersion` (`candidate-verifier-v1`) and `verification.contractVersion` (`candidate-verification-v2`) separately identify the classification prompt, verifier prompt and evidence contract. Single-mode prompt versions are unchanged.

Deleted-line findings carry an explicit base-side SHA, original line and exact evidence instead of a fabricated head coordinate. GitHub can publish them on the LEFT side of the diff; where inline deletion comments are unavailable, the saved report and summary retain the validated finding.

Verified mode may correct a primary candidate's incorrect positive line coordinate only when the unchanged quotation matches one complete added line in the supplied segment of the same file. On GitHub, leading/trailing whitespace differences are allowed, but the exact selected line must occur at that coordinate in the pinned head and there must be exactly one matching line in the entire head after the same whitespace comparison. Other platforms retain literal matching. A quotation that is a fragment of the originally cited head line is not repaired. The original quotation and coordinates are retained in the report, and the corrected candidate still requires verification. A repair rejected for mismatch or ambiguity uses the structured retry above; failure to retrieve required pinned evidence is a technical failure. For large GitHub files, an integrity-checked blob scan can prove uniqueness without returning the file; it does not prove a defect or turn excerpts into complete file context.

The [architecture's loop and sequence diagrams](architecture.md#detailed-review-orchestrator) document branch conditions, budgets, data maps, publication order and recovery. The loop is bounded, not an autonomous recursive agent. One worker/model inference is active by default; queued jobs wait their turn. More files and additional passes can take several minutes or longer.

`GET /api/reviews/{jobId}` returns nullable `progress` independently of the final `report`. Progress identifies the model role, current files, call state/counters and last activity, without code or prompts. Counters count model requests rather than files, and a returned response can still fail validation. A running job can have a null report until analysis ends. Progress is not a per-file resume checkpoint: an interrupted analysis restarts after lease recovery. A duplicate POST reuses the snapshot job; explicit administrative `reanalyze` is required to recompute a terminal result.

Inference attempts record the files in their input for per-file call and timing analysis; a shared batch must not be counted as exclusive time for every file. When Ollama reports model loading time, an attempt includes `modelLoadMillis`. This measures Ollama's reported load duration, not GPU swapping; unavailable values are omitted.

Job state and merge outcome are different. `succeeded` means a complete analysis was published. The bot only comments on candidates that pass the publication gate. When checks are enabled, `MCP PR review` is advisory by default: HIGH/CRITICAL findings, incomplete coverage or report errors complete it as `neutral` (merge allowed) instead of `failure`; set `REVIEW_CHECK_BLOCKING=true` to restore failing conclusions. LOW/MEDIUM findings remain recommendations. No review result proves that the code is correct.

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

PowerShell:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\Test-Project.ps1
```

Initialize the environment before running tests, even if you are not starting the application. The test command runs the whole suite with real PostgreSQL; database tests use disposable schemas. Each execution gets an ignored `reports/tests/<execution-id>/` directory containing the complete Maven output, Java/Maven versions, timestamps, and only that execution's Surefire XML. Pre- and post-execution fingerprints record the commit, full Git status, tracked diff hash, and hashes of relevant untracked source inputs; `execution.json` flags evidence as potentially inconsistent if those fingerprints change. Totals are computed from those isolated XML files, never aggregated from stale reports. Live review reports are also in PostgreSQL and `reports/job-*.json`. Runtime logs include job IDs and MCP routing decisions.

The frozen verifier response replay is opt-in via `scripts/Replay-FrozenVerifier.ps1`; it is not part of normal test discovery. It preserves private evidence under ignored `reports/phase3/semantic-replays/<execution-id>/` with access restricted to the current user and SYSTEM. It uses saved responses through a local fake provider and does not invoke a model. The replay captures an allowlisted configuration snapshot from the running `agent-worker` without recording secrets, compares the harness against that snapshot, and marks frozen-primary generation settings as inactive. To capture a standalone snapshot, run `scripts/Capture-WorkerConfig.ps1`.

After validating a change, check this README and the [architecture](architecture.md) against the implementation and verified deployment state. Update both as needed before committing and pushing.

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

[Historical live GitHub validation](docs/evaluation/detailed/README.md) records the three management-massage PRs, the earlier release profile, real publication checks and failures retained during development. See [current validation and rollout](#current-validation-and-rollout) for the later deployment and offline results.

Zero-candidate executable batches receive a second correctness pass before producing a clean result. Documentation-only, test-only and lockfile-only batches may skip this pass; malformed or unknown context keeps it enabled. Local audit defaults are `CLEAN_AUDIT_THINK=medium`, `CLEAN_AUDIT_CONTEXT_LENGTH=32768` and `CLEAN_AUDIT_OUTPUT_TOKENS=8192`. An Ollama audit that reaches its output limit gets one retry with `think=low`, unless the audit already uses `low`. After that first output-limit event, `clean-review-audit-v4` uses the lower-thinking audit for the remaining eligible batches in that review; the report records the adaptation and low-risk skips. The retry uses the same model, schema, pinned input and shared call/deadline limits; both attempts count toward usage. A failed retry produces partial coverage. A clean audit is a separate pass, not an independent model, and does not guarantee that all defects are found.

The coverage update defaults to one file per batch, 100 batches, 300 model calls and a 3,600-second total inference deadline. With a 32,768-token runtime and a 1,024-token margin, the theoretical input allowances are 23,552 tokens with an 8,192-token output reservation and 19,456 with a 12,288-token recovery reservation. Serialized UTF-8 bytes are a separate transport limit. The current estimator divides serialized bytes by three; it is not an exact tokenizer or a validated model-specific upper bound, so safe admission for arbitrary inputs remains unproven. Relevant changed source/configuration files are delivered in the pinned batch before optional dependencies. Reviews can take longer and use more memory than the previous 8,192-token/four-batch configuration. Single-file calls prioritize coverage and do not imply a comprehensive cross-file dependency analysis.

Patches exceeding one input budget are split at diff lines, retaining original line coordinates and up to three lines of overlap. Adjacent hunks and slices are packed back into bounded contexts, so a 26-hunk file does not imply 26 model calls. Code is queued before configuration, tests and documentation. A file is analyzed only after all its segments produce validated output; failures and unreviewed tails keep coverage incomplete. `patchSegments` and warnings disclose split files because cross-segment interactions may be missed. Unsupported diffs, individual lines exceeding the budget, binary/truncated platform patches, and exhausted budgets remain pending. Published comments group the pending reasons and include the first three inference/validation errors.

Set `APP_IMAGE_TAG` in `.env` to keep a named local build, then run `docker compose up -d --build --wait mcp-gateway api-gateway agent-worker`. Manual requests for the same pinned PR snapshot are deduplicated; a new commit creates a fresh review job. To explicitly recompute a terminal job at the same snapshot, first save its API result, then run `docker compose exec -T agent-worker java -cp '/app/mcp-api-gateway.jar:/app/lib/*' com.prreview.tools.QueueAdminCli reanalyze JOB_UUID`. Reanalysis replaces that job's saved report and updates its existing bot comment. Jobs not explicitly reanalyzed retain their historical results.

Ollama receives the same recursively ordered schema in its prompt and native format constraint, making schema serialization stable across JVM processes. Malformed JSON in primary/audit/verifier output receives one retry through `JsonRetryModel`; `jsonRetries` records recovery or failure, and both calls count toward shared limits. This does not repair findings or relax exact evidence checks.

Detailed reviews use `review-detailed-v2`: each analyzed file or patch segment supplies a behavioral change description alongside correctness findings. Findings also separate a concise defect claim for blind verification from their supporting explanation. A separate bounded synthesis call produces the PR overview and change bullets from those descriptions. Prose containing internal model control markers is rejected; an invalid overview gets at most one retry under the same call/deadline limits. `fileReviews` retains coverage, descriptions, validated findings and the maximum severity for each file. `overallSeverity` is computed deterministically as the highest finding severity across all files (`NONE`, `LOW`, `MEDIUM`, `HIGH`, `CRITICAL`); incomplete coverage is tracked separately. Published summaries show the assessment, overview, severity counts, pinned code links, per-file descriptions and coverage limitations. The file table includes more than 50 files when the comment fits; platform-length limits can shorten the presentation, while the API report keeps the complete map. Findings explain their trigger, expected/actual behavior, impact and a grounded correction. GitHub publication also creates inline COMMENT review threads at validated added lines; stable owned markers reconcile retries on the same commit. A finding no longer retained on that same revision is labeled as withdrawn in its existing thread. Set `GITHUB_INLINE_COMMENTS_ENABLED=false` to disable inline publication. These assessments do not constitute an approval. Automatic resolved/newly missed issue tracking between revisions is not implemented.

Optional GitHub check reporting is disabled by default and in the local deployment. To enable it, grant the App **Checks: read and write**, accept the installation permission update, set `GITHUB_CHECKS_ENABLED=true` in `.env`, and recreate the worker with `docker compose up -d agent-worker`. The worker starts an `MCP PR review` check on the pinned head commit before analysis. It concludes `success` only for a complete, current, fully enumerated review with all files analyzed or excluded by policy, no errors or rejected findings, completed verification when enabled, and no HIGH/CRITICAL findings. Any other result, including unexpected failures, concludes `neutral`, which GitHub treats as passing, unless `REVIEW_CHECK_BLOCKING=true`, in which case it concludes `failure`.

Publishing a check alone does not enforce merge policy; the owner currently does not want merges blocked, so do not require `MCP PR review` in rulesets. If blocking is wanted again, set `REVIEW_CHECK_BLOCKING=true` and, in each target repository's **Settings â†’ Rules â†’ Rulesets** or branch protection settings, require `MCP PR review` from this GitHub App on the destination branches (for these repositories, `develop` and `main`), require the branch to be up to date, and configure bypass/admin behavior to match the desired policy. Preserve existing required checks. [GitHub requires a recent successful, skipped or neutral completion](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks) before a check is available as required. A configuration-only neutral check may register the integration on the destination branch; it must explicitly state that it did not review code and must not replace the real result on an open PR head. Both the App configuration and its installation must include Checks permission. No remote protection rule was changed by this update; the local App token lacks Administration permission. Enabling Checks does not itself grant Administration permission. Repository visibility and GitHub plan may limit rule availability.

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
REVIEW_EXECUTION_MODE=phase-separated
OLLAMA_MODEL=gpt-oss:20b
OLLAMA_THINK=low
VERIFIER_PROVIDER=ollama
VERIFIER_MODEL=gpt-oss:20b
VERIFIER_THINK=low
VERIFIER_OUTPUT_TOKENS=4096
REVIEW_INVESTIGATION=false
REVIEW_DISCOVERY_PASS=context
REVIEW_PUBLICATION_GATE=recall
CLEAN_AUDIT_THINK=low
CLEAN_AUDIT_OUTPUT_TOKENS=4096
GITHUB_CHECKS_ENABLED=false
EXTERNAL_INFERENCE_ENABLED=false
```

The verifier reuses the primary model in a separate call with its own prompt and context. This avoids model swaps and was more accurate and about 5.5 times faster than `qwen3:14b` in the offline comparison, but errors can be correlated. A different verifier model can reduce correlated errors but adds load/swap latency when only one model is resident. Keep the GitHub App/installation permissions and required branch checks configured before enabling Checks. Pin a built image using `APP_IMAGE_TAG` and recreate the three Java services after settings change.

Set `OLLAMA_MODEL`, `OLLAMA_THINK`, `OLLAMA_CONTEXT_LENGTH` and `REVIEW_OUTPUT_TOKENS` in `.env`. `REVIEW_PROMPT_PROFILE=original` is the retained default; `calibrated` explicitly adds severity definitions for experiments. The worker and regression tool both receive that setting. `REVIEW_MODE=verified` enables a second pass over existing candidates using `VERIFIER_MODEL` (default `qwen3:14b`; download with `docker compose exec ollama ollama pull qwen3:14b`). `REVIEW_EXECUTION_MODE=phase-separated` (the verified-mode default) completes primary discovery, clean audits and candidate repairs across all planned units before verifier calls; `per-batch` retains legacy ordering. If a reasoning-enabled Ollama verifier exhausts its output limit, it gets one fallback attempt with `false` requested thinking and the larger recovery allowance. Ollama capabilities resolve that setting; GPT-OSS resolves it to low reasoning, not disabled reasoning.

The verifier receives the complete pinned head file when it fits. Otherwise, it gets numbered neighborhoods around candidate lines before optional symbol excerpts, with declarations taking priority over references. Changed relative imports and matching operations from changed OpenAPI JSON contracts can supply additional context. For GitHub contracts above the 128,000-byte file-read limit, matching operations and local component references come from integrity-checked excerpts, not a complete document. Partial excerpts cannot establish absence; missing related context is flagged. Missing required candidate context remains a technical failure. See the [verification architecture](architecture.md#audit-verification-and-summary) for coordinate rules and limits. Repository reads use MCP; inference calls the provider directly.

External inference requires explicit enablement, a repository allowlist and a positive campaign budget; it is disabled by default. Keep private code local unless you explicitly authorize its transmission. Model findings require human judgment; this service does not approve or merge changes.

`REVIEW_INVESTIGATION` (default `true`, GitHub only) adds one short model call per verified batch before judgment to request bounded lookups. The application executes up to six lookups: literal searches across indexed text files of the pinned head tree, including unchanged files, or reads around a line. Results share the verifier input budget. Investigation does not discover defects that the primary missed. Set it to `false` to use only the diff and the context the application gathers directly. `REVIEW_PUBLICATION_GATE` selects when a supported candidate is retained: `agreement` (default) requires matching classifications and class-specific evidence; `evidence` requires a concrete trigger, execution path and effect plus verified evidence on a different pinned line; `recall` (deployed) publishes every validated primary candidate unless the verifier refutes it with validated pinned counter-evidence, including when the verifier is uncertain, omits a decision or fails technically, so verifier failures no longer leave files partial; a primary claim that cannot be anchored to a diff line after its retry is listed in the summary instead of leaving its file partial. The report records both the evidence-gate result and the actual outcome. In one offline run with `qwen3:14b`, the evidence gate would have accepted a false HIGH finding withheld by the agreement gate.

`REVIEW_DISCOVERY_PASS` (`false` by default, `context` or `true`; GitHub only). `context` plans and runs the pinned lookups and hands them to the verifier, but adds no candidates. If those lookups cannot be planned or do not fit the request budget, the batch is recorded as `context-unavailable` with a report warning and is verified with the standard context; coverage is not reduced, because no candidates are lost. `true` enables the separate experimental discovery pass before verification. It uses the primary model and reasoning settings to plan up to six pinned-tree lookups about changed contracts, callers and conditions, then reviews the enriched change for additional defects. It runs even with existing candidates, supplies them as `change.existingFindings` to avoid asking for the same bugs again, preserves them in a successful merged output, and sends new candidates through the same verifier and publication policy. Only exact duplicate proposals are removed; distinct claims are not discarded just because they cite the same line. Retrieval, model and output failures remain explicit: the batch is recorded as `failed-initial-findings-preserved`, its files become partial, and the first-pass findings are still verified. Lookups included by discovery are re-executed against the pinned head and placed in the verifier's context, even with `REVIEW_INVESTIGATION=false`. Reports retain first-pass candidates, additional proposals and lookup diagnostics under `discoveryPass` (`contextual-discovery-v2`). With `REPLAY_FROZEN_REPORT`, the recorded first pass is replayed and only the discovery pass is live, which isolates its effect. `REPLAY_FROZEN_LOOKUPS` also reuses the lookup plans (`plannedRequests`) recorded in an earlier report, so compared arms re-execute identical lookups without a planning call. The deployed profile uses `context` with GPT-OSS low as verifier; `true` stays off because new proposals produced false findings in the A/B/C comparison. A live `context` run whose lookup plan is invalid leaves that file partial (there is no plan-only retry). Reusing the same model for both roles does not provide independent judgment.

The Ollama primary, clean-audit and overview roles share a resident 32K runtime context to avoid reloading the same weights between calls. The primary planner enforces its own token allowance and the provider's admission limit separately from the transport-byte limit. The pinned GPT-OSS profile uses O200K with a fixed overhead; other models use a conservative byte-based fallback. These estimates are not a general proof against truncation for arbitrary models and templates. When available, bounded relative imports, including multiline imports, and Angular templates from the pinned head are included as optional context; omissions are recorded and changed patches take priority. If the verifier request exceeds its budget, optional primary file contents and dependencies can be removed in stages, with each omission recorded; changed patches and candidate evidence remain mandatory. Job status includes persisted progress with the current role/files, call state, call counters and last activity, without prompt/code content. Progress resets on a new attempt; interrupted model analysis is restarted rather than resumed from an individual file checkpoint. Known binary images with no textual diff are explicitly excluded from source-code review, while missing source patches remain pending.
