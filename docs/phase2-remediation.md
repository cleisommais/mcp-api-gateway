# Phase 2 implementation report

December 2, 2026. Phase 2 extends the local, pinned PR-review pipeline while preserving the deterministic protections delivered in Phase 1. Changes are in the working tree and are **not deployed**. No live PR comments, external inference or paid inference were used.

## Before and after

| Area | Before | Phase 2 behavior |
| --- | --- | --- |
| Changed-file context | Primary review was organized around bounded files/patch segments, with context gathered during later investigation. | Before primary discovery, the worker prepares bounded context from the immutable changed-file inventory and plans semantic review units. Context and relationship provenance remain explicit and bounded by existing request and review budgets. |
| Cross-file relationships | Files could be processed separately even when a changed-file relationship was apparent. | Heuristic grouping recognizes Java package/import/test-name patterns and TypeScript/JavaScript relative imports/test-name patterns. These are prioritization hints, not confirmed dependency or call graphs. |
| Verified-mode scheduling | Candidate verification could run between primary batches. | `REVIEW_EXECUTION_MODE=phase-separated` completes primary discovery, clean audits and candidate repairs across planned units before verifying collected candidates. This is the verified-mode default. `per-batch` retains legacy ordering. |
| Deleted-line findings | The head-side finding model could not safely represent a defect anchored to removed code. | Findings carry an explicit base SHA, original base line, exact removed evidence and `evidenceSide=base`; no head coordinate is fabricated. GitHub supports LEFT-side inline comments. Current GitLab/Bitbucket paths preserve these findings in the report and summary. |
| Quality evaluation | Pipeline tests did not provide a stable, human-adjudicated quality comparison surface. | Four pinned local fixtures and a gold-identity scorer support replay and evaluation accounting. The scorer reports discovery, publication, verification, segment/dependency coverage, lifecycle, limitations and resources without claiming that mock tests establish semantic accuracy. |

Phase 1's candidate lifecycle, bounded generation/recovery, request-fit, deadline and pinned-retrieval safeguards remain in place. Phase 2 does not relax evidence validation or treat incomplete coverage as a clean review.

## Implemented behavior and limits

### Context and semantic batching

Changed files and patch segments are inventoried at the pinned base/head snapshot. A bounded preparation step gathers relevant context from changed files, then the planner forms review units using deterministic language-specific relationship hints. Large units still use coordinate-preserving patch segmentation; existing per-request and job-wide call, batch and time limits apply. Segment outcomes and relationship provenance are recorded rather than implying full repository coverage.

The planner is intentionally heuristic. It is not a compiler, call graph or verified dependency resolver. Broader OpenAPI/configuration, SQL/entity, Angular injection and general caller/callee dependency analysis remain unimplemented. Context preparation does not crawl or index the repository.

### Phase-separated execution

Verified mode uses `REVIEW_EXECUTION_MODE=phase-separated` by default. Primary discovery, zero-candidate audits, contextual discovery when enabled, and primary candidate repairs complete across planned units before verification starts. Candidate identities and lifecycle reporting are retained through failures. `per-batch` remains available for the previous interleaved schedule. Both modes use the existing shared call/deadline limits and publication policy.

### Base-side deletion evidence

Deleted-line evidence is represented with the validated base snapshot and original coordinate. GitHub review comments use the LEFT diff side. Where a platform cannot publish deletion-side inline comments, the validated finding remains in the saved report and summary. This does not turn a deletion into a head-side line or guarantee that every platform can publish an inline comment.

### Offline evaluation

The local-only corpus contains three tuning cases (single-file boundary defect, cross-file price-unit defect and a clean control) and one deletion-only authorization holdout. `GoldBenchmarkCli` scores human-adjudicated stable defect identities and requires explicit stage completion, candidate lifecycle, segment/dependency outcomes, limitations and resource counters. Zero-denominator metrics remain `null`.

The corpus is Java-only and deliberately small. It does not establish general precision/recall, model rankings or the requested quality thresholds. No real local-inference benchmark has been run; the holdout must remain separate from tuning. See the [benchmark procedure](evaluation/phase2-benchmark.md).

## Files changed

### Production code

