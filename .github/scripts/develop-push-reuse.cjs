"use strict";

// A develop push made by GitHub's merge button has the parents (develop tip,
// PR head). When a pull_request CI run already passed for exactly those two
// commits, it tested the same merge tree with the same full develop scope, so
// the push can skip the module checks. See
// design/developer-workflows/validation-and-runtime-proof.md#develop-push-reuse.

const CI_PATH = ".github/workflows/ci.yml";
const CI_NAME = "CI — Validation";
const SHA = /^[0-9a-f]{40}$/;

async function findReusablePrRun(github, context) {
  if (context.eventName !== "push" || context.ref !== "refs/heads/develop") return null;
  const payload = context.payload || {};
  const sha = context.sha;
  if (!SHA.test(sha || "") || payload.forced !== false || payload.after !== sha) return null;
  const repo = context.repo;
  const { data: commit } = await github.rest.repos.getCommit({ ...repo, ref: sha });
  const parents = (commit?.parents || []).map((parent) => parent?.sha);
  if (commit?.sha !== sha || parents.length !== 2 || !parents.every((p) => SHA.test(p || "")) ||
      parents[0] !== payload.before) {
    return null;
  }
  const [base, head] = parents;
  // The merged PR whose merge commit is this push, based on develop.
  const { data: pulls } = await github.rest.repos.listPullRequestsAssociatedWithCommit({
    ...repo, commit_sha: sha, per_page: 10,
  });
  const merged = (pulls || []).filter((pr) =>
    pr?.merge_commit_sha === sha && pr.merged_at && pr.base?.ref === "develop" &&
    pr.head?.sha === head && pr.base?.repo?.full_name === pr.head?.repo?.full_name);
  if (merged.length !== 1) return null;
  const pr = merged[0];
  // A run started before the PR's last retarget may have used a stacked scope.
  // GitHub exposes manual and automatic base changes in issue events, not timeline events.
  const issueEvents = await github.paginate(github.rest.issues.listEvents, {
    ...repo, issue_number: pr.number, per_page: 100,
  });
  const retargets = issueEvents.filter((event) =>
    event?.event === "base_ref_changed" || event?.event === "automatic_base_change_succeeded")
    .map((event) => Date.parse(event.created_at));
  if (retargets.some((time) => Number.isNaN(time))) return null;
  const lastRetarget = retargets.length ? Math.max(...retargets) : 0;
  const title = `${CI_NAME} pr-${pr.number} base-${base} head-${head}`;
  const { data: runs } = await github.rest.actions.listWorkflowRuns({
    ...repo, workflow_id: "ci.yml", event: "pull_request", head_sha: head, status: "success", per_page: 20,
  });
  for (const run of runs?.workflow_runs || []) {
    if (run?.display_title !== title || run.conclusion !== "success" || run.head_sha !== head ||
        run.path !== CI_PATH || run.head_repository?.full_name !== `${repo.owner}/${repo.repo}` ||
        !(Date.parse(run.created_at) > lastRetarget)) {
      continue;
    }
    const jobs = await github.paginate(
      "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs",
      { ...repo, run_id: run.id, attempt_number: run.run_attempt, per_page: 100 });
    const gates = jobs.filter((job) => job?.name === "Validation Gate");
    if (gates.length !== 1 || gates[0].conclusion !== "success") continue;
    const step = (name) => (gates[0].steps || []).filter((s) => s?.name === name);
    const enforce = step("Enforce validation success");
    const preserve = step("Preserve successful required gate on metadata-only edit");
    // Only a run that validated the source itself, not a preserved metadata-only result.
    if (enforce.length !== 1 || enforce[0].conclusion !== "success" ||
        preserve.length !== 1 || preserve[0].conclusion !== "skipped") {
      continue;
    }
    return { runId: run.id, runAttempt: run.run_attempt, pr: pr.number, url: run.html_url };
  }
  return null;
}

module.exports = { findReusablePrRun };
