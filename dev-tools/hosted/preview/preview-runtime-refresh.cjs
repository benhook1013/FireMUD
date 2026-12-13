"use strict";

// Live-API observer for completed PR-authored preview runs. The only input
// taken from the run is GitHub's PR association; everything else is re-read.
const { execFileSync } = require("node:child_process");

const SHA = /^[0-9a-f]{40}$/;

function candidatePullNumbers(run, owner) {
  const numbers = new Set();
  for (const pull of Array.isArray(run.pull_requests) ? run.pull_requests : []) {
    if (Number.isSafeInteger(pull?.number) && pull.number > 0) numbers.add(pull.number);
  }
  // GitHub can report an empty association, for example after the test merge
  // moved. The native workflow path then still names the PR merge ref.
  const path = /^\.github\/workflows\/preview\.yml@refs\/pull\/([1-9][0-9]*)\/merge$/.exec(run.path ?? "");
  if (numbers.size === 0 && path) numbers.add(Number(path[1]));
  return { numbers: [...numbers], headLookup: numbers.size === 0 && typeof run.head_branch === "string" && run.head_branch
    ? `${owner}:${run.head_branch}` : null };
}

function defaultEligibility(pull, repository) {
  try {
    execFileSync("python3", [
      "./dev-tools/hosted/preview/preview-eligibility.py", "--revalidate-deploy",
      "--expected-repository", repository, "--expected-head-sha", pull.head.sha,
    ], { encoding: "utf8", input: JSON.stringify(pull) });
    return true;
  } catch (error) {
    if (error.status !== 1) throw error;
    return false;
  }
}

function defaultImageTag(mergeSha, prNumber, baseSha) {
  return execFileSync("bash", [
    "./dev-tools/hosted/preview/resolve-preview-image-tag.sh", mergeSha, String(prNumber), baseSha,
  ], { encoding: "utf8", env: process.env }).trim();
}

async function observe({ github, context, core, isEligible = defaultEligibility, imageTag = defaultImageTag,
  wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms)) }) {
  const run = context.payload.workflow_run;
  const repository = `${context.repo.owner}/${context.repo.repo}`;
  if (run?.event !== "pull_request" || run.head_repository?.full_name !== repository) {
    core.info("Not a same-repository pull_request preview run; no dispatch.");
    return [];
  }
  const { numbers, headLookup } = candidatePullNumbers(run, context.repo.owner);
  if (headLookup) {
    const { data: pulls } = await github.rest.pulls.list({ ...context.repo, state: "open", head: headLookup, per_page: 10 });
    for (const pull of pulls ?? []) numbers.push(pull.number);
  }
  const associations = new Map((run.pull_requests ?? []).map((pull) => [pull?.number, pull]));
  const dispatched = [];
  for (const number of numbers) {
    // GitHub reports mergeable: null while it computes the test merge.
    let pull;
    for (let attempt = 1; attempt <= 3; attempt += 1) {
      ({ data: pull } = await github.rest.pulls.get({ ...context.repo, pull_number: number }));
      if (pull?.mergeable !== null || attempt === 3) break;
      await wait(5000);
    }
    if (pull?.number !== number || pull.state !== "open" ||
        pull.head?.repo?.full_name !== repository || pull.base?.repo?.full_name !== repository ||
        !SHA.test(pull.head?.sha ?? "") || pull.mergeable !== true || !SHA.test(pull.merge_commit_sha ?? "")) {
      core.info(`PR #${number} is closed, foreign, conflicted or not yet mergeable; no dispatch.`);
      continue;
    }
    if (!isEligible(pull, repository)) {
      core.info(`PR #${number} is not preview-eligible; no dispatch.`);
      continue;
    }
    let base;
    try {
      ({ data: base } = await github.rest.git.getRef({ ...context.repo, ref: `heads/${pull.base.ref}` }));
    } catch (error) {
      // A deleted base branch makes this candidate obsolete; other errors stay fatal.
      if (error?.status !== 404) throw error;
      core.info(`PR #${number} base branch ${pull.base.ref} no longer exists; no dispatch.`);
      continue;
    }
    const { data: merge } = await github.rest.repos.getCommit({ ...context.repo, ref: pull.merge_commit_sha });
    const parents = (merge?.parents ?? []).map((parent) => parent?.sha);
    if (!SHA.test(base?.object?.sha ?? "") || merge?.sha !== pull.merge_commit_sha || parents.length !== 2 ||
        parents[0] !== base.object.sha || parents[1] !== pull.head.sha) {
      core.info(`PR #${number} test merge is not yet the live base/head merge; no dispatch.`);
      continue;
    }
    // The native pull_request runtime build already covers the event's own
    // base on main or develop. Other bases and moved bases need a refresh.
    const eventBase = associations.get(number)?.base;
    if (["main", "develop"].includes(pull.base.ref) && eventBase?.sha === base.object.sha) {
      core.info(`PR #${number} native runtime build already covers the live base; no dispatch.`);
      continue;
    }
    if (imageTag(merge.sha, number, base.object.sha) !== `pr-merge-${merge.sha}`) {
      core.info(`PR #${number} deploys base images; no runtime refresh.`);
      continue;
    }
    const payload = {
      pr_number: String(number), base_ref: pull.base.ref, base_sha: base.object.sha,
      head_sha: pull.head.sha, merge_sha: merge.sha,
    };
    await github.rest.repos.createDispatchEvent({ ...context.repo, event_type: "pr-runtime-base-refresh", client_payload: payload });
    core.info(`Dispatched PR #${number} runtime refresh for ${pull.base.ref}@${base.object.sha} / ${merge.sha}.`);
    dispatched.push(payload);
  }
  return dispatched;
}

module.exports = observe;
module.exports.candidatePullNumbers = candidatePullNumbers;
