# Phase 3 measured results

The raw requests, responses and provider logs are retained locally under
`reports/phase3/behavior-context-corrective/`. They contain captured repository
source and are not published in this repository. The SHA-256 values below identify
the exact local artifacts without publishing their contents.

The Ollama runtime and planner used 32,768 tokens, with 8,192 initial output
tokens, 12,288 recovery output tokens and a 1,024-token margin. The resulting
maximum input allowances are 23,552 and 19,456 tokens respectively.

## Context comparison

Each baseline is a direct provider request with dependencies removed, not a
complete service run. Both pairs use the same pinned changed files and settings
within that pair. The models did not identify the reference defect in either arm.
The enriched service reports remained partial because of the one-call limit.

| Model and arm | Request bytes | Estimated input | Observed input | Dependencies | Request SHA-256 | Response SHA-256 |
| --- | ---: | ---: | ---: | ---: | --- | --- |
| GPT-OSS low, baseline | 39,271 | Not recorded | 9,652 | 0 | `c75e81fbca0c5a92e992e9be6b200f926df7b4ce5ba42e21e5a9308b02b3985c` | `afa07963fe46920ed21e6b86bf8af3b2616fb5c683c19fe47e68020f94b5ddef` |
| GPT-OSS low, enriched | 75,348 | 20,197 | 19,580 | 8 | `3746df292d61698d7646b592ce7327ff40777acd9197d884a9beb6d60f7ea5e5` | `2a2a360b6cd9f8a8eaeb1b77bf9186cd48751e68a5304221165c0ecade0768c3` |
| Qwen3.5 without thinking, baseline | 15,695 | Not recorded | 3,859 | 0 | `93df50faa4787000379f41837efac533b2c8c447d5abe3f9c0847f0a8f0cceea` | `75d8610b9432c43b0efc7470d4d3c86d7bb626b1b5aeb3b4895a041a305403b3` |
| Qwen3.5 without thinking, enriched | 21,549 | 22,573 | 5,371 | 1 | `0d31beb07a333d1e71e42dac8606defe048c76e18afded6eb50b5fb299bf7f89` | `a2b1b41fd94aa56ca3bcc8308e09e962177d80d6dfc9b6d93eb59d7e59b07199` |

GPT-OSS digest: `f38aa0c53da5f8c49d08c43a99df24ff53167fe68e24664a7777288e7656fdfe`.
Qwen digest: `72aac7c28be8ff9b81c2a270eb489c88e6d822a76ec0cb7bf34d965768848567`.
All four generations ended with `stop`; provider logs record `truncated = 0`.
The 20,000–23,000-token target was not reached, and the measurements do not
prove estimator safety for arbitrary inputs or templates.

## Verifier and controls

- The replanned Qwen verifier request observed 7,101 input tokens and preserved
  the candidate identity. The model supported the allegation; its independent
  semantic truth remains unestablished. Request SHA-256:
  `5856fee15c48251bfc0ca1f6cf15d7406d2cd66d9be0c3ae5757c8e63afc9c19`;
  response SHA-256:
  `fa0f5ce51edb18c8c7aefe269d252e511c28759c1670040a9d912908326da5ad`.
- On the corrected clean fixture, GPT-OSS and Qwen produced zero primary
  candidates; their full reviews remained partial because clean audits were not
  called. No false allegation was available for verifier comparison.
- The real historical corpus accounted for 38 of 38 identities in the tested
  service path, without duplicate identities. This does not imply semantic
  verification eligibility.
- The last full verification before deployment passed 294 tests, including
  nine PostgreSQL tests, with zero failures, errors or skips. The local Maven
  log SHA-256 is
  `4e3f0ad829fb2a859877b2f8296acde914ce66e9937e87b0f6777724746119ed`.
  No tests were run for the image build or deployment.
