# Detailed GitHub PR review validation

Date: 2026-11-28. Scope: the three existing private GitHub PRs below, using actual repository data, local inference and native GitHub publication. Unit fixtures are separate from this live validation.

| Repository / PR | Pinned head |
| --- | --- |
| [management-massage-api-gateway #12](https://github.com/cleisommais/management-massage-api-gateway/pull/12) | `65244a5fbaf5aafbdda98d4da1c002ff949cabfc` |
| [management-massage-service #12](https://github.com/cleisommais/management-massage-service/pull/12) | `4be23132d1b5abd06e63ed05f9a3e536e55f41ba` |
| [management-massage-ui #12](https://github.com/cleisommais/management-massage-ui/pull/12) | `4ceea6079d183c30136cc6e603b5fea5c1b3ecf1` |

## Release profile

- Local image: `mcp-api-gateway:review-20261128.10`.
- Image digest: `sha256:660ff14a75688aa341e2e3e219e2663f29e6ac458db82d4277700cd8f46377c0`.
- Primary: `gpt-oss:20b`, low thinking; clean audit: low thinking, 4,096 output tokens.
- Candidate verifier: locally installed `qwen3:14b`, thinking enabled, 4,096 output tokens.
- One file/segment per batch; 100 batches, 300 shared model calls, 3,600-second session deadline.
- GitHub Checks and inline comments enabled. No external inference API was enabled.

The [architecture](../../../architecture.md#detailed-review-orchestrator) documents the implementation and loop; the [README](../../../README.md) explains operation. The machine-readable contract is [open-api.yaml](../../../open-api.yaml), version 0.2.0.

## Live checks

The validation submits real manual review requests, explicitly reanalyzes terminal snapshot jobs, and retains previous responses before replacing reports. A deduplicated POST alone is not counted as fresh analysis. Each analyzed revision is checked against the current PR head and base again.

Validation covers the complete file map, coverage/exclusion reasons, detailed overview, deterministic maximum severity, actual remote comment body and author, native check head/external job identity/conclusion, and inline-comment idempotency. Earlier findings no longer retained on the same head must be labeled accordingly. Repeating publication must not create duplicate inline threads.

Branch-rule verification reads `develop` from GitHub and checks that both `security` and `MCP PR review` remain required, with the latter bound to the review App. No actual merge is attempted. A configuration-only neutral check on the destination commit was used to register the integration for branch-rule selection; it does not approve an open PR head.

The release test suite passed **156 Java tests, zero failures/errors/skipped**, including the real PostgreSQL tests. Six Mermaid diagrams parsed successfully. The OpenAPI contract is validated against real HTTP responses, including authentication, input rejection, snapshot deduplication and job status.

## Failures retained during development

These runs are diagnostic history, not accepted clean reviews:

- Large patches initially turned individual hunks into too many calls. Adjacent bounded slices are now packed together; real 26-hunk files fit two planned inputs.
- A medium-thinking clean audit repeatedly exhausted its output budget. Adaptation now retains a second pass while switching subsequent audits in that review to the bounded lower-thinking strategy. The release profile explicitly selects low thinking.
- Real model output contained malformed JSON and internal control text in summary prose. Schema serialization is now stable across JVMs, malformed per-role JSON has one bounded retry, and overview validation/retry remains separate.
- Same-model candidate checking accepted unsupported claims about missing definitions, duplicate definitions and helper behavior. Pinned head context and declaration-first excerpts were added; the release profile uses a different local verifier. This is not an accuracy guarantee.
- A mixed batch with one invalid primary candidate previously bypassed verification for its other candidates. The release withholds that batch's candidates, preserves diagnostics and marks affected file coverage partial.
- A 50-row presentation cutoff omitted four files from the UI summary despite retaining them in the API report. The table is now bounded by comment length rather than that arbitrary row count.

Manual source inspection confirmed that several earlier claims were false: `CustomerOrigin` was defined, `convertStateError` throws, and the cited preview definition was not duplicated in the resulting file. Such proposals are not counted as successful defect detection. Earlier native failures and partial coverage are retained rather than presented as approvals.

Raw evidence is ignored under `reports/review-20261128.*/`, including status snapshots, published Markdown, model/provider usage, source captures and publication verification. Source code and credentials from those folders are not committed. Interrupted development runs can increase job attempts; an attempt count is not a count of model-quality failures.

## Measured semantic limitations

Live validation exposed unsupported claims even after location validation and a second model pass. The prior local run reported a 201/replay-header issue despite the operation documenting 200 as idempotent replay, and a caller-cancellation issue in a closed probe whose present calls did not supply cancellation signals. These are not counted as confirmed defects. Recorded-candidate diagnostics compared local verifier modes; they are diagnostic replays of actual model proposals, not substitutes for the fresh three-PR runs.

Providing the operation contract, using a different local model and enabling reasoning improve available context/control, but do not establish trustworthy semantic accuracy. A successful publication/schema check does not turn such proposals into human-validated findings. This release must not be presented as having demonstrated Copilot-equivalent review quality.

The final gateway run still accepted demonstrably unsupported claims: it described the inbound HTTP test server as HTTPS even though the pinned implementation imports `createServer` from `node:http`; its TLS options configure the upstream client. It also missed the existing transitive T009 -> T008 -> T007 startup validation. The final UI run described a normal multiline `<button ... >` opening tag as a stray template character and overlooked the configured prototype redirect. These examples show that correct source coordinates, mandatory location context and an independent local verifier are insufficient evidence of finding correctness. Accepted model findings remain proposals requiring human review.

## Interpretation

Publication correctness, review completeness and finding correctness are separate. A complete/succeeded job can still fail its merge check because of HIGH/CRITICAL findings. Disputed verification, rejected evidence, exhausted budgets and incomplete coverage fail the check. NONE means no accepted findings in that run, not proof that the code is bug-free.

The review is static: it does not execute the target PR's code. PNG assets without textual patches are explicitly excluded. This cohort does not establish defect recall, general model accuracy or parity with Copilot. Automatic resolved/newly-missed tracking across different revisions and durable per-file analysis resume are not implemented.

## Final live results

All three final reports were read back from GitHub. Their detailed summaries completed; analysis remained partial because candidate verification was incomplete or disputed. Native checks failed, and the required branch rules blocked merge. These are integration results, not semantic acceptance of the findings.

| PR | Files: analyzed / partial / excluded | Calls | Accepted proposals | Severity | Job / check |
| --- | --- | --- | --- | --- | --- |
| [api-gateway #12](https://github.com/cleisommais/management-massage-api-gateway/pull/12#issuecomment-7231073849) | 15 / 7 / 0 | 68 | 3 | HIGH | partial / failure |
| [ui #12](https://github.com/cleisommais/management-massage-ui/pull/12#issuecomment-7231127048) | 23 / 13 / 18 | 111 | 4 | HIGH | partial / failure |
| [service #12](https://github.com/cleisommais/management-massage-service/pull/12#issuecomment-7231102865) | 26 / 7 / 1 | 93 | 1 | MEDIUM | partial / failure |

Remote validation found zero publication/check identity failures and confirmed inline-comment idempotency in all three repositories. The final image is running locally; no external model API was enabled. Raw results are in `reports/review-20261128.10/live/verification.json` (ignored).
