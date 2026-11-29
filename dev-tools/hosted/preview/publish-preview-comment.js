"use strict";

const { execFileSync } = require("child_process");

const PREVIEW_SUMMARY_MARKER = "<!-- firemud-preview-summary -->";
const PREPARATION_DIAGNOSTIC_MARKER = "<!-- firemud-preview-preparation-diagnostic -->";
const LEGACY_SUMMARY_PREFIX = "### Preview Summary";
const RECLAIMED_MARKER = "<!-- firemud-preview-reclaimed -->";
const PREVIEW_STATE_POLICIES = new Set([
  "expected-open",
  "expected-closed",
  "manual-any",
]);
const SHA_PATTERN = /^[0-9a-f]{40}$/;
const LIVE_FENCE_MAX_ATTEMPTS = 3;
const LIVE_FENCE_RETRY_DELAY_MS = 1000;

function isRetryableLiveFenceError(error) {
  const status = Number(error?.status);
  return (
    !Number.isInteger(status) ||
    status === 429 ||
    (status >= 500 && status <= 599)
  );
}

async function readLiveFence(core, description, operation) {
  for (let attempt = 1; attempt <= LIVE_FENCE_MAX_ATTEMPTS; attempt += 1) {
    try {
      return await operation(attempt);
    } catch (error) {
      if (!isRetryableLiveFenceError(error) || attempt === LIVE_FENCE_MAX_ATTEMPTS) {
        throw error;
      }
      core.info(
        "Transient " +
          description +
          " failure; retrying in " +
          LIVE_FENCE_RETRY_DELAY_MS +
          "ms (attempt " +
          (attempt + 1) +
          "/" +
          LIVE_FENCE_MAX_ATTEMPTS +
          ").",
      );
      await new Promise((resolve) => setTimeout(resolve, LIVE_FENCE_RETRY_DELAY_MS));
    }
  }
  throw new Error("Unable to read " + description);
}

function commentTimestamp(comment) {
  const parsed = Date.parse(comment.created_at || "");
  return Number.isNaN(parsed) ? Number.MAX_SAFE_INTEGER : parsed;
}

function oldestPreviewComment(comments, marker) {
  const isBotAuthored = (comment) => comment.user?.login === "github-actions[bot]";
  const isWorkflowComment = (comment) =>
    isBotAuthored(comment) && (marker === PREPARATION_DIAGNOSTIC_MARKER
      ? (comment.body ?? "").startsWith(marker)
      : !(comment.body ?? "").startsWith(PREPARATION_DIAGNOSTIC_MARKER) &&
        (comment.body ?? "").includes(marker));
  const isLegacyWorkflowComment = (comment) =>
    marker === PREVIEW_SUMMARY_MARKER && isBotAuthored(comment) &&
    (comment.body ?? "").startsWith(LEGACY_SUMMARY_PREFIX);
  const previewComments = [];
  const seenCommentIds = new Set();
  for (const comment of comments) {
    if (!isWorkflowComment(comment) && !isLegacyWorkflowComment(comment)) {
      continue;
    }
    if (seenCommentIds.has(comment.id)) {
      continue;
    }
    seenCommentIds.add(comment.id);
    previewComments.push(comment);
  }

  const existing = previewComments.reduce((oldest, comment) => {
    if (!oldest) return comment;
    const oldestTimestamp = commentTimestamp(oldest);
    const candidateTimestamp = commentTimestamp(comment);
    if (candidateTimestamp !== oldestTimestamp) {
      return candidateTimestamp < oldestTimestamp ? comment : oldest;
    }
    return Number(comment.id) < Number(oldest.id) ? comment : oldest;
  }, null);

  return { existing, previewComments };
}

async function deleteCommentIfPresent(github, context, comment) {
  try {
    await github.rest.issues.deleteComment({
      ...context.repo,
      comment_id: comment.id,
    });
  } catch (error) {
    if (error.status !== 404) throw error;
  }
}

async function verifyCurrentSourceAttempt(github, context) {
  const { SOURCE_RUN_ID: sourceRunId, SOURCE_RUN_ATTEMPT: sourceRunAttempt } = process.env;
  const runId = Number(sourceRunId);
  const attempt = Number(sourceRunAttempt);
  if (
    !Number.isSafeInteger(runId) || runId <= 0 || String(runId) !== sourceRunId ||
    !Number.isSafeInteger(attempt) || attempt <= 0 || String(attempt) !== sourceRunAttempt
  ) {
    return false;
  }
  const { data: run } = await github.rest.actions.getWorkflowRun({
    ...context.repo,
    run_id: runId,
  });
  return run?.id === runId && run.run_attempt === attempt &&
    run.repository?.full_name === `${context.repo.owner}/${context.repo.repo}` &&
    run.status === "completed" && run.conclusion === "success";
}