- `src/main/java/com/prreview/agent/service/CandidateContext.java`
- `src/main/java/com/prreview/agent/service/CandidateVerifier.java`
- `src/main/java/com/prreview/agent/service/DiscoveryReviewer.java`
- `src/main/java/com/prreview/agent/service/ReviewEngine.java`
- `src/main/java/com/prreview/agent/service/ReviewService.java`
- `src/main/java/com/prreview/agent/service/SemanticBatchPlanner.java` (new)
- `src/main/java/com/prreview/domain/model/Finding.java`
- `src/main/java/com/prreview/platform/github/service/GitHubInlinePublisher.java`
- `src/main/java/com/prreview/platform/github/service/GitHubReviewPublisher.java`
- `src/test/java/com/prreview/tools/evaluation/GoldBenchmark.java` (test-scope scorer)
- `src/test/java/com/prreview/tools/evaluation/GoldBenchmarkCli.java` (test-scope CLI)

### Tests and fixtures

- Modified: `src/test/java/com/prreview/agent/service/CandidateVerifierTest.java`, `DiscoveryReviewerTest.java`, `ReviewEngineTest.java`, `ReviewServiceTest.java`, and `src/test/java/com/prreview/platform/github/service/GitHubReviewPublisherTest.java`.
- New: `src/test/java/com/prreview/agent/service/ReviewExecutionModeTest.java`, `SemanticBatchPlannerTest.java`, `src/test/java/com/prreview/tools/Phase2FixtureReplayTest.java`, `src/test/java/com/prreview/tools/evaluation/GoldBenchmarkTest.java`, and `Phase2CorpusTest.java`.
- New replay corpus: `fixtures/phase2/manifest.json` plus `single-array-boundary`, `cross-file-price-units`, `clean-positive-count`, and `deleted-authorization-check`.

### Configuration and documentation

- `.env.example` exposes `REVIEW_EXECUTION_MODE`.
- `README.md` and `architecture.md` describe the updated pipeline and scheduling.
- `docs/evaluation/phase2-benchmark.md` documents local replay, model-profile controls, adjudication and interpretation.
- `docs/phase1-remediation.md` now points to this report instead of stating Phase 2 has not started.

The pre-existing user changes in `compose.yaml` and the untracked root model benchmark files were not included in this implementation or altered.

## Verification

Focused phase-role sequencing tests reported 90 tests across eight suites, with zero failures, errors or skips. The full offline Maven test suite and verification then completed successfully:

```powershell
docker run --rm -v "D:\projects\mcp-api-gateway:/workspace" -v mcp-review-m2:/root/.m2 -w /workspace maven:3.9.11-eclipse-temurin-21 mvn -q -o test
docker run --rm -v "D:\projects\mcp-api-gateway:/workspace" -v mcp-review-m2:/root/.m2 -w /workspace maven:3.9.11-eclipse-temurin-21 mvn -q -o verify
```

Surefire reported 270 tests across 44 suites, zero failures, zero errors and nine skipped tests. The `verify` command exited successfully. `git diff --check` passed on the final worktree. Git emits CRLF-to-LF warnings for `ReviewEngine.java` and `DiscoveryReviewer.java`; there were no whitespace errors.

No deployment, image publication, database migration, live repository review or rollback was performed. External inference remains disabled in `.env.example`. The actual `.env` was not edited.

## Remaining work and operational status

- Implement broader OpenAPI, YAML/JSON configuration, SQL/entity and Angular dependency analysis, and non-heuristic caller/callee reasoning.
- Add coverage-aware independent-discovery triggers and comprehensive review-scoped caching/metrics where required.
- Run the documented paired local-Ollama evaluation, including repeated stochastic arms, resource measurements and the held-out deletion case only after tuning is fixed.
- Perform database-backed lease/concurrency validation and a deployment rehearsal before any rollout.

Until those steps are completed, quality targets are evaluation goals rather than demonstrated results. Since Phase 2 has not been deployed, there is nothing to roll back. If a later rollout is attempted, restore the previous pinned `APP_IMAGE_TAG` and recreate only the affected API/worker services; preserve the PostgreSQL volume and reports. Do not use `docker compose down -v`.
