# Repository delivery instructions

For every completed work item in this repository, regardless of whether its
acceptance criteria pass, make a delivery attempt that includes:

1. Commit the task's changes on the current working branch and push that branch
   to its configured GitHub remote.
2. Create and push a new version tag. Use a unique version for each delivery;
   keep the Git tag and Docker image tag aligned with the repository's existing
   `review-YYYYMMDD.N` image-tag convention.
3. Build a new, immutable `mcp-api-gateway:<version>` image and update the
   locally running Java services (`mcp-gateway`, `api-gateway`, and
   `agent-worker`) to use that exact image. Wait for startup and verify service
   health before reporting deployment success.
4. Report the commit, pushed branch, version/tag, image identifier, local
   deployment result, and validation results. Never describe a failed or
   blocked operation as successful.

Do not silently include unrelated pre-existing work in a commit. Inspect the
worktree first and commit only changes belonging to the delivery; preserve and
report unrelated changes. Do not overwrite ignored local configuration such as
`.env` to select an image tag; use a per-command override or another
non-persistent mechanism.

The required local publication is not permission to deploy remotely, publish
to an external image registry, modify production databases, or post live PR
comments. Recreate only the Java application services; do not remove or reset
database/model volumes or perform destructive Docker cleanup.

Attempt the delivery steps even when tests or acceptance criteria fail, and
report failures accurately. Do not deploy an image if it cannot be built or
would knowingly break the running service. In that case, keep the work and
version state explicit, report the blocker, and do not claim the delivery or
local deployment is complete.