async function publishPreviewComment({
  github,
  context,
  core,
  mode,
  markerPolicy = "replace",
  statePolicy = "manual-any",
  includeDemoCredentials = false,
  telnetPort = process.env.PREVIEW_TELNET_PORT || "unavailable",
  failureStage = "unknown",
  staleDescription = "preview result",
  summaryExecutor = execFileSync,
  requireCurrentSourceAttempt = false,
}) {
  if (!PREVIEW_STATE_POLICIES.has(statePolicy)) {
    throw new Error(`Unknown preview pull request state policy: ${statePolicy}`);
  }

  const prNumber = Number(process.env.PREVIEW_PR_NUMBER);
  if (!Number.isInteger(prNumber) || prNumber <= 0) {
    core.info("No PR number available for preview comment publishing.");
    return;
  }

  const headSha = process.env.PREVIEW_HEAD_SHA || "";
  const baseSha = process.env.PREVIEW_BASE_SHA || "";
  const mergeSha = process.env.PREVIEW_MERGE_SHA || "";
  const imageTag = process.env.PREVIEW_IMAGE_TAG || "";
  const hasTupleInput = baseSha !== "" || mergeSha !== "";
  const hasValidTuple =
    SHA_PATTERN.test(baseSha) &&
    SHA_PATTERN.test(mergeSha) &&
    (imageTag === baseSha || imageTag === `pr-merge-${mergeSha}`);

  if (hasTupleInput && !hasValidTuple) {
    core.info(
      `Skipping ${staleDescription} for PR #${prNumber}: ` +
        "invalid or incomplete preview base/merge/image tuple"
    );
    return;
  }

  const getCurrentPullRequest = () =>
    github.rest.pulls.get({
      ...context.repo,
      pull_number: prNumber,
    });
  const isStaleTarget = (pullRequest) =>
    pullRequest?.head?.sha !== headSha ||
    (hasTupleInput &&
      pullRequest?.merge_commit_sha !== mergeSha) ||
    (statePolicy === "expected-open" && pullRequest?.state !== "open") ||
    (statePolicy === "expected-closed" && pullRequest?.state !== "closed");

  const verifyLiveMergeParents = async (pullRequest) => {
    if (!hasTupleInput) return true;

    const baseRef = pullRequest?.base?.ref;
    if (typeof baseRef !== "string" || baseRef.length === 0 || /[\r\n]/.test(baseRef)) {
      core.info(
        `Skipping ${staleDescription} for PR #${prNumber}: ` +
          "live base ref is missing or malformed",
      );
      return false;
    }

    try {
      const { data: liveBaseRef } = await readLiveFence(
        core,
        "live base ref",
        () =>
          github.rest.git.getRef({
            ...context.repo,
            ref: `heads/${baseRef}`,
          }),
      );
      const liveBaseSha = liveBaseRef?.object?.sha;
      if (!SHA_PATTERN.test(liveBaseSha || "") || liveBaseSha !== baseSha) {
        core.info(
          `Skipping ${staleDescription} for PR #${prNumber}: ` +
            "live base ref no longer matches the preview tuple",
        );
        return false;
      }

      const { data: mergeCommit } = await readLiveFence(
        core,
        "live merge commit",
        () =>
          github.rest.repos.getCommit({
            ...context.repo,
            ref: mergeSha,
          }),
      );
      const parents = mergeCommit?.parents;
      if (
        mergeCommit?.sha !== mergeSha ||
        !Array.isArray(parents) ||
        parents.length !== 2 ||
        parents[0]?.sha !== baseSha ||
        parents[1]?.sha !== headSha
      ) {
        core.info(
          `Skipping ${staleDescription} for PR #${prNumber}: ` +
            "live merge commit parents do not match the preview tuple",
        );
        return false;
      }
      return true;
    } catch (error) {
      core.info(
        `Skipping ${staleDescription} for PR #${prNumber}: ` +
          `unable to verify the live base ref and merge parents (${error.message || "API error"})`,
      );
      return false;
    }
  };

  const validatePublicationFence = async (pullRequest) => {
    if (isStaleTarget(pullRequest)) {
      return false;
    }
    return verifyLiveMergeParents(pullRequest);
  };

  const { data: currentPullRequest } = await getCurrentPullRequest();
  if (!(await validatePublicationFence(currentPullRequest))) {
    core.info(
      `Skipping stale ${staleDescription} for PR #${prNumber}: ` +
        `expected ${headSha}, current ${currentPullRequest?.state}/${currentPullRequest?.head?.sha}`
    );
    return;
  }

  const args = [
    "./dev-tools/hosted/preview/write-preview-summary.sh",
    mode,
    String(prNumber),
    headSha,
    process.env.PREVIEW_IMAGE_TAG || "",
    process.env.PREVIEW_HOSTNAME || "",
    telnetPort,
  ];
  if (mode === "failure" || mode === "unavailable") {
    args.push(
      typeof failureStage === "string" && failureStage.trim().length > 0
        ? failureStage.trim()
        : "unknown",
    );
  }

  const summaryText = summaryExecutor("bash", args, { encoding: "utf8" });
  const preparationDiagnostic = markerPolicy === "preparation-diagnostic";
  const marker = preparationDiagnostic ? PREPARATION_DIAGNOSTIC_MARKER : PREVIEW_SUMMARY_MARKER;
  const diagnosticStage = failureStage === "deploy-runtime" ? "deployment" : "preparation";
  const bodyLines = preparationDiagnostic
    ? [marker, `### Preview ${diagnosticStage} failed`, "", "The cluster could not verify the current preview proof.", "", summaryText.trimEnd()]
    : [marker, LEGACY_SUMMARY_PREFIX, "", summaryText.trimEnd()];
  if (includeDemoCredentials) {
    bodyLines.push(`- Demo login username: ${process.env.DEMO_SMOKE_USERNAME}`);
    bodyLines.push(`- Demo login email: ${process.env.DEMO_SMOKE_EMAIL}`);
    bodyLines.push(`- Demo login password: ${process.env.DEMO_SMOKE_PASSWORD}`);
  }
  const body = `${bodyLines.join("\n")}\n`;

  const comments = await github.paginate(github.rest.issues.listComments, {
    ...context.repo,
    issue_number: prNumber,
    per_page: 100,
  });
  const { existing, previewComments } = oldestPreviewComment(comments, marker);

  const verifyCurrentPublicationFence = async () => {
    const { data: latestPullRequest } = await getCurrentPullRequest();
    if (await validatePublicationFence(latestPullRequest)) return true;
    core.info(
      `Skipping superseded ${staleDescription} for PR #${prNumber}: ` +
        `expected ${headSha}, current ${latestPullRequest?.state}/${latestPullRequest?.head?.sha}`
    );
    return false;
  };
  if (!(await verifyCurrentPublicationFence())) return;

  const verifyPublicationSourceAttempt = async () => {
    let currentAttemptVerified = false;
    try {
      currentAttemptVerified = await readLiveFence(core, "source attempt lookup", async attempt => {
        if (attempt > 1 && !(await verifyCurrentPublicationFence())) return false;
        return verifyCurrentSourceAttempt(github, context);
      });
    } catch {
      core.info(`Unable to verify the current source attempt for ${staleDescription} on PR #${prNumber}.`);
      return false;
    }
    if (currentAttemptVerified !== true) {
      core.info(`Skipping ${staleDescription} for PR #${prNumber}: the pinned source attempt is no longer verified.`);
      return false;
    }
    return true;
  };
  if (requireCurrentSourceAttempt) {
    if (!(await verifyPublicationSourceAttempt())) return;
    if (!(await verifyCurrentPublicationFence())) return;
    // The run and PR APIs are separate reads. Observe the source again after
    // checking the comparison, immediately before any comment changes.
    if (!(await verifyPublicationSourceAttempt())) return;
  }

  const reclaimedComment = previewComments.find((comment) =>
    (comment.body ?? "").includes(RECLAIMED_MARKER),
  );
  if (markerPolicy === "preserve-reclaimed" && reclaimedComment) {
    if (String(existing?.id) !== String(reclaimedComment.id)) {
      await github.rest.issues.updateComment({
        ...context.repo,
        comment_id: existing.id,
        body: reclaimedComment.body,
      });
    }
    for (const comment of previewComments) {
      if (String(comment.id) === String(existing?.id)) continue;
      await deleteCommentIfPresent(github, context, comment);
    }
    core.info(`Preserving the reclaimed preview status for PR #${prNumber} until capacity is allocated.`);
    return;
  }

  if (existing) {
    await github.rest.issues.updateComment({
      ...context.repo,
      comment_id: existing.id,
      body,
    });
  } else {
    await github.rest.issues.createComment({
      ...context.repo,
      issue_number: prNumber,
      body,
    });
  }

  if ((mode === "success" || mode === "removed") && !preparationDiagnostic) {
    // Reuse the canonical comment snapshot so cleanup needs no separate list request.
    const diagnostics = oldestPreviewComment(comments, PREPARATION_DIAGNOSTIC_MARKER).previewComments;
    let failedDeletes = 0;
    for (const diagnostic of diagnostics) {
      if (String(diagnostic.id) === String(existing?.id)) continue;
      try {
        await deleteCommentIfPresent(github, context, diagnostic);
      } catch {
        failedDeletes += 1;
      }
    }
    if (failedDeletes > 0) {
      core.warning(`Could not remove ${failedDeletes} obsolete preview preparation diagnostic comment(s) for PR #${prNumber}.`);
    }
  }

  for (const comment of previewComments) {
    if (String(comment.id) === String(existing?.id)) continue;
    await deleteCommentIfPresent(github, context, comment);
  }
}

module.exports = { publishPreviewComment };
