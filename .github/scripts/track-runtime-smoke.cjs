module.exports = async function trackRuntimeSmoke({github, context, core}) {
  const owner = context.repo.owner;
  const repo = context.repo.repo;
  const headSha = context.payload.pull_request.head.sha;
  const baseRef = context.payload.pull_request.base.ref;
  const eventBaseSha = context.payload.pull_request.base.sha;
  const eventMergeSha = context.sha;
  const prNumber = String(context.payload.pull_request.number);
  const started = Date.now();
  // Contract-checked against pr-local-smoke; bounded overhead covers metadata,
  // runner scheduling and API convergence, not unbounded queue delays.
  const producerTimeoutMinutes = 45;
  const prerequisiteAndQueueAllowanceMinutes = 45;
  const timeoutMs = (producerTimeoutMinutes + prerequisiteAndQueueAllowanceMinutes) * 60 * 1000;
  const cancelledReplacementTimeoutMs = 5 * 60 * 1000;
  const sleepMs = 30000;
  const snapshotSleepMs = 15000;
  // Reuse the overall prerequisite/queue allowance for Validation's dispatch callback.
  const refreshDiscoveryTimeoutMs = prerequisiteAndQueueAllowanceMinutes * 60 * 1000;
  const completedSnapshotTimeoutMs = 8 * snapshotSleepMs;
  const pullRequestCheckInterval = 2;
  const retryableStatuses = new Set([408, 425, 429]);
  const transientTransportCodes = new Set([
    "ECONNABORTED", "ECONNREFUSED", "ECONNRESET", "EAI_AGAIN", "EHOSTUNREACH",
    "ENETUNREACH", "EPIPE", "ETIMEDOUT", "ERR_SOCKET_TIMEOUT", "UND_ERR_CONNECT_TIMEOUT",
    "UND_ERR_HEADERS_TIMEOUT", "UND_ERR_SOCKET",
  ]);
  let pollIteration = 0;
  let identityDiagnostic = "current PR identity has not been resolved";

  class TerminalGitHubRequestError extends Error {}

  function isRetryableGitHubStatus(status) {
    return retryableStatuses.has(status) ||
      (Number.isInteger(status) && status >= 500 && status <= 599);
  }

  function isTransientGitHubFailure(error) {
    if (error instanceof TerminalGitHubRequestError) return false;
    const status = error?.status ?? error?.response?.status;
    if (status != null) return isRetryableGitHubStatus(status);
    let cause = error;
    for (let depth = 0; cause && depth < 4; depth += 1, cause = cause.cause) {
      if (transientTransportCodes.has(cause.code)) return true;
    }
    return false;
  }

  async function withTransientGitHubRetry(label, operation, deadline = Infinity) {
    const maxAttempts = 4;
    let retryDelayMs = 1000;
    for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
      try {
        return await operation();
      } catch (error) {
        const status = error?.status ?? error?.response?.status;
        const headers = error?.response?.headers ?? {};
        const reset = String(headers["x-ratelimit-reset"] ?? "");
        const resetSeconds = Number(reset);
        const quotaExhausted = status === 403 &&
          String(headers["x-ratelimit-remaining"]) === "0" &&
          /^[0-9]+$/.test(reset) && Number.isSafeInteger(resetSeconds) && resetSeconds > 0;
        const retryAfter = String(headers["retry-after"] ?? "");
        const retryAfterSeconds = Number(retryAfter);
        const rateLimited = (status === 403 || status === 429) &&
          /^[0-9]+$/.test(retryAfter) && Number.isSafeInteger(retryAfterSeconds) && retryAfterSeconds > 0;
        const delayMs = Math.max(
          rateLimited ? retryAfterSeconds * 1000 : 0,
          quotaExhausted ? resetSeconds * 1000 - Date.now() + 1000 : 0,
          retryDelayMs
        );
        const remainingMs = Math.min(started + timeoutMs, deadline) - Date.now();
        const retryable = rateLimited || quotaExhausted || status == null || isRetryableGitHubStatus(status);
        if (!retryable || attempt === maxAttempts || delayMs >= remainingMs) {
          if (status === 403 || rateLimited) {
            throw new TerminalGitHubRequestError(`${label}: ${error.message ?? "GitHub refused the request"}`, { cause: error });
          }
          throw error;
        }
        core.warning(
          `${label} failed transiently (status=${status ?? "network"}); retrying in ${delayMs}ms`
        );
        await new Promise((resolve) => setTimeout(resolve, delayMs));
        retryDelayMs *= 2;
      }
    }
    throw new Error(`${label} retry loop exited unexpectedly`);
  }

  // Current producer definition; the contract test reports fingerprint upkeep.
  const canonicalRuntimeWorkflowSha256 = "e97d41d70c61ae3e5a459efcd608821b89df1596bc8eabfc5d9760f6dfc597b9";
  // The fail-red definition remains eligible only for native PR-event proof.
  const canonicalLegacyRuntimeWorkflowSha256 = "db0acb4e51630b729eb92362ea3e748f3f96b06d8ef5ca466a718ded67725804";
  // Include held-admission proof, authenticated cleanup, and their executed inputs.
  const canonicalPlayClassifierSha256 = {
    "dev-tools/verify-smoke-images.sh": "559e0713cc86ab533cc23214e56ece2e7cf4e069d1bb7541a1e09bff36ad4c67",
    "dev-tools/smoke/smoke_common.py": "a1e36948b500ac796295560cb8c22321ebe47eab78be9e1f4d58837053547534",
    "services/game-session-service/websocket-login-look-smoke.sh": "0a6fbc66f7bf16aaf065bf1228d5190be340ce25543112e39482b9325ad9a90b",
    "dev-tools/smoke/demo-smoke-defaults.sh": "8c9aae1abf005b47af3f313e0d635a666c74776733bcf5278a2e11ac9c8a18fb",
    "dev-tools/smoke/held-admission-qualification.sh": "b548a773f1786b72d40a3728052a336cb249257a3f40735f005b060812184ed3",
    "dev-tools/smoke/held_admission_qualification.py": "2d118d7ba6a19dac7d8c717dbbbe25df6f04a3c186a3185135d1bdc5fc75b557",
    "dev-tools/smoke/run-owned-compose.sh": "c2a0590c98d39a8c8ec22c20e692948136a5ec53ca2dfc0b29db7323a3e1b6be",
    "dev-tools/certs/ensure-dev-certs.sh": "30f4ab5c9cb7af7f9d4a477ce923cfad19a319a85b6e05957f7d24eae9baddd2",
    ".env.sample": "d19cecadde844c77b8e1d366b5a2ff8fae1a5c181fad450f3fc1c407be70752d",
    "docker/docker-compose.yml": "5a59a4d3baa8b61b7b1ab2c982a482cd648a9d044be2562205c80cb05efe8b00",
    "docker/docker-compose.override.yml": "acae1e8d947a5cab071a581873d2cc721f907a8d506bf59e875c5b069c38b126",
    "docker/docker-compose.smoke-images.override.yml": "7717be8b49a1dc548a47fba852c181feeb4dbe9a21fc201a7f8e74b992801fd6",
    "docker/docker-compose.pr-local-minio.override.yml": "d975ce211afcb73079a21c70fda358e3a8f3366b83fe0302907c9d7149ce965e",
    "docker/docker-compose.grpc-mtls.override.yml": "dcee047f1492392035d57153ba8dfd6d38de33ca932d327f377440d5813577f0"
  };
  const canonicalSmokeJobName = "PR Full-Stack Smoke (runtime-required=true)";
  const workflowPath = ".github/workflows/runtime-images.yml";
  const repositoryName = `${owner}/${repo}`;
  const positiveInteger = (value) => Number.isSafeInteger(value) && value > 0;
  const preExecutionCancelledJobNames = new Set([
    "Derive Runtime Image Metadata",
    "Dispatch PR Base Refreshes",
    "Build Runtime Base Image",
    "Build Backup Verifier Image",
    "PR Hosted Identity Controller Smoke",
    "PR Full-Stack Smoke (runtime-required=$" + "{{ needs.image-meta.outputs.runtime_smoke_required }})",
    "Publish Trusted Backup Verifier Image",
    "Published Runtime Full-Stack Smoke",
    "Dispatch Trusted PR Runtime Publication",
    "Build Runtime Images ($" + "{{ matrix.service }})",
    "Build Trusted Hosted Identity Controller",
    "Publish Trusted Hosted Identity Controller",
    "Promote Smoke-Tested Runtime Images",
  ]);

  const preExecutionCancelledProofs = new Set();
  async function isPreExecutionCancelledAttempt(run, expectedDisplayTitle, identity) {
    if (run.event !== "pull_request" || run.status !== "completed" || run.conclusion !== "cancelled" ||
        !positiveInteger(run.id) || !positiveInteger(run.run_attempt)) return false;
    const headRepository = context.payload.pull_request.head.repo?.full_name;
    if (typeof headRepository !== "string" || headRepository.length === 0) return false;
    const attemptPath = "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}";
    const requestAttempt = () => withTransientGitHubRetry(
      "exact cancelled runtime attempt lookup",
      () => github.request(attemptPath, {
        owner, repo, run_id: run.id, attempt_number: run.run_attempt,
      })
    );
    const exactAttempt = (source) => source.id === run.id &&
      source.run_attempt === run.run_attempt && source.status === "completed" &&
      source.conclusion === "cancelled" && source.path === workflowPath &&
      source.repository?.full_name === repositoryName &&
      source.workflow_id === run.workflow_id && positiveInteger(source.workflow_id) &&
      source.event === "pull_request" && run.event === "pull_request" &&
      source.display_title === expectedDisplayTitle &&
      run.display_title === expectedDisplayTitle &&
      source.head_sha === identity.headSha && run.head_sha === identity.headSha &&
      source.head_repository?.full_name === headRepository;
    const latestAttempt = async () => {
      const { data } = await withTransientGitHubRetry(
        "current cancelled runtime run lookup",
        () => github.rest.actions.getWorkflowRun({ owner, repo, run_id: run.id })
      );
      return data.id === run.id && data.run_attempt === run.run_attempt &&
        data.status === "completed" && data.conclusion === "cancelled";
    };
    const proofKey = JSON.stringify([
      repositoryName, workflowPath, run.id, run.run_attempt, run.workflow_id,
      run.display_title, run.head_sha, expectedDisplayTitle, identity.headSha, headRepository,
    ]);
    try {
      // Attempt/workflow/job proof is immutable; the latest attempt is always fresh.
      if (preExecutionCancelledProofs.has(proofKey)) return await latestAttempt();
      const { data: before } = await requestAttempt();
      if (!exactAttempt(before) || !(await latestAttempt())) return false;
      const { data: workflow } = await withTransientGitHubRetry(
        "cancelled runtime workflow identity lookup",
        () => github.rest.actions.getWorkflow({ owner, repo, workflow_id: before.workflow_id })
      );
      if (workflow.id !== before.workflow_id || workflow.path !== workflowPath ||
          workflow.name !== "Build Runtime Images") return false;
      const jobs = await withTransientGitHubRetry(
        "exact cancelled runtime attempt jobs lookup",
        () => github.paginate(
          "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs",
          { owner, repo, run_id: run.id, attempt_number: run.run_attempt, per_page: 100 }
        )
      );
      if (!Array.isArray(jobs) || jobs.length !== preExecutionCancelledJobNames.size) return false;
      const jobIds = new Set();
      const jobNames = new Set();
      for (const job of jobs) {
        if (!positiveInteger(job.id) || jobIds.has(job.id) || job.run_id !== run.id ||
            jobNames.has(job.name) ||
            !preExecutionCancelledJobNames.has(job.name) ||
            job.status !== "completed" || !["cancelled", "skipped"].includes(job.conclusion) ||
            !Array.isArray(job.steps) || job.steps.length !== 0) return false;
        jobIds.add(job.id);
        jobNames.add(job.name);
      }
      if (jobNames.size !== preExecutionCancelledJobNames.size) return false;
      const { data: after } = await requestAttempt();
      if (!exactAttempt(after) || !(await latestAttempt())) return false;
      preExecutionCancelledProofs.add(proofKey);
      return true;
    } catch (error) {
      core.warning(`Cancelled runtime attempt ${run.id}/${run.run_attempt} is not proven pre-execution: ${error.message}`);
      return false;
    }
  }

  function isRuntimeSourceWorkflowPath(value, sourceEvent, currentPrNumber) {
    if (value === workflowPath) return true;
    // Only the current native PR attempt may name its synthetic merge ref.
    if (sourceEvent === "pull_request" &&
        value === `${workflowPath}@refs/pull/${currentPrNumber}/merge`) return true;
    const prefix = workflowPath + "@";
    if (typeof value !== "string" || !value.startsWith(prefix)) return false;
    const rawRef = value.slice(prefix.length);
    const ref = rawRef.startsWith("refs/heads/") ? rawRef.slice("refs/heads/".length) : rawRef;
    const forbiddenRefCharacters = new Set(["~", "^", ":", "?", "*", "[", "\\"]);
    return (!rawRef.startsWith("refs/") || rawRef.startsWith("refs/heads/")) &&
      rawRef !== "@" && ref.length > 0 && ref.length <= 255 && !ref.startsWith("-") &&
      !ref.includes("..") && !ref.includes("@{") && !ref.endsWith(".") &&
      !Array.from(ref).some((character) => {
        const code = character.charCodeAt(0);
        return code <= 0x20 || code === 0x7f || forbiddenRefCharacters.has(character);
      }) &&
      ref.split("/").every(part => part && !part.startsWith(".") && !part.endsWith(".lock"));
  }

  const immutableDefinitionHashes = new Map();
  async function immutableDefinitionHash(path, ref, label) {
    const key = `${ref}:${path}`;
    if (immutableDefinitionHashes.has(key)) return immutableDefinitionHashes.get(key);
    const { data: definition } = await withTransientGitHubRetry(
      label,
      () => github.rest.repos.getContent({ owner, repo, path, ref })
    );
    if (definition.type !== "file" || definition.path !== path ||
        definition.encoding !== "base64" || typeof definition.content !== "string") return null;
    const bytes = Buffer.from(definition.content, "base64");
    if (definition.size !== bytes.length) return null;
    const hash = require("node:crypto").createHash("sha256").update(bytes).digest("hex");
    immutableDefinitionHashes.set(key, hash);
    return hash;
  }

  function isSuccessfulRuntimeWorkflowDefinition(definitionHash) {
    return definitionHash === canonicalRuntimeWorkflowSha256;
  }

  // An attempt-scoped job can omit its redundant attempt number.
  // Only an execution interval inside the exact native attempt can substitute.
  function jobExecutionWithinAttempt(source, job) {
    const [start, jobStart, jobEnd, end] =
      [source.run_started_at, job.started_at, job.completed_at, source.updated_at].map(Date.parse);
    if (![start, jobStart, jobEnd, end].every(Number.isFinite)) return null;
    // GitHub can round job timestamps to seconds independently of
    // the exact attempt's start timestamp.
    const earliestJobStart = jobStart % 1000 === 0 ? Math.floor(start / 1000) * 1000 : start;
    return earliestJobStart <= jobStart && jobStart <= jobEnd && jobEnd <= end;
  }

  async function verifyTypedBaseClaim(source, identity, jobs) {
    const metadata = jobs.filter(job => job?.name === "Derive Runtime Image Metadata");
    if (metadata.length === 0) return null; // The exact jobs snapshot may still be converging.
    const job = metadata[0];
    if (metadata.length !== 1 || !positiveInteger(job.id) || job.run_id !== source.id ||
        job.head_sha !== source.head_sha ||
        (Object.hasOwn(job, "run_attempt") && job.run_attempt !== source.run_attempt) ||
        job.status !== "completed" || job.conclusion !== "success") return false;
    if (job.steps == null) return null;
    if (!Array.isArray(job.steps)) return false;
    const markers = job.steps.filter(step => typeof step?.name === "string" &&
      step.name.startsWith("Runtime refresh claim generation"));
    if (markers.length === 0) return null;
    const marker = markers[0];
    const claim = /^Runtime refresh claim generation ([1-9][0-9]*) attempt ([1-9][0-9]*) tag ([0-9a-f]{40})$/.exec(marker.name);
    if (markers.length !== 1 || !claim || !positiveInteger(Number(claim[1])) ||
        Number(claim[2]) !== source.run_attempt ||
        (marker.conclusion != null && marker.conclusion !== "success")) return false;
    if (marker.status == null || marker.conclusion == null) return null;
    if (marker.status !== "completed") return false;
    const baseRefHash = require("node:crypto").createHash("sha256").update(identity.baseRef, "utf8").digest("hex");
    const ref = `tags/firemud-runtime-refresh-intent/v1/pr-${prNumber}/${identity.mergeSha}/${baseRefHash}/g${claim[1]}`;
    try {
      const { data: currentClaim } = await withTransientGitHubRetry(
        "current typed runtime claim ref lookup",
        () => github.rest.git.getRef({ owner, repo, ref })
      );
      return currentClaim?.ref === `refs/${ref}` && currentClaim.object?.type === "tag" &&
        currentClaim.object.sha === claim[3];
    } catch (error) {
      if ((error?.status ?? error?.response?.status) === 404) return false;
      throw error;
    }
  }

  async function verifyCanonicalSmokeProducer(run, candidate, identity, requireTerminalSmokeProof = false) {
    if (!positiveInteger(run.id) || !positiveInteger(run.run_attempt)) return false;
    const exactSnapshotPending = requireTerminalSmokeProof && run.event === "repository_dispatch";
    const pendingExactSnapshot = () => exactSnapshotPending ? "snapshot-pending" : false;
    const { data: source } = await withTransientGitHubRetry(
      "exact runtime workflow attempt lookup",
      () => github.request("GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}", {
        owner, repo, run_id: run.id, attempt_number: run.run_attempt,
      })
    );
    const expectedTitle = `Build Runtime Images secure-pr-artifact pr-${prNumber} ` +
      `base-${identity.baseSha} head-${identity.headSha} merge-${identity.mergeSha} mode-required`;
    if ((source.id != null && source.id !== run.id) ||
        (source.run_attempt != null && source.run_attempt !== run.run_attempt)) return false;
    if ((source.path != null && !isRuntimeSourceWorkflowPath(source.path, run.event, prNumber)) ||
        (source.repository?.full_name != null && source.repository.full_name !== repositoryName) ||
        (source.workflow_id != null && !positiveInteger(source.workflow_id)) ||
        (source.display_title != null && source.display_title !== expectedTitle) ||
        (source.event != null && (source.event !== run.event ||
          !["pull_request", "repository_dispatch"].includes(source.event)))) return false;
    if ([source.id, source.run_attempt, source.path, source.repository?.full_name,
      source.workflow_id, source.display_title, source.event].some(value => value == null)) {
      return pendingExactSnapshot();
    }
    if (
      !isRuntimeSourceWorkflowPath(source.path, source.event, prNumber) || source.repository?.full_name !== repositoryName ||
      !positiveInteger(source.workflow_id) || source.display_title !== expectedTitle ||
      source.event !== run.event || !["pull_request", "repository_dispatch"].includes(source.event)
    ) return false;
    if (source.status !== "completed" || source.conclusion == null) {
      if (exactSnapshotPending && source.status == null && source.conclusion === run.conclusion) {
        return pendingExactSnapshot();
      }
      if (exactSnapshotPending && (source.status == null || ["queued", "in_progress", "waiting", "pending", "requested"].includes(source.status)) &&
          source.conclusion == null) return pendingExactSnapshot();
      if (exactSnapshotPending && source.status === "completed" && source.conclusion == null) {
        return pendingExactSnapshot();
      }
      return false;
    }
    if (source.conclusion !== "success") return false;
    const expectedHeadRepository = source.event === "pull_request"
      ? context.payload.pull_request.head.repo?.full_name
      : repositoryName;
    if (typeof expectedHeadRepository !== "string") return false;
    if (source.head_repository?.full_name == null) return pendingExactSnapshot();
    if (source.head_repository.full_name !== expectedHeadRepository) return false;
    if (source.event === "pull_request" && source.head_sha == null) return pendingExactSnapshot();
    if (source.event === "pull_request" && source.head_sha !== identity.headSha) return false;
    if (source.event === "repository_dispatch" &&
        (source.head_branch == null || source.head_sha == null)) return pendingExactSnapshot();
    if (source.event === "repository_dispatch" && (
      source.head_branch !== context.payload.repository.default_branch ||
      !/^[0-9a-f]{40}$/.test(source.head_sha ?? "")
    )) return false;
    const { data: workflow } = await withTransientGitHubRetry(
      "runtime workflow identity lookup",
      () => github.rest.actions.getWorkflow({ owner, repo, workflow_id: source.workflow_id })
    );
    if (workflow.id !== source.workflow_id || workflow.path !== workflowPath ||
        workflow.name !== "Build Runtime Images") return false;
    // PR workflows execute their test merge definition; typed refreshes execute the
    // immutable default-branch revision recorded by their native run attempt.
    const workflowSha = source.event === "pull_request" ? identity.mergeSha : source.head_sha;
    const definitionHash = await immutableDefinitionHash(
      workflowPath, workflowSha, "immutable runtime workflow definition lookup");
    const currentDefinition = definitionHash === canonicalRuntimeWorkflowSha256;
    const acceptedSuccessfulDefinition = isSuccessfulRuntimeWorkflowDefinition(definitionHash);
    if (!acceptedSuccessfulDefinition &&
        (source.event !== "pull_request" || definitionHash !== canonicalLegacyRuntimeWorkflowSha256)) return false;
    if (exactSnapshotPending && candidate && !Object.hasOwn(candidate, "run_attempt")) {
      // A sparse listing can also reflect an attempt being superseded.
      const latest = await readLatestCanonicalAttempt(run);
      if (!latest) return pendingExactSnapshot();
      if (latest.run_attempt > run.run_attempt) return "attempt-superseded";
      if (latest.run_attempt !== run.run_attempt || latest.status !== "completed" ||
          latest.conclusion !== run.conclusion) return pendingExactSnapshot();
    }
    const jobs = await withTransientGitHubRetry(
      "exact runtime attempt jobs lookup",
      () => github.paginate(
        "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs",
        { owner, repo, run_id: source.id, attempt_number: source.run_attempt, per_page: 100 }
      )
    );
    if (!Array.isArray(jobs)) return false;
    const producers = jobs.filter((job) => job.name === canonicalSmokeJobName);
    if (producers.length > 1) return false;
    if (producers.length === 0) return pendingExactSnapshot();
    const job = producers[0];
    const hasAttempt = Object.hasOwn(job, "run_attempt");
    if ((job.id != null && !positiveInteger(job.id)) ||
        (candidate?.id != null && job.id != null && job.id !== candidate.id) ||
        (job.run_id != null && job.run_id !== source.id) ||
        (hasAttempt && job.run_attempt !== source.run_attempt) ||
        (job.head_sha != null && job.head_sha !== source.head_sha) ||
        (job.check_run_url != null && job.id != null &&
          job.check_run_url !== `https://api.github.com/repos/${repositoryName}/check-runs/${job.id}`)) return false;
    if (job.id == null || job.run_id == null ||
        job.head_sha == null || job.check_run_url == null) return pendingExactSnapshot();
    if (!positiveInteger(job.id) || job.run_id !== source.id ||
        job.head_sha !== source.head_sha ||
        job.check_run_url !== `https://api.github.com/repos/${repositoryName}/check-runs/${job.id}`) return false;
    if (job.status == null) {
      if (exactSnapshotPending && (job.conclusion == null || job.conclusion === "success")) {
        return pendingExactSnapshot();
      }
      return false;
    }
    if (job.status !== "completed" || job.conclusion == null) {
      if (exactSnapshotPending && (job.status == null || ["queued", "in_progress", "waiting", "pending", "requested"].includes(job.status)) &&
          job.conclusion == null) return pendingExactSnapshot();
      if (exactSnapshotPending && job.status === "completed" && job.conclusion == null) {
        return pendingExactSnapshot();
      }
      return false;
    }
    if (job.conclusion !== "success") return false;
    if (!hasAttempt) {
      const insideAttempt = jobExecutionWithinAttempt(source, job);
      if (insideAttempt == null) return pendingExactSnapshot();
      if (!insideAttempt) return false;
    }
    const markers = (job.steps ?? []).filter((step) =>
      step.name === "Known canonical transition PLAY failure with successful authenticated cleanup"
    );
    if (acceptedSuccessfulDefinition) {
      if (markers.length > 1) return false;
      if (markers.length === 0 || markers[0].status !== "completed" ||
          markers[0].conclusion == null) return pendingExactSnapshot();
      if (markers[0].conclusion !== "skipped") return false;
    }
    if (requireTerminalSmokeProof || !currentDefinition) {
      if (!Array.isArray(job.steps)) return false;
      const smokeSteps = job.steps.filter((step) =>
        step.name === "Run credential-free full-stack smoke"
      );
      if (smokeSteps.length > 1) return false;
      // Only the fingerprinted terminal guard can attest an omitted probe
      // row. Older definitions still need affirmative step evidence.
      if (smokeSteps.length === 0 && !currentDefinition) return pendingExactSnapshot();
      if (smokeSteps.length === 1) {
        if (smokeSteps[0].conclusion != null && smokeSteps[0].conclusion !== "success") return false;
        if (smokeSteps[0].status !== "completed" ||
            smokeSteps[0].conclusion == null) return pendingExactSnapshot();
      }
    }
    if (requireTerminalSmokeProof) {
      if ((run.workflow_id != null && source.workflow_id !== run.workflow_id) ||
          (run.repository?.full_name != null && run.repository.full_name !== repositoryName) ||
          (run.head_sha != null && run.head_sha !== source.head_sha) ||
          (run.status != null && run.status !== "completed") ||
          (run.conclusion != null && run.conclusion !== "success")) return false;
      if (run.workflow_id == null || run.repository?.full_name == null || run.head_sha == null ||
          run.status == null || run.conclusion == null) return pendingExactSnapshot();
      if (markers.length !== 1 || markers[0].status !== "completed" ||
          markers[0].conclusion !== "skipped") return false;
      for (const name of [
        "Stop smoke stack",
        "Require successful runtime smoke and authenticated cleanup",
      ]) {
        const matches = job.steps.filter((step) => step.name === name);
        if (matches.length > 1) return false;
        if (matches.length === 0 || matches[0].status !== "completed" ||
            matches[0].conclusion == null) return pendingExactSnapshot();
        if (matches[0].conclusion !== "success") return false;
      }
      if (job.steps.some((step) => step.status !== "completed" || step.conclusion == null)) {
        return pendingExactSnapshot();
      }
      if (job.steps.some((step) => !["success", "skipped"].includes(step.conclusion))) return false;
    }
    if (source.event === "repository_dispatch") {
      const currentBaseClaim = await verifyTypedBaseClaim(source, identity, jobs);
      if (currentBaseClaim === null) return pendingExactSnapshot();
      if (!currentBaseClaim) return false;
    }
    const { data: latest } = await withTransientGitHubRetry(
      "current runtime attempt lookup",
      () => github.rest.actions.getWorkflowRun({ owner, repo, run_id: source.id })
    );
    if (source.event === "repository_dispatch" && latest.id === source.id &&
        positiveInteger(latest.run_attempt) && latest.run_attempt > source.run_attempt) {
      return "attempt-superseded";
    }
    if (latest.id == null || latest.run_attempt == null) return pendingExactSnapshot();
    if (latest.id !== source.id || latest.run_attempt !== source.run_attempt) return false;
    if (latest.status !== "completed" || latest.conclusion == null) {
      if (exactSnapshotPending && latest.status == null && latest.conclusion === source.conclusion) {
        return pendingExactSnapshot();
      }
      if (exactSnapshotPending && latest.conclusion == null) return pendingExactSnapshot();
      return false;
    }
    return latest.conclusion === "success";
  }

  function hasPendingCanonicalSmokeTerminalEvidence(job) {
    if (!job || job.status !== "completed" || !Array.isArray(job.steps)) return true;
    const markerName = "Known canonical transition PLAY failure with successful authenticated cleanup";
    const markerMatches = job.steps.filter((step) => step.name === markerName);
    if (markerMatches.length > 1) return false;
    if (markerMatches.length === 0 || markerMatches[0].status !== "completed" ||
        markerMatches[0].conclusion == null) return true;
    if (!["success", "skipped"].includes(markerMatches[0].conclusion)) return false;
    for (const name of [
      "Stop smoke stack",
      "Require successful runtime smoke and authenticated cleanup",
    ]) {
      const matches = job.steps.filter((step) => step.name === name);
      if (matches.length > 1) return false;
      if (matches.length === 0 || matches[0].status !== "completed" || matches[0].conclusion == null) return true;
      if (matches[0].conclusion !== "success") return false;
    }
    const smokeSteps = job.steps.filter((step) =>
      step.name === "Run credential-free full-stack smoke"
    );
    if (smokeSteps.length > 1) return false;
    if (smokeSteps.length === 0) return true;
    if (smokeSteps[0].conclusion != null && smokeSteps[0].conclusion !== "success") return false;
    if (smokeSteps[0].status !== "completed" || smokeSteps[0].conclusion == null) return true;
    return job.steps.some((step) => step.name !== markerName &&
      (step.status !== "completed" || step.conclusion == null));
  }

  // Canonical-transition diagnostic acceptance never becomes passing producer proof.
  async function verifyKnownPlayFailure(run, candidate, identity, allowIncompleteSteps = false, allowOrdinary = false) {
    if (repositoryName !== "benhook1013/FireMUD" ||
        !["pull_request", "repository_dispatch"].includes(run.event)) return false;
    if (!positiveInteger(run.id) || !positiveInteger(run.run_attempt)) return false;
    const { data: source } = await withTransientGitHubRetry(
      "exact runtime workflow attempt lookup",
      () => github.request("GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}", {
        owner, repo, run_id: run.id, attempt_number: run.run_attempt,
      })
    );
    const expectedTitle = `Build Runtime Images secure-pr-artifact pr-${prNumber} ` +
      `base-${identity.baseSha} head-${identity.headSha} merge-${identity.mergeSha} mode-required`;
    if ((source.id != null && source.id !== run.id) ||
        (source.run_attempt != null && source.run_attempt !== run.run_attempt)) return false;
    if ((source.path != null && !isRuntimeSourceWorkflowPath(source.path, run.event, prNumber)) ||
        (source.repository?.full_name != null && source.repository.full_name !== repositoryName) ||
        (source.workflow_id != null && !positiveInteger(source.workflow_id)) ||
        (source.display_title != null && source.display_title !== expectedTitle) ||
        (source.event != null && (source.event !== run.event ||
          !["pull_request", "repository_dispatch"].includes(source.event)))) return false;
    if ([source.id, source.run_attempt, source.path, source.repository?.full_name,
      source.workflow_id, source.display_title, source.event].some(value => value == null)) {
      return allowIncompleteSteps ? "snapshot-pending" : false;
    }
    if (
      !isRuntimeSourceWorkflowPath(source.path, source.event, prNumber) || source.repository?.full_name !== repositoryName ||
      !positiveInteger(source.workflow_id) || source.display_title !== expectedTitle ||
      source.event !== run.event
    ) return false;
    if (source.status !== "completed" || source.conclusion == null) {
      if (allowIncompleteSteps && source.status == null && source.conclusion === run.conclusion) {
        return "snapshot-pending";
      }
      if (allowIncompleteSteps && source.conclusion == null &&
          (source.status == null || ["queued", "in_progress", "waiting", "pending", "requested"].includes(source.status) ||
            source.status === "completed")) return "snapshot-pending";
      return false;
    }
    if (source.conclusion !== run.conclusion || !["success", "failure"].includes(source.conclusion)) return false;
    const expectedHeadRepository = context.payload.pull_request.head.repo?.full_name;
    if (typeof expectedHeadRepository !== "string" || expectedHeadRepository !== repositoryName) return false;
    if (source.head_repository?.full_name == null) {
      if (allowIncompleteSteps) return "snapshot-pending";
      return false;
    }
    if (source.head_repository.full_name !== expectedHeadRepository) return false;
    if (source.event === "pull_request" && source.head_sha == null) {
      if (allowIncompleteSteps) return "snapshot-pending";
      return false;
    }
    if (source.event === "pull_request" && source.head_sha !== identity.headSha) return false;
    if (source.event === "repository_dispatch" && (source.head_branch == null || source.head_sha == null)) {
      if (allowIncompleteSteps) return "snapshot-pending";
      return false;
    }
    if (source.event === "repository_dispatch" && (
      source.head_branch !== context.payload.repository.default_branch ||
      !/^[0-9a-f]{40}$/.test(source.head_sha ?? "")
    )) return false;
    const { data: workflow } = await withTransientGitHubRetry(
      "runtime workflow identity lookup",
      () => github.rest.actions.getWorkflow({ owner, repo, workflow_id: source.workflow_id })
    );
    if (workflow.id !== source.workflow_id || workflow.path !== workflowPath ||
        workflow.name !== "Build Runtime Images") return false;
    const workflowSha = source.event === "pull_request" ? identity.mergeSha : source.head_sha;
    const workflowHash = await immutableDefinitionHash(
      workflowPath, workflowSha, "immutable PLAY runtime workflow lookup");
    if (source.conclusion === "success"
        ? !isSuccessfulRuntimeWorkflowDefinition(workflowHash)
        : source.event !== "pull_request" || workflowHash !== canonicalLegacyRuntimeWorkflowSha256) return false;
    const jobs = await withTransientGitHubRetry(
      "exact runtime attempt jobs lookup",
      () => github.paginate(
        "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs",
        { owner, repo, run_id: source.id, attempt_number: source.run_attempt, per_page: 100 }
      )
    );
    if (!Array.isArray(jobs)) return false;
    const producers = jobs.filter((job) => job.name === canonicalSmokeJobName);
    if (producers.length > 1 || (!allowIncompleteSteps && producers.length === 0)) return false;
    const job = producers[0];
    const typedProof = source.event === "repository_dispatch";
    const jobHasAttempt = job != null && Object.hasOwn(job, "run_attempt");
    if (typedProof && candidate && Object.hasOwn(candidate, "run_attempt") &&
        candidate.run_attempt !== source.run_attempt) return false;
    if (job && ((job.id != null && !positiveInteger(job.id)) ||
        (candidate?.id != null && job.id != null && job.id !== candidate.id) ||
        (job.run_id != null && job.run_id !== source.id) ||
        ((typedProof ? jobHasAttempt : job.run_attempt != null) &&
          job.run_attempt !== source.run_attempt) ||
        (job.head_sha != null && job.head_sha !== source.head_sha) ||
        (job.check_run_url != null && job.id != null &&
          job.check_run_url !== `https://api.github.com/repos/${repositoryName}/check-runs/${job.id}`))) return false;
    let incompleteSteps = job?.status !== "completed";
    if (job) {
      if (job.id == null || job.run_id == null || (!typedProof && job.run_attempt == null) ||
          job.head_sha == null || job.check_run_url == null) {
        if (!allowIncompleteSteps) return false;
        incompleteSteps = true;
      }
      if (job.status == null) {
        if (!allowIncompleteSteps ||
            (job.conclusion != null && job.conclusion !== source.conclusion)) return false;
        incompleteSteps = true;
      } else if (job.status === "completed") {
        if (job.conclusion == null) incompleteSteps = true;
        else if (job.conclusion !== source.conclusion) return false;
        else if (typedProof && !jobHasAttempt) {
          const insideAttempt = jobExecutionWithinAttempt(source, job);
          if (insideAttempt === false) return false;
          if (insideAttempt == null) incompleteSteps = true;
        }
      } else if (!allowIncompleteSteps ||
          !(job.status == null || ["queued", "in_progress", "waiting", "pending", "requested"].includes(job.status)) ||
          job.conclusion != null) return false;
      if (job.steps != null && !Array.isArray(job.steps)) return false;
    }
    const expectedSuccessfulSteps = [
      "Run credential-free full-stack smoke",
      "Require successful runtime smoke and authenticated cleanup",
    ];
    const markerName = "Known canonical transition PLAY failure with successful authenticated cleanup";
    const steps = job?.steps ?? [];
    const markers = steps.filter((step) => step.name === markerName);
    if (markers.length > 1) return false;
    const ordinaryCandidate = allowOrdinary && source.event === "repository_dispatch" &&
      source.conclusion === "success";
    const ordinary = ordinaryCandidate && markers[0]?.status === "completed" &&
      markers[0].conclusion === "skipped";
    const unknownDisposition = ordinaryCandidate &&
      (!markers.length || markers[0].status !== "completed" || markers[0].conclusion == null);
    const requiredSteps = new Map([
      [markerName, ordinary ? "skipped" : "success"], ["Stop smoke stack", "success"],
      ...expectedSuccessfulSteps.map((name) => [name, source.conclusion]),
    ]);
    if (!ordinary && !unknownDisposition) {
      requiredSteps.set("Export fixed-tag preview image artifact", "skipped");
      requiredSteps.set("Upload preview image artifact", "skipped");
    }
    for (const [name, conclusion] of requiredSteps) {
      const matches = steps.filter((step) => step.name === name);
      if (matches.length > 1) return false;
      if (matches.length === 0 || matches[0].status !== "completed" || matches[0].conclusion == null) {
        incompleteSteps = true;
      } else if (matches[0].conclusion !== conclusion) return false;
    }
    for (const step of steps) {
      if (step.status !== "completed") incompleteSteps = true;
      else if (step.conclusion == null) incompleteSteps = true;
      else if (!["success", "skipped", "failure"].includes(step.conclusion) ||
        (step.conclusion === "failure" && !(source.conclusion === "failure" &&
          expectedSuccessfulSteps.includes(step.name)))) return false;
    }
    for (const other of jobs) {
      if (other === job) continue;
      if ((other.id != null && (!positiveInteger(other.id) || other.id === job?.id)) ||
          (other.run_id != null && other.run_id !== source.id) ||
          (other.run_attempt != null && other.run_attempt !== source.run_attempt) ||
          (other.head_sha != null && other.head_sha !== source.head_sha) ||
          (other.check_run_url != null && other.id != null &&
            other.check_run_url !== `https://api.github.com/repos/${repositoryName}/check-runs/${other.id}`)) return false;
      if (["queued", "in_progress", "waiting", "pending", "requested"].includes(other.status)) incompleteSteps = true;
      // A successful typed attempt can precede its sibling conclusions;
      // keep it pending only under the caller's existing snapshot bound.
      else if (allowIncompleteSteps && source.event === "repository_dispatch" && source.conclusion === "success" &&
          other.status === "completed" && other.conclusion == null) incompleteSteps = true;
      else if (other.status !== "completed" || !["success", "skipped"].includes(other.conclusion)) return false;
    }
    // Only the exception relies on the classifier from the verified PR merge.
    if (!ordinary && !unknownDisposition) {
      for (const [path, expectedHash] of Object.entries(canonicalPlayClassifierSha256)) {
        const definitionHash = await immutableDefinitionHash(
          path, identity.mergeSha, `immutable PLAY classifier definition lookup: ${path}`);
        if (definitionHash !== expectedHash) return false;
      }
    }
    if (source.event === "repository_dispatch") {
      const currentBaseClaim = await verifyTypedBaseClaim(source, identity, jobs);
      if (currentBaseClaim === null) incompleteSteps = true;
      else if (!currentBaseClaim) return false;
    }
    const { data: latest } = await withTransientGitHubRetry(
      "current runtime attempt lookup",
      () => github.rest.actions.getWorkflowRun({ owner, repo, run_id: source.id })
    );
    if (source.event === "repository_dispatch" && latest.id === source.id &&
        positiveInteger(latest.run_attempt) && latest.run_attempt > source.run_attempt) {
      return "attempt-superseded";
    }
    if (latest.id == null || latest.run_attempt == null) {
      if (allowIncompleteSteps) return "snapshot-pending";
      return false;
    }
    if (latest.id !== source.id || latest.run_attempt !== source.run_attempt) return false;
    if (latest.status !== "completed" || latest.conclusion == null) {
      if (allowIncompleteSteps && latest.status == null && latest.conclusion === source.conclusion) {
        return "snapshot-pending";
      }
      if (allowIncompleteSteps && latest.conclusion == null &&
          (latest.status == null || ["queued", "in_progress", "waiting", "pending", "requested"].includes(latest.status) ||
            latest.status === "completed")) return "snapshot-pending";
      return false;
    }
    if (latest.conclusion !== source.conclusion) return false;
    // The fingerprinted marker attests the PR event label or the typed
    // refresh's verified live PR label. Removal closes either exception.
    const { data: currentPullRequest } = await withTransientGitHubRetry(
      "current canonical transition label lookup",
      () => github.rest.pulls.get({ owner, repo, pull_number: Number(prNumber) })
    );
    if (!(currentPullRequest.state === "open" &&
      currentPullRequest.head?.repo?.full_name === repositoryName &&
      currentPullRequest.base?.repo?.full_name === repositoryName &&
      currentPullRequest.head?.sha === identity.headSha &&
      currentPullRequest.base?.ref === identity.baseRef &&
      (ordinary || unknownDisposition || (Array.isArray(currentPullRequest.labels) &&
        currentPullRequest.labels.some((label) => label?.name === "canonical-play-transition"))))) return false;
    if (source.event === "repository_dispatch") {
      if (currentPullRequest.merge_commit_sha !== identity.mergeSha) return false;
      const { data: currentBase } = await withTransientGitHubRetry(
        "current canonical transition base ref lookup",
        () => github.rest.git.getRef({ owner, repo, ref: `heads/${identity.baseRef}` })
      );
      if (currentBase.ref !== `refs/heads/${identity.baseRef}` ||
          currentBase.object?.sha !== identity.baseSha) return false;
    }
    return incompleteSteps ? (allowIncompleteSteps ? "snapshot-pending" : false) : ordinary ? "ordinary" : true;
  }

  // A failed original event is not replaced by arbitrary green history. Only
  // a newer exact typed refresh with independently proven canonical exception
  // evidence can recover this diagnostic gate; it never proves PLAY succeeded.
  async function readLatestCanonicalAttempt(run, deadline = Infinity) {
    try {
      const { data: latest } = await withTransientGitHubRetry(
        "final canonical exception attempt lookup",
        () => {
          const remaining = deadline - Date.now();
          if (remaining <= 0) return {data: null};
          return github.rest.actions.getWorkflowRun({owner, repo, run_id: run.id,
            ...(Number.isFinite(remaining) ? {request: {signal: AbortSignal.timeout(remaining)}} : {})});
        }, deadline
      );
      return latest?.id === run.id && positiveInteger(latest.run_attempt) ? latest : null;
    } catch (error) {
      if (Date.now() >= deadline) return null;
      if (error instanceof TerminalGitHubRequestError) throw error;
      if (!isTransientGitHubFailure(error)) throw error;
      core.warning("Final canonical attempt is temporarily unavailable; retaining bounded polling without accepting proof.");
      return null;
    }
  }

  async function isCurrentCanonicalAttempt(run, deadline = Infinity) {
    if (Date.now() >= deadline) return false;
    const latest = await readLatestCanonicalAttempt(run, deadline);
    return Date.now() < deadline && latest?.run_attempt === run.run_attempt &&
      latest.status === "completed" && latest.conclusion === run.conclusion;
  }

  // Cancellation/timeout grants waiting time, never smoke proof. Even that bounded
  // recovery requires an attributable native typed producer for this tuple.
  function isReplaceableTypedProducer(run, identity, conclusions = ["cancelled", "timed_out"]) {
    const title = `Build Runtime Images secure-pr-artifact pr-${prNumber} ` +
      `base-${identity.baseSha} head-${identity.headSha} merge-${identity.mergeSha} mode-required`;
    return run.event === "repository_dispatch" && run.status === "completed" &&
      conclusions.includes(run.conclusion) && positiveInteger(run.id) && positiveInteger(run.run_attempt) &&
      positiveInteger(run.workflow_id) && run.repository?.full_name === repositoryName &&
      run.head_repository?.full_name === repositoryName &&
      isRuntimeSourceWorkflowPath(run.path, run.event, prNumber) && run.display_title === title &&
      typeof context.payload.repository?.default_branch === "string" &&
      context.payload.repository.default_branch.length > 0 &&
      run.head_branch === context.payload.repository.default_branch &&
      typeof run.head_sha === "string" && /^[0-9a-f]{40}$/.test(run.head_sha);
  }

  // Match the dispatcher's release of a failed typed attempt. This disposition
  // only buys time for a replacement; it cannot attest smoke or the PLAY exception.
  async function provesOrdinaryTypedFailure(run, identity) {
    if (!isReplaceableTypedProducer(run, identity, ["failure"]) ||
        !["Build Runtime Images", run.display_title].includes(run.name)) return false;
    const matchesSelected = candidate => candidate &&
      ["id", "workflow_id", "run_attempt", "path", "display_title", "event", "head_branch", "head_sha",
        "status", "conclusion"].every(field => candidate[field] === run[field]) &&
      ["Build Runtime Images", run.display_title].includes(candidate.name) &&
      candidate.repository?.full_name === repositoryName && candidate.head_repository?.full_name === repositoryName;
    const {data: workflow} = await withTransientGitHubRetry("failed typed runtime workflow identity lookup",
      () => github.rest.actions.getWorkflow({owner, repo, workflow_id: "runtime-images.yml"}));
    if (workflow?.id !== run.workflow_id || workflow.path !== workflowPath ||
        workflow.name !== "Build Runtime Images") return false;
    const {data: attempt} = await withTransientGitHubRetry("failed typed exact attempt lookup",
      () => github.request("GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}", {
        owner, repo, run_id: run.id, attempt_number: run.run_attempt,
      }));
    if (!matchesSelected(attempt)) return false;
    const {data} = await withTransientGitHubRetry("failed typed exact attempt jobs lookup",
      () => github.rest.actions.listJobsForWorkflowRunAttempt({
        owner, repo, run_id: run.id, attempt_number: run.run_attempt, per_page: 100, page: 1,
      }));
    if (!Array.isArray(data?.jobs) || data.jobs.length > 100 ||
        !Number.isSafeInteger(data.total_count) || data.total_count > 100 ||
        data.total_count < data.jobs.length) return false;
    const producers = data.jobs.filter(job => job?.name === canonicalSmokeJobName);
    if (producers.length === 0) return "snapshot-pending";
    const job = producers[0];
    if (producers.length !== 1 || (job.id != null && !positiveInteger(job.id)) ||
        (job.run_id != null && job.run_id !== run.id) ||
        (job.run_attempt != null && job.run_attempt !== run.run_attempt) ||
        (job.head_sha != null && job.head_sha !== run.head_sha) ||
        (job.workflow_name != null && ![workflow.name, run.display_title].includes(job.workflow_name)) ||
        (job.status != null && job.status !== "completed") ||
        (job.conclusion != null && job.conclusion !== "failure") ||
        (job.steps != null && !Array.isArray(job.steps))) return false;
    const markers = (job.steps ?? []).filter(step =>
      step?.name === "Known canonical transition PLAY failure with successful authenticated cleanup");
    const marker = markers[0];
    if (markers.length > 1 || (marker?.status != null && marker.status !== "completed") ||
        (marker?.conclusion != null && marker.conclusion !== "skipped")) return false;
    if (data.total_count !== data.jobs.length ||
        (Object.hasOwn(job, "run_attempt") && job.run_attempt == null) ||
        [job.id, job.run_id, job.head_sha, job.workflow_name, job.status, job.conclusion,
          marker?.status, marker?.conclusion].some(value => value == null)) return "snapshot-pending";
    const timestamp = value => {
      const match = typeof value === "string" && /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,3}))?(Z|[+-](?:[01]\d|2[0-3]):[0-5]\d)$/.exec(value);
      const time = match ? Date.parse(value) : NaN;
      const wall = match ? `${match[1]}.${(match[2] || "").padEnd(3, "0")}Z` : "";
      const wallMillis = Date.parse(wall);
      return Number.isFinite(time) && Number.isFinite(wallMillis) && new Date(wallMillis).toISOString() === wall ? time : NaN;
    };
    const [created, attemptCreated, start, jobStart, jobEnd, end] =
      [run.created_at, attempt.created_at, attempt.run_started_at, job.started_at, job.completed_at, attempt.updated_at].map(timestamp);
    if ([run.created_at, attempt.created_at, attempt.run_started_at, job.started_at,
        job.completed_at, attempt.updated_at].some(value => value == null)) return "snapshot-pending";
    if (![created, attemptCreated, start, jobStart, jobEnd, end].every(Number.isFinite) ||
        attemptCreated < created || attemptCreated > start + 1000 || attemptCreated > end || start < created || end < start ||
        jobStart < Math.floor(start / 1000) * 1000 || jobEnd < jobStart || jobEnd > Math.floor(end / 1000) * 1000 + 999) return false;
    const hasMarkerStart = Object.hasOwn(marker, "started_at");
    if (hasMarkerStart !== Object.hasOwn(marker, "completed_at")) return false;
    if (hasMarkerStart && (marker.started_at !== null || marker.completed_at !== null)) {
      const markerStart = timestamp(marker.started_at), markerEnd = timestamp(marker.completed_at);
      if (!Number.isFinite(markerStart) || !Number.isFinite(markerEnd) ||
          markerStart < jobStart || markerEnd < markerStart || markerEnd > jobEnd) return false;
    }
    const claim = await verifyTypedBaseClaim(attempt, identity, data.jobs);
    if (claim == null) return "snapshot-pending";
    if (claim !== true) return false;
    const {data: latest} = await withTransientGitHubRetry("current failed typed attempt lookup",
      () => github.rest.actions.getWorkflowRun({owner, repo, run_id: run.id}));
    return matchesSelected(latest) && latest.created_at === run.created_at;
  }

  async function verifyFailedPullCanonicalRefresh(run, identity) {
    if (repositoryName !== "benhook1013/FireMUD" ||
        context.payload.pull_request.head.repo?.full_name !== repositoryName ||
        run.event !== "pull_request" ||
        run.status !== "completed" || !["failure", "timed_out"].includes(run.conclusion) ||
        !positiveInteger(run.id)) return false;
    const title = `Build Runtime Images secure-pr-artifact pr-${prNumber} ` +
      `base-${identity.baseSha} head-${identity.headSha} merge-${identity.mergeSha} mode-required`;
    const replacement = await findMatchingRuntimeImagesRun("repository_dispatch", title, identity);
    if (!replacement) return "absent";
    if (!positiveInteger(replacement.id) ||
        (replacement.run_attempt != null && !positiveInteger(replacement.run_attempt)) ||
        replacement.event !== "repository_dispatch") return false;
    if (replacement.id <= run.id) return "absent";
    // Pending exact refreshes are not proof, but must not fail the caller
    // before the asynchronous producer can finish within its existing deadline.
    if (["queued", "in_progress", "waiting", "pending", "requested"].includes(replacement.status)) {
      return replacement.conclusion == null ? "pending" : false;
    }
    if (replacement.status === "completed" && ["cancelled", "timed_out"].includes(replacement.conclusion)) {
      return isReplaceableTypedProducer(replacement, identity) ? replacement.conclusion : false;
    }
    if (replacement.status !== "completed" ||
        (replacement.conclusion != null && !["success", "failure"].includes(replacement.conclusion))) return false;
    const proofRun = {id: replacement.id, run_attempt: replacement.run_attempt,
      conclusion: replacement.conclusion};
    // Re-list sparse native identity before reading any attempt-bound proof.
    if (replacement.run_attempt == null || replacement.conclusion == null) {
      return {status: "snapshot-pending", run: proofRun};
    }
    const failedProof = await provesOrdinaryTypedFailure(replacement, identity);
    if (failedProof === "snapshot-pending") return {status: failedProof, run: proofRun};
    if (failedProof === true) return "replaceable-failure";
    const jobs = await withTransientGitHubRetry("canonical transition refresh jobs lookup", () =>
      github.paginate("GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs", {
        owner, repo, run_id: replacement.id, attempt_number: replacement.run_attempt, per_page: 100,
      })
    );
    const candidate = jobs.find((job) => job.name === canonicalSmokeJobName);
    const canonicalProof = replacement.conclusion === "success"
      ? await verifyCanonicalSmokeProducer(replacement, candidate, identity, true) : false;
    if (canonicalProof === true) {
      return {status: "ordinary", run: proofRun};
    }
    const proof = await verifyKnownPlayFailure(replacement, candidate, identity, true, true);
    if (proof === "attempt-superseded") return "pending";
    if (proof === "ordinary") {
      const ordinaryProof = await verifyCanonicalSmokeProducer(replacement, candidate, identity, true);
      if (ordinaryProof === "attempt-superseded") return "pending";
      if (ordinaryProof === "snapshot-pending") return {status: "snapshot-pending", run: proofRun};
      if (ordinaryProof !== true) return false;
      return {status: "ordinary", run: proofRun};
    }
    if (proof === "snapshot-pending" || canonicalProof === "snapshot-pending") {
      return {status: "snapshot-pending", run: proofRun};
    }
    if (proof === true) return {status: "verified", run: proofRun};
    // A new attempt can start between list/proof reads. Invalid current proof
    // is terminal; only a verified newer attempt warrants bounded reselection.
    const { data: latest } = await withTransientGitHubRetry(
      "superseding canonical refresh attempt lookup",
      () => github.rest.actions.getWorkflowRun({owner, repo, run_id: replacement.id})
    );
    return latest.id === replacement.id && positiveInteger(latest.run_attempt) &&
      latest.run_attempt > replacement.run_attempt ? "pending" : false;
  }

  // Commit objects are immutable; mutable PR/base reads stay fresh.
  const immutableCommits = new Map();
  async function immutableCommit(ref, label) {
    if (!immutableCommits.has(ref)) {
      const { data } = await withTransientGitHubRetry(label, () =>
        github.rest.repos.getCommit({ owner, repo, ref })
      );
      if (data.sha !== ref) throw new Error("GitHub returned a different commit OID");
      immutableCommits.set(ref, data);
    }
    return immutableCommits.get(ref);
  }

  function isObsoletePullRequest(pullRequest) {
    return (
      pullRequest.state !== "open" ||
      pullRequest.head.sha !== headSha ||
      pullRequest.base.ref !== baseRef
    );
  }

  function logObsoletePullRequest(label, pullRequest) {
    core.info(
      `${label} ${baseRef}@${eventBaseSha}...${headSha}; current PR state/base/head is ${pullRequest.state}/${pullRequest.base.ref}/${pullRequest.head.sha}`
    );
  }

  function identityKey(identity) {
    return `${identity.sourceEvent}:${identity.baseRef}@${identity.baseSha}...${identity.headSha}#${identity.mergeSha}`;
  }

  async function findMatchingRuntimeImagesRun(sourceEvent, expectedDisplayTitle, identity) {
    const workflowRunQuery = {
      owner,
      repo,
      workflow_id: "runtime-images.yml",
      event: sourceEvent,
      per_page: 100,
    };
    if (sourceEvent === "pull_request") {
      workflowRunQuery.head_sha = identity.headSha;
    } else {
      const pullRequestCreatedAt = context.payload.pull_request.created_at;
      if (
        typeof pullRequestCreatedAt !== "string" ||
        Number.isNaN(Date.parse(pullRequestCreatedAt))
      ) {
        throw new Error("current pull request creation timestamp is unavailable");
      }
      workflowRunQuery.created = `${pullRequestCreatedAt}..*`;
    }
    const matchingRuns = [];
    await withTransientGitHubRetry(
      "runtime-images workflow lookup",
      async () => {
        matchingRuns.length = 0;
        for await (const response of github.paginate.iterator(
          github.rest.actions.listWorkflowRuns,
          workflowRunQuery
        )) {
          const runs = response.data ?? [];
          for (const run of runs) {
            if (
              run.event !== sourceEvent ||
              (sourceEvent === "pull_request" && run.head_sha !== identity.headSha) ||
              run.display_title !== expectedDisplayTitle
            ) {
              continue;
            }
            if (sourceEvent === "pull_request") {
              const pullRequests = run.pull_requests ?? [];
              if (
                pullRequests.length > 0 &&
                !pullRequests.some((pullRequest) =>
                  String(pullRequest.number) === prNumber &&
                  pullRequest.head?.sha === identity.headSha
                )
              ) {
                continue;
              }
            }
            const createdAt = Date.parse(run.created_at ?? "");
            if (!Number.isFinite(createdAt) || !positiveInteger(run.id)) {
              throw new Error("matching runtime-images run has invalid native chronology");
            }
            matchingRuns.push({ run, createdAt });
          }
        }
      }
    );
    matchingRuns.sort((left, right) => right.createdAt - left.createdAt || right.run.id - left.run.id);
    let newestPreExecutionCancellation = null;
    for (const candidate of matchingRuns) {
      const run = candidate.run;
      if (run.status === "completed" && run.conclusion === "cancelled" &&
          await isPreExecutionCancelledAttempt(run, expectedDisplayTitle, identity)) {
        newestPreExecutionCancellation ??= run;
        continue;
      }
      return run;
    }
    return newestPreExecutionCancellation;
  }

  async function resolveCurrentIdentity(label, requireCurrent = false) {
    let currentPullRequest;
    try {
      ({ data: currentPullRequest } = await withTransientGitHubRetry(
        "current pull request lookup",
        () => github.rest.pulls.get({
          owner,
          repo,
          pull_number: Number(prNumber),
        })
      ));
    } catch (error) {
      if (error instanceof TerminalGitHubRequestError) throw error;
      identityDiagnostic = `${label} could not resolve the current pull request: ${error.message}`;
      core.warning(identityDiagnostic);
      return null;
    }
    if (isObsoletePullRequest(currentPullRequest)) {
      logObsoletePullRequest(label, currentPullRequest);
      return { obsolete: true };
    }

    const canonicalPlayEligible =
      currentPullRequest.head?.repo?.full_name === repositoryName &&
      currentPullRequest.base?.repo?.full_name === repositoryName &&
      Array.isArray(currentPullRequest.labels) &&
      currentPullRequest.labels.some((label) => label?.name === "canonical-play-transition");
    try {
      // Edited events can omit a usable test-merge SHA. Only immutable
      // ordered parents authorize event proof; otherwise require the
      // independently verified current tuple's trusted refresh.
      const validEventTuple = /^[0-9a-f]{40}$/.test(eventBaseSha ?? "") &&
        /^[0-9a-f]{40}$/.test(eventMergeSha ?? "");
      let mergeCommit = null;
      if (!requireCurrent && validEventTuple) {
        try {
          mergeCommit = await immutableCommit(eventMergeSha, "event test-merge lookup");
        } catch (error) {
          if ((error?.status ?? error?.response?.status) !== 404) throw error;
        }
      }
      const parents = mergeCommit?.parents ?? [];
      if (
        !requireCurrent &&
        mergeCommit?.sha === eventMergeSha &&
        parents.length === 2 &&
        parents[0]?.sha === eventBaseSha &&
        parents[1]?.sha === headSha
      ) {
        identityDiagnostic = `resolved tested event identity ${baseRef}@${eventBaseSha}...${headSha}#${eventMergeSha}`;
        return {
          baseRef,
          baseSha: eventBaseSha,
          headSha,
          mergeSha: eventMergeSha,
          sourceEvent: "pull_request",
          canonicalPlayEligible,
        };
      }

      core.info(
        `Event test merge parents are not [${eventBaseSha}, ${headSha}]; checking for an exact trusted current-base smoke refresh.`
      );
      const { data: currentBaseRefData } = await withTransientGitHubRetry(
        "current base ref lookup",
        () => github.rest.git.getRef({
          owner,
          repo,
          ref: `heads/${baseRef}`,
        })
      );
      const currentBaseSha = currentBaseRefData.object?.sha;
      const currentMergeSha = currentPullRequest.merge_commit_sha;
      if (
        currentBaseRefData.ref !== `refs/heads/${baseRef}` ||
        !/^[0-9a-f]{40}$/.test(currentBaseSha ?? "") ||
        !/^[0-9a-f]{40}$/.test(currentMergeSha ?? "")
      ) {
        throw new Error("GitHub returned an invalid current base or test-merge SHA");
      }
      const currentMergeCommit = await immutableCommit(currentMergeSha, "current test-merge lookup");
      const currentParents = currentMergeCommit.parents ?? [];
      if (
        currentMergeCommit.sha !== currentMergeSha ||
        currentParents.length !== 2 ||
        currentParents[0]?.sha !== currentBaseSha ||
        currentParents[1]?.sha !== headSha
      ) {
        throw new Error(
          `current test merge parents are not [${currentBaseSha}, ${headSha}]`
        );
      }

      identityDiagnostic = `resolved trusted current-base identity ${baseRef}@${currentBaseSha}...${headSha}#${currentMergeSha}`;
      return {
        baseRef,
        baseSha: currentBaseSha,
        headSha,
        mergeSha: currentMergeSha,
        sourceEvent: "repository_dispatch",
        canonicalPlayEligible,
      };
    } catch (error) {
      if (error instanceof TerminalGitHubRequestError) throw error;
      identityDiagnostic = `${label} could not verify the event or trusted current-base test merge: ${error.message}`;
      core.warning(identityDiagnostic);
      return null;
    }
  }

  async function isCurrentPullRequestObsolete(label) {
    const { data: currentPullRequest } = await withTransientGitHubRetry(
      "current pull request lookup",
      () => github.rest.pulls.get({
        owner,
        repo,
        pull_number: Number(prNumber),
      })
    );
    if (!isObsoletePullRequest(currentPullRequest)) {
      return false;
    }
    logObsoletePullRequest(label, currentPullRequest);
    return true;
  }

  let currentIdentity = null;
  let incompleteRefreshKey = null;
  let incompleteRefreshObservedAt = null;
  let absentRefreshKey = null;
  let discoveredRefreshKey = null;
  let absentRefreshObservedAt = null;
  let requireCurrentIdentity = false;
  let cancelledRunId = null;
  let cancelledRunAttempt = null;
  let cancelledRunObservedAt = null;
  let cancelledReplacement = null;
  let cancelledRecoveryMoved = false;
  let cancelledTypedRecoveryKey = null;
  let cancelledTypedRecoveryObservedAt = null;
  async function verifySameTupleReplacementProof(replacement, identity) {
    if (replacement.event !== "repository_dispatch" ||
        !positiveInteger(replacement.id) || !positiveInteger(replacement.run_attempt) ||
        replacement.status !== "completed" || !["success", "failure"].includes(replacement.conclusion)) {
      return false;
    }
    const jobs = await withTransientGitHubRetry("same-tuple replacement exact jobs lookup", () =>
      github.paginate("GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs", {
        owner, repo, run_id: replacement.id, attempt_number: replacement.run_attempt, per_page: 100,
      })
    );
    if (!Array.isArray(jobs)) return false;
    const producers = jobs.filter((job) => job.name === canonicalSmokeJobName);
    if (producers.length > 1) return false;
    if (producers.length === 0) return "snapshot-pending";
    const candidate = producers[0];
    if ((candidate.id != null && !positiveInteger(candidate.id)) ||
        (candidate.run_id != null && candidate.run_id !== replacement.id) ||
        (Object.hasOwn(candidate, "run_attempt") && candidate.run_attempt !== replacement.run_attempt) ||
        (candidate.head_sha != null && replacement.head_sha != null &&
          candidate.head_sha !== replacement.head_sha) ||
        (candidate.check_run_url != null && candidate.id != null &&
          candidate.check_run_url !== `https://api.github.com/repos/${repositoryName}/check-runs/${candidate.id}`)) {
      return false;
    }
    if (candidate.id == null || candidate.run_id == null ||
        candidate.head_sha == null || candidate.check_run_url == null) return "snapshot-pending";
    if (candidate.status == null) {
      if (candidate.conclusion == null || candidate.conclusion === replacement.conclusion) {
        return "snapshot-pending";
      }
      return false;
    }
    if (candidate.status !== "completed" || candidate.conclusion == null) {
      if ((["queued", "in_progress", "waiting", "pending", "requested"].includes(candidate.status) ||
          candidate.status === "completed") && candidate.conclusion == null) return "snapshot-pending";
      return false;
    }
    if (candidate.conclusion !== replacement.conclusion) return false;
    if (candidate.steps != null && !Array.isArray(candidate.steps)) return false;
    if (replacement.conclusion === "success") {
      const markers = (candidate.steps ?? []).filter((step) =>
        step.name === "Known canonical transition PLAY failure with successful authenticated cleanup"
      );
      if (markers.length > 1) return false;
      const exceptionMarked = markers[0]?.status === "completed" && markers[0].conclusion === "success";
      if (!exceptionMarked) {
        // Contradictory ordinary proof cannot use the exception verifier.
        const proof = await verifyCanonicalSmokeProducer(replacement, candidate, identity, true);
        return proof === true ? "ordinary" : proof;
      }
    }
    const playProof = await verifyKnownPlayFailure(replacement, candidate, identity, true, true);
    if (playProof === true) return true;
    if (["snapshot-pending", "attempt-superseded"].includes(playProof)) return playProof;
    return false;
  }
  smokeGatePolling: while (Date.now() - started < timeoutMs) {
    if (pollIteration % pullRequestCheckInterval === 0 || !currentIdentity) {
      const resolvedIdentity = await resolveCurrentIdentity(
        "Stopping obsolete smoke gate for", requireCurrentIdentity
      );
      if (resolvedIdentity?.obsolete) {
        return;
      }
      currentIdentity = resolvedIdentity;
    }
    if (!currentIdentity) {
      core.info(`Waiting for a current PR identity before selecting runtime smoke: ${identityDiagnostic}`);
      await new Promise((resolve) => setTimeout(resolve, sleepMs));
      continue;
    }
    pollIteration += 1;

    const expectedDisplayTitle =
      `Build Runtime Images secure-pr-artifact pr-${prNumber} ` +
      `base-${currentIdentity.baseSha} head-${currentIdentity.headSha} ` +
      `merge-${currentIdentity.mergeSha} mode-required`;
    let matching;
    try {
      matching = await findMatchingRuntimeImagesRun(
        currentIdentity.sourceEvent,
        expectedDisplayTitle,
        currentIdentity
      );
    } catch (error) {
      if (!isTransientGitHubFailure(error)) throw error;
      core.warning(`Exact runtime producer inventory temporarily unavailable: ${error.message ?? String(error)}`);
      await new Promise((resolve) => setTimeout(resolve, sleepMs));
      continue;
    }
    let sameTupleCancellationDeadline = null;
    if (
      currentIdentity.sourceEvent === "pull_request" &&
      cancelledRunId !== null &&
      (matching?.id !== cancelledRunId ||
        matching.run_attempt !== cancelledRunAttempt ||
        matching.status !== "completed" ||
        matching.conclusion !== "cancelled")
    ) {
      cancelledRunId = null;
      cancelledRunAttempt = null;
      cancelledRunObservedAt = null;
      cancelledReplacement = null;
      incompleteRefreshKey = null;
      incompleteRefreshObservedAt = null;
    }
    if (
      currentIdentity.sourceEvent === "pull_request" &&
      matching?.status === "completed" &&
      matching.conclusion === "cancelled"
    ) {
      if (cancelledRunId !== matching.id || cancelledRunAttempt !== matching.run_attempt) {
        cancelledRunId = matching.id;
        cancelledRunAttempt = matching.run_attempt;
        cancelledRunObservedAt = Date.now();
        cancelledReplacement = null;
      }
      let replacement;
      try {
        replacement = await findMatchingRuntimeImagesRun(
          "repository_dispatch",
          expectedDisplayTitle,
          currentIdentity
        );
      } catch (error) {
        if (!isTransientGitHubFailure(error)) throw error;
        core.warning(`Exact cancelled-run replacement temporarily unavailable: ${error.message ?? String(error)}`);
      }
      if (positiveInteger(replacement?.id) && replacement.id <= matching.id) {
        replacement = null;
      }
      // Only native same-repository originals eligible for the trusted
      // Validation dispatcher reuse its existing prerequisite allowance.
      const recoverableCancellation = matching.event === "pull_request" &&
        matching.repository?.full_name === repositoryName &&
        matching.head_repository?.full_name === repositoryName &&
        isRuntimeSourceWorkflowPath(matching.path, matching.event, prNumber) && positiveInteger(matching.workflow_id) &&
        positiveInteger(matching.id) && positiveInteger(matching.run_attempt) &&
        matching.head_sha === currentIdentity.headSha && matching.display_title === expectedDisplayTitle &&
        typeof matching.head_branch === "string" && matching.head_branch.length > 0 &&
        matching.head_branch === context.payload.pull_request.head.ref;
      const cancellationDiscoveryMs = recoverableCancellation
        ? refreshDiscoveryTimeoutMs : cancelledReplacementTimeoutMs;
      const supersedingReplacement = cancelledReplacement && replacement &&
        positiveInteger(replacement.run_attempt) &&
        (replacement.id > cancelledReplacement.id ||
          (replacement.id === cancelledReplacement.id &&
            replacement.run_attempt > cancelledReplacement.run_attempt));
      if (!["cancelled", "timed_out"].includes(replacement?.conclusion) &&
          cancelledReplacement?.terminalObservedAt != null && !supersedingReplacement &&
          Date.now() - cancelledReplacement.terminalObservedAt >= completedSnapshotTimeoutMs) {
        core.setFailed("Cancelled runtime replacement did not expose complete exact smoke proof within the snapshot convergence allowance.");
        return;
      }
      if (!replacement) {
        if (recoverableCancellation && (pollIteration === 1 || pollIteration % pullRequestCheckInterval === 0)) {
          const liveIdentity = await resolveCurrentIdentity("Resolving live cancelled-run recovery tuple", true);
          if (liveIdentity?.obsolete) return;
          if (liveIdentity && identityKey({...liveIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
              identityKey(currentIdentity)) {
            cancelledRecoveryMoved = true;
            requireCurrentIdentity = true;
            currentIdentity = liveIdentity;
            continue smokeGatePolling;
          }
        }
        if ((!cancelledReplacement || cancelledReplacement.awaitingReplacement) &&
            Date.now() - cancelledRunObservedAt >= cancellationDiscoveryMs) {
          if (await isCurrentPullRequestObsolete("Stopping obsolete cancelled-run smoke gate for")) {
            return;
          }
          core.setFailed(
            `Cancelled runtime-images run ${cancelledRunId} has no exact repository_dispatch replacement ` +
            `after ${cancellationDiscoveryMs / 60000} minutes`
          );
          return;
        }
        core.info(
          `Exact pull_request runtime-images run ${matching.id} was cancelled; waiting for an exact repository_dispatch replacement.`
        );
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue;
      }
      // A typed replacement follows the live base, even if its old event
      // tuple already has a producer. Never switch the native original's
      // immutable comparison; this fence applies only to the replacement.
      const liveIdentity = await resolveCurrentIdentity("Fencing listed cancelled-run replacement", true);
      if (liveIdentity?.obsolete) return;
      if (!liveIdentity) {
        if ((!cancelledReplacement || cancelledReplacement.awaitingReplacement) &&
            Date.now() - cancelledRunObservedAt >= cancellationDiscoveryMs) {
          core.setFailed("Cancelled runtime replacement lacks a verified live PR tuple.");
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      const liveEventComparison = {...liveIdentity, sourceEvent: currentIdentity.sourceEvent};
      if (identityKey(liveEventComparison) !== identityKey(currentIdentity)) {
        cancelledRecoveryMoved = true;
        requireCurrentIdentity = true;
        currentIdentity = liveIdentity;
        continue smokeGatePolling;
      }
      // A listed same-tuple refresh is only speculative. Keep the
      // cancelled original authoritative until the exact typed attempt
      // and its terminal smoke proof have been freshly verified.
      if (!positiveInteger(replacement.id) || replacement.event !== "repository_dispatch" ||
          replacement.display_title !== expectedDisplayTitle ||
          (replacement.run_attempt != null && !positiveInteger(replacement.run_attempt))) {
        core.setFailed("Cancelled runtime replacement has an invalid exact attempt identity.");
        return;
      }
      if (cancelledReplacement && (replacement.id < cancelledReplacement.id ||
          (replacement.id === cancelledReplacement.id && positiveInteger(replacement.run_attempt) &&
            replacement.run_attempt < cancelledReplacement.run_attempt))) {
        core.setFailed("Cancelled runtime replacement regressed to an older run or attempt; refusing stale proof.");
        return;
      }
      if (positiveInteger(replacement.run_attempt) && (!cancelledReplacement ||
          replacement.id !== cancelledReplacement.id ||
          replacement.run_attempt !== cancelledReplacement.run_attempt)) {
        cancelledReplacement = {id: replacement.id, run_attempt: replacement.run_attempt, terminalObservedAt: null, sparseStatusObservedAt: null};
      }
      const cancelledOrTimedOut = replacement.status === "completed" &&
        ["cancelled", "timed_out"].includes(replacement.conclusion);
      let ordinaryTypedFailure = false;
      if (!cancelledOrTimedOut) {
        try {
          ordinaryTypedFailure = await provesOrdinaryTypedFailure(replacement, currentIdentity);
        } catch (error) {
          if (!isTransientGitHubFailure(error)) throw error;
          core.warning(`Exact typed failure proof temporarily unavailable: ${error.message ?? String(error)}`);
          await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
          continue smokeGatePolling;
        }
      }
      if (ordinaryTypedFailure === "snapshot-pending") {
        const snapshotKey = `same-tuple-replacement:${identityKey(currentIdentity)}:${replacement.id}:${replacement.run_attempt}`;
        if (incompleteRefreshKey !== snapshotKey) {
          incompleteRefreshKey = snapshotKey;
          incompleteRefreshObservedAt = Date.now();
        }
        if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
          core.setFailed("Terminal typed failure did not expose complete smoke-job proof within the snapshot convergence allowance.");
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
        continue smokeGatePolling;
      }
      if (cancelledOrTimedOut || ordinaryTypedFailure === true) {
        if (cancelledOrTimedOut && !isReplaceableTypedProducer(replacement, currentIdentity)) {
          core.setFailed("Cancelled or timed-out typed runtime producer has an invalid source identity.");
          return;
        }
        cancelledReplacement.awaitingReplacement = true;
        cancelledReplacement.terminalObservedAt = null;
        incompleteRefreshKey = null;
        incompleteRefreshObservedAt = null;
        if (Date.now() - cancelledRunObservedAt >= cancellationDiscoveryMs) {
          core.setFailed("Cancelled runtime replacement has no newer exact producer within the recovery allowance.");
          return;
        }
        core.info(`Exact typed replacement ${replacement.id}/${replacement.run_attempt} ended ${replacement.conclusion}; waiting for a newer exact producer.`);
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (cancelledReplacement?.id === replacement.id) {
        if (replacement.status == null) {
          cancelledReplacement.sparseStatusObservedAt ??= Date.now();
          if (Date.now() - cancelledReplacement.sparseStatusObservedAt >= completedSnapshotTimeoutMs) {
            core.setFailed("Cancelled runtime replacement did not expose exact status within the snapshot convergence allowance.");
            return;
          }
        } else {
          cancelledReplacement.sparseStatusObservedAt = null;
          if (replacement.status === "completed") cancelledReplacement.terminalObservedAt ??= Date.now();
        }
      }
      // Discovery bounds absence, not execution of an identified replacement.
      // Its completion still shares the unchanged overall Smoke deadline.
      sameTupleCancellationDeadline = cancelledReplacement
        ? started + timeoutMs : cancelledRunObservedAt + cancellationDiscoveryMs;
      const snapshotAttempt = replacement.run_attempt ??
        (cancelledReplacement?.id === replacement.id ? cancelledReplacement.run_attempt : "missing");
      const replacementProofKey =
        `same-tuple-replacement:${identityKey(currentIdentity)}:${replacement.id}:${snapshotAttempt}`;
      if (replacement.status === "completed" &&
          incompleteRefreshKey !== replacementProofKey) {
        incompleteRefreshKey = replacementProofKey;
        incompleteRefreshObservedAt = Date.now();
      }
      if (incompleteRefreshKey === replacementProofKey &&
          Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
        core.setFailed("Cancelled runtime replacement did not expose complete exact smoke proof within the snapshot convergence allowance.");
        return;
      }
      if (replacement.status !== "completed") {
        const knownNonterminal = ["queued", "in_progress", "waiting", "pending", "requested"]
          .includes(replacement.status);
        if ((replacement.status != null && !knownNonterminal) ||
            (knownNonterminal && replacement.conclusion != null) ||
            (replacement.conclusion != null && !["success", "failure"].includes(replacement.conclusion))) {
          core.setFailed("Cancelled runtime replacement has an invalid nonterminal identity.");
          return;
        }
        if (Date.now() >= sameTupleCancellationDeadline) {
          core.setFailed(
            `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
            `after ${cancellationDiscoveryMs / 60000} minutes`
          );
          return;
        }
        core.info(`Exact repository_dispatch run ${replacement.id} has incomplete/nonterminal status; ` +
          `retaining cancelled pull_request run ${cancelledRunId} until replacement proof is complete.`);
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (replacement.conclusion != null && !["success", "failure"].includes(replacement.conclusion)) {
        core.setFailed("Cancelled runtime replacement has an invalid terminal conclusion.");
        return;
      }
      if (replacement.run_attempt == null || replacement.conclusion == null) {
        if (Date.now() >= sameTupleCancellationDeadline) {
          core.setFailed(
            `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
            `after ${cancellationDiscoveryMs / 60000} minutes`
          );
          return;
        }
        core.info(`Exact repository_dispatch run ${replacement.id} has sparse terminal metadata; retaining the cancelled original.`);
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      let replacementProof;
      try {
        replacementProof = await verifySameTupleReplacementProof(replacement, currentIdentity);
      } catch (error) {
        if (error instanceof TerminalGitHubRequestError) throw error;
        if (error?.status === 404) {
          replacementProof = false;
        } else {
          if (!isTransientGitHubFailure(error)) throw error;
          core.warning(`Exact cancelled-run replacement proof is temporarily unavailable: ${error.message ?? String(error)}`);
          replacementProof = "transient-pending";
        }
      }
      if (replacementProof === "transient-pending" || replacementProof === "snapshot-pending" ||
          replacementProof === "attempt-superseded") {
        if (Date.now() >= sameTupleCancellationDeadline) {
          core.setFailed(
            `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
            `after ${cancellationDiscoveryMs / 60000} minutes`
          );
          return;
        }
        core.info(`Exact repository_dispatch run ${replacement.id} is not yet freshly proven; retaining the cancelled original.`);
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (replacementProof !== "ordinary" && replacementProof !== true) {
        // A disproven speculative replacement cannot settle the gate.
        // Only a fresh original rerun or converged exact proof can recover.
        if (replacement.conclusion === "success" || Date.now() >= sameTupleCancellationDeadline) {
          core.setFailed("Cancelled runtime replacement has contradictory identity or invalid terminal smoke proof. The original did not expose a terminal PR Full-Stack Smoke job and smoke step.");
          return;
        }
        core.warning(`Rejecting exact repository_dispatch run ${replacement.id}/${replacement.run_attempt}; retaining the original within the terminal snapshot allowance.`);
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (Date.now() >= sameTupleCancellationDeadline) {
        core.setFailed(
          `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
          `after ${cancellationDiscoveryMs / 60000} minutes`
        );
        return;
      }
      let finalIdentity = await resolveCurrentIdentity("Fencing proven cancelled-run replacement", true);
      if (finalIdentity?.obsolete) return;
      if (!finalIdentity || identityKey({...finalIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
          identityKey(currentIdentity)) {
        if (finalIdentity) {
          cancelledRecoveryMoved = true;
          requireCurrentIdentity = true;
          currentIdentity = finalIdentity;
        }
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (!await isCurrentCanonicalAttempt(replacement)) {
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      finalIdentity = await resolveCurrentIdentity("Fencing proven cancelled-run replacement", true);
      if (finalIdentity?.obsolete) return;
      if (!finalIdentity || identityKey({...finalIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
          identityKey(currentIdentity)) {
        if (finalIdentity) {
          cancelledRecoveryMoved = true;
          requireCurrentIdentity = true;
          currentIdentity = finalIdentity;
        }
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (replacementProof !== "ordinary" && Date.now() < sameTupleCancellationDeadline) {
        const playIdentity = await resolveCurrentIdentity("Fencing cancelled-run PLAY exception", true);
        if (playIdentity?.obsolete) return;
        if (!playIdentity || identityKey({...playIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
            identityKey(currentIdentity)) {
          if (playIdentity) {
            cancelledRecoveryMoved = true;
            requireCurrentIdentity = true;
            currentIdentity = playIdentity;
          }
          continue smokeGatePolling;
        }
        if (!playIdentity.canonicalPlayEligible) {
          core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
          return;
        }
      }
      if (Date.now() < sameTupleCancellationDeadline && !await isCurrentCanonicalAttempt(replacement)) {
        if (Date.now() < sameTupleCancellationDeadline) {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
        }
        continue smokeGatePolling;
      }
      // Final identity/attempt reads consume the same absolute allowance.
      if (Date.now() >= sameTupleCancellationDeadline) {
        core.setFailed(
          `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
          `after ${cancellationDiscoveryMs / 60000} minutes`
        );
        return;
      }
      const eligibleIdentity = await resolveCurrentIdentity("Fencing proven cancelled-run replacement", true);
      if (eligibleIdentity?.obsolete) return;
      if (!eligibleIdentity ||
          identityKey({...eligibleIdentity, sourceEvent: currentIdentity.sourceEvent}) !== identityKey(currentIdentity)) {
        if (eligibleIdentity) {
          cancelledRecoveryMoved = true;
          requireCurrentIdentity = true;
          currentIdentity = eligibleIdentity;
        }
        continue smokeGatePolling;
      }
      if (Date.now() >= sameTupleCancellationDeadline) {
        core.setFailed(
          `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
          `after ${cancellationDiscoveryMs / 60000} minutes`
        );
        return;
      }
      if (!await isCurrentCanonicalAttempt(replacement, sameTupleCancellationDeadline)) {
        if (Date.now() < sameTupleCancellationDeadline) {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
        }
        continue smokeGatePolling;
      }
      const finalEligibleIdentity = await resolveCurrentIdentity("Confirming typed cancelled-run replacement comparison", true);
      if (finalEligibleIdentity?.obsolete) return;
      if (!finalEligibleIdentity ||
          identityKey({...finalEligibleIdentity, sourceEvent: currentIdentity.sourceEvent}) !== identityKey(currentIdentity)) {
        if (finalEligibleIdentity) {
          cancelledRecoveryMoved = true;
          requireCurrentIdentity = true;
          currentIdentity = finalEligibleIdentity;
        }
        continue smokeGatePolling;
      }
      if (Date.now() >= sameTupleCancellationDeadline) {
        core.setFailed(
          `Cancelled runtime-images run ${cancelledRunId} has no freshly proven exact replacement ` +
          `after ${cancellationDiscoveryMs / 60000} minutes`
        );
        return;
      }
      if (replacementProof === "ordinary") {
        core.info(`Exact repository_dispatch replacement ${replacement.id}/${replacement.run_attempt} passed full-stack smoke and authenticated cleanup.`);
        return;
      }
      if (!finalEligibleIdentity.canonicalPlayEligible) {
        core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
        return;
      }
      core.setOutput("known_play_exception", "true");
      core.warning("Canonical PLAY transition exception accepted; no runtime qualification or image publication.");
      return;
    }
    if (matching) {
      core.info(`Found runtime-images run ${matching.id} with status=${matching.status} conclusion=${matching.conclusion}`);
      if (matching.event === "repository_dispatch" && matching.status === "completed" &&
          matching.conclusion == null) {
        if (matching.run_attempt != null && !positiveInteger(matching.run_attempt)) {
          core.setFailed("Typed runtime smoke producer lacks an exact attempt.");
          return;
        }
        // A sparse run-list row must be re-listed; a jobs read cannot
        // supply its conclusion. Null and absent share one bounded age.
        const snapshotKey = `typed-list-conclusion:${matching.id}:${matching.run_attempt ?? "missing"}:${identityKey(currentIdentity)}`;
        if (incompleteRefreshKey !== snapshotKey) {
          incompleteRefreshKey = snapshotKey;
          incompleteRefreshObservedAt = Date.now();
        }
        if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
          core.setFailed("Completed typed runtime producer lacks a conclusion within the snapshot convergence allowance.");
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
        continue smokeGatePolling;
      }
      const cancelledOrTimedOut = matching.event === "repository_dispatch" && matching.status === "completed" &&
        ["cancelled", "timed_out"].includes(matching.conclusion);
      let ordinaryTypedFailure = false;
      if (!cancelledOrTimedOut) {
        try {
          ordinaryTypedFailure = await provesOrdinaryTypedFailure(matching, currentIdentity);
        } catch (error) {
          if (!isTransientGitHubFailure(error)) throw error;
          core.warning(`Exact typed failure proof temporarily unavailable: ${error.message ?? String(error)}`);
          await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
          continue smokeGatePolling;
        }
      }
      if (ordinaryTypedFailure === "snapshot-pending") {
        const snapshotKey = `direct:${identityKey(currentIdentity)}:${matching.id}:${matching.run_attempt}`;
        if (incompleteRefreshKey !== snapshotKey) {
          incompleteRefreshKey = snapshotKey;
          incompleteRefreshObservedAt = Date.now();
        }
        if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
          core.setFailed("Terminal typed failure did not expose complete smoke-job proof within the snapshot convergence allowance.");
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
        continue smokeGatePolling;
      }
      if (cancelledOrTimedOut || ordinaryTypedFailure === true) {
        if (cancelledOrTimedOut && !isReplaceableTypedProducer(matching, currentIdentity)) {
          core.setFailed("Cancelled or timed-out typed runtime producer has an invalid source identity.");
          return;
        }
        const recoveryKey = identityKey(currentIdentity);
        if (cancelledTypedRecoveryKey !== recoveryKey) {
          cancelledTypedRecoveryKey = recoveryKey;
          cancelledTypedRecoveryObservedAt = Date.now();
        }
        if (Date.now() - cancelledTypedRecoveryObservedAt >= refreshDiscoveryTimeoutMs) {
          core.setFailed(cancelledOrTimedOut
            ? "Cancelled or timed-out typed runtime producer has no newer exact producer within the recovery allowance."
            : "Failed typed runtime producer has no newer exact producer within the recovery allowance.");
          return;
        }
        core.info(`Exact typed runtime producer ${matching.id}/${matching.run_attempt} ended ${matching.conclusion}; waiting for a newer exact producer.`);
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      if (matching.status !== "completed") {
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue;
      }
      if (matching.conclusion !== "success") {
        if (await isCurrentPullRequestObsolete("Stopping obsolete failed smoke gate for")) {
          return;
        }
        if (["failure", "timed_out"].includes(matching.conclusion) && repositoryName === "benhook1013/FireMUD" &&
            ["pull_request", "repository_dispatch"].includes(matching.event)) {
          let knownPlayVerified = false;
          let refreshVerified = false;
          let verifiedRefreshRun = null;
          try {
            const jobs = await withTransientGitHubRetry("canonical transition PLAY failure jobs lookup", () =>
              github.paginate("GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs", {
                owner, repo, run_id: matching.id, attempt_number: matching.run_attempt, per_page: 100,
              })
            );
            const candidate = jobs.find((job) => job.name === canonicalSmokeJobName);
            const directRefresh = matching.event === "repository_dispatch" && matching.conclusion === "failure";
            const directProof = matching.conclusion !== "failure" ? false
              : (directRefresh || Boolean(candidate)) && await verifyKnownPlayFailure(matching, candidate, currentIdentity, directRefresh);
            if (directProof === "attempt-superseded") {
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            knownPlayVerified = directProof === true;
            if (directRefresh && directProof === "snapshot-pending") {
              const snapshotKey = `direct:${identityKey(currentIdentity)}:${matching.id}:${matching.run_attempt}`;
              if (incompleteRefreshKey !== snapshotKey) {
                incompleteRefreshKey = snapshotKey;
                incompleteRefreshObservedAt = Date.now();
              }
              if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
                if (sameTupleCancellationDeadline !== null && Date.now() < sameTupleCancellationDeadline) {
                  await new Promise((resolve) => setTimeout(resolve, sleepMs));
                  continue smokeGatePolling;
                }
                core.setFailed("Terminal canonical refresh did not expose complete smoke-job proof within the snapshot convergence allowance.");
                return;
              }
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
          } catch (error) {
            if (error instanceof TerminalGitHubRequestError) throw error;
            if (isTransientGitHubFailure(error) && (matching.event !== "pull_request" ||
                context.payload.pull_request.head.repo?.full_name !== repositoryName)) {
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            // Unavailable original proof cannot attest that original, but
            // must not starve the independent exact-refresh proof below.
            core.warning(`Canonical PLAY transition exception proof is unavailable: ${error?.message ?? String(error)}`);
          }
          try {
            if (!knownPlayVerified) {
              // Direct event proof remains immutable. Its refresh fallback must
              // follow base movement even before any old refresh becomes visible.
              if (matching.event === "pull_request" &&
                  context.payload.pull_request.head.repo?.full_name === repositoryName) {
                const liveIdentity = await resolveCurrentIdentity(
                  "Resolving current canonical refresh identity", true);
                if (liveIdentity?.obsolete) return;
                if (!liveIdentity) {
                  await new Promise((resolve) => setTimeout(resolve, sleepMs));
                  continue smokeGatePolling;
                }
                if (identityKey({...liveIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
                    identityKey(currentIdentity)) {
                  requireCurrentIdentity = true;
                  currentIdentity = liveIdentity;
                  continue smokeGatePolling;
                }
              }
              const refreshProof = await verifyFailedPullCanonicalRefresh(matching, currentIdentity);
              const refreshKey = `${matching.id}:${identityKey(currentIdentity)}`;
              const replaceableRefresh = ["cancelled", "timed_out", "replaceable-failure"].includes(refreshProof);
              if (replaceableRefresh) discoveredRefreshKey = null;
              if ((refreshProof === "absent" && discoveredRefreshKey !== refreshKey) || replaceableRefresh) {
                const missingKey = refreshKey;
                if (absentRefreshKey !== missingKey) {
                  absentRefreshKey = missingKey;
                  absentRefreshObservedAt = Date.now();
                }
                if (Date.now() - absentRefreshObservedAt >= refreshDiscoveryTimeoutMs) {
                  core.setFailed(`Failed runtime-images run ${matching.id} has no exact canonical refresh ` +
                    `after ${refreshDiscoveryTimeoutMs / 60000} minutes`);
                  return;
                }
              } else {
                if (refreshProof !== "absent") discoveredRefreshKey = refreshKey;
                absentRefreshKey = null;
                absentRefreshObservedAt = null;
              }
              const snapshotPending = refreshProof?.status === "snapshot-pending";
              if (snapshotPending) {
                const snapshotKey = `${refreshKey}:${refreshProof.run.id}:${refreshProof.run.run_attempt ?? "missing"}`;
                if (incompleteRefreshKey !== snapshotKey) {
                  incompleteRefreshKey = snapshotKey;
                  incompleteRefreshObservedAt = Date.now();
                }
                if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
                  core.setFailed("Terminal canonical refresh did not expose complete smoke-job proof within the snapshot convergence allowance.");
                  return;
                }
              } else {
                incompleteRefreshKey = null;
                incompleteRefreshObservedAt = null;
              }
              if (refreshProof === "pending" || refreshProof === "absent" || replaceableRefresh || snapshotPending) {
                core.info("Exact canonical refresh is pending; continuing within the existing smoke-gate deadline.");
                await new Promise((resolve) => setTimeout(resolve, sleepMs));
                continue smokeGatePolling;
              }
              if (refreshProof === false && matching.event === "pull_request" &&
                  context.payload.pull_request.head.repo?.full_name === repositoryName) {
                // A rejected proof may have observed base movement during its
                // live reads. Follow that new tuple, never accept the old proof.
                const liveIdentity = await resolveCurrentIdentity(
                  "Rechecking rejected canonical refresh identity", true);
                if (liveIdentity?.obsolete) return;
                if (!liveIdentity) {
                  await new Promise((resolve) => setTimeout(resolve, sleepMs));
                  continue smokeGatePolling;
                }
                if (identityKey({...liveIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
                    identityKey(currentIdentity)) {
                  requireCurrentIdentity = true;
                  currentIdentity = liveIdentity;
                  continue smokeGatePolling;
                }
              }
              if (refreshProof?.status === "ordinary") {
                const freshIdentity = await resolveCurrentIdentity("Fencing exact passing typed smoke recovery", true);
                if (freshIdentity?.obsolete) return;
                if (!freshIdentity || identityKey({...freshIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
                    identityKey(currentIdentity)) {
                  if (freshIdentity) {
                    requireCurrentIdentity = true;
                    currentIdentity = freshIdentity;
                  }
                  continue smokeGatePolling;
                }
                if (!await isCurrentCanonicalAttempt(refreshProof.run)) {
                  await new Promise((resolve) => setTimeout(resolve, sleepMs));
                  continue smokeGatePolling;
                }
                if (Date.now() - started >= timeoutMs) break smokeGatePolling;
                const finalIdentity = await resolveCurrentIdentity("Fencing exact passing typed smoke recovery", true);
                if (finalIdentity?.obsolete) return;
                if (!finalIdentity || identityKey({...finalIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
                    identityKey(currentIdentity)) {
                  if (finalIdentity) {
                    requireCurrentIdentity = true;
                    currentIdentity = finalIdentity;
                  }
                  continue smokeGatePolling;
                }
                if (Date.now() - started >= timeoutMs) break smokeGatePolling;
                if (!await isCurrentCanonicalAttempt(refreshProof.run)) {
                  await new Promise((resolve) => setTimeout(resolve, sleepMs));
                  continue smokeGatePolling;
                }
                if (Date.now() - started >= timeoutMs) break smokeGatePolling;
                const acceptedIdentity = await resolveCurrentIdentity("Accepting exact passing typed smoke recovery", true);
                if (acceptedIdentity?.obsolete) return;
                if (!acceptedIdentity || identityKey({...acceptedIdentity, sourceEvent: currentIdentity.sourceEvent}) !==
                    identityKey(currentIdentity)) {
                  if (acceptedIdentity) {
                    requireCurrentIdentity = true;
                    currentIdentity = acceptedIdentity;
                  }
                  continue smokeGatePolling;
                }
                if (!await isCurrentCanonicalAttempt(refreshProof.run, started + timeoutMs)) {
                  if (Date.now() - started >= timeoutMs) break smokeGatePolling;
                  await new Promise((resolve) => setTimeout(resolve, sleepMs));
                  continue smokeGatePolling;
                }
                const finalComparison = await resolveCurrentIdentity("Accepting exact passing typed smoke recovery", true);
                if (finalComparison?.obsolete) return;
                if (!finalComparison || identityKey({...finalComparison, sourceEvent: currentIdentity.sourceEvent}) !==
                    identityKey(currentIdentity)) {
                  if (finalComparison) {
                    requireCurrentIdentity = true;
                    currentIdentity = finalComparison;
                  }
                  continue smokeGatePolling;
                }
                if (Date.now() - started >= timeoutMs) break smokeGatePolling;
                return;
              }
              knownPlayVerified = refreshProof?.status === "verified" &&
                positiveInteger(refreshProof.run?.id) && refreshProof.run.id > matching.id &&
                positiveInteger(refreshProof.run?.run_attempt) &&
                ["success", "failure"].includes(refreshProof.run?.conclusion);
              refreshVerified = knownPlayVerified;
              if (refreshVerified) verifiedRefreshRun = refreshProof.run;
            }
          } catch (error) {
            if (error instanceof TerminalGitHubRequestError) throw error;
            if (isTransientGitHubFailure(error)) {
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            core.warning(`Canonical PLAY transition exception proof is unavailable: ${error?.message ?? String(error)}`);
          }
          if (knownPlayVerified) {
            const selectedProofRun = verifiedRefreshRun ?? matching;
            const needsLiveTuple = refreshVerified || matching.event === "repository_dispatch";
            const freshIdentity = await resolveCurrentIdentity(
              "Stopping stale canonical transition PLAY exception", requireCurrentIdentity || needsLiveTuple);
            // Original event proof keeps its immutable tuple semantics. Refreshed
            // proof additionally requires the live base and test merge right now.
            const comparableFreshIdentity = needsLiveTuple && freshIdentity
              ? {...freshIdentity, sourceEvent: currentIdentity.sourceEvent}
              : freshIdentity;
            if (freshIdentity?.obsolete) return;
            if (!freshIdentity) {
              // Unknown identity is not tuple movement: retain the failed-run age constraint.
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            if (identityKey(comparableFreshIdentity) !== identityKey(currentIdentity)) {
              if (needsLiveTuple) requireCurrentIdentity = true;
              currentIdentity = freshIdentity;
              continue smokeGatePolling;
            }
            if (!freshIdentity.canonicalPlayEligible) {
              core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
              return;
            }
            if (!await isCurrentCanonicalAttempt(selectedProofRun)) {
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            // Observe the typed comparison before and after the final attempt
            // lookup. Native proof retains its immutable event comparison.
            for (let pass = 0; pass < (needsLiveTuple ? 3 : 1); pass++) {
              if (Date.now() - started >= timeoutMs) break smokeGatePolling;
              if ((pass > 0 || !needsLiveTuple) &&
                  !await isCurrentCanonicalAttempt(selectedProofRun, started + timeoutMs)) {
                if (Date.now() - started >= timeoutMs) break smokeGatePolling;
                await new Promise((resolve) => setTimeout(resolve, sleepMs));
                continue smokeGatePolling;
              }
              if (Date.now() - started >= timeoutMs) break smokeGatePolling;
              const finalIdentity = await resolveCurrentIdentity(
                "Stopping stale canonical transition PLAY exception", requireCurrentIdentity || needsLiveTuple);
              const comparableFinalIdentity = needsLiveTuple && finalIdentity
                ? {...finalIdentity, sourceEvent: currentIdentity.sourceEvent}
                : finalIdentity;
              if (finalIdentity?.obsolete) return;
              if (!finalIdentity || identityKey(comparableFinalIdentity) !== identityKey(currentIdentity)) {
                if (finalIdentity) {
                  if (needsLiveTuple) requireCurrentIdentity = true;
                  currentIdentity = finalIdentity;
                }
                continue smokeGatePolling;
              }
              if (!finalIdentity.canonicalPlayEligible) {
                core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
                return;
              }
            }
            if (Date.now() - started >= timeoutMs) break smokeGatePolling;
            core.setOutput("known_play_exception", "true");
            core.warning("Canonical PLAY transition exception accepted: LOGIN succeeded, direct backend PLAY failed ERROR ENTITLEMENT_UNAVAILABLE. No runtime qualification or image publication.");
            await core.summary.addHeading("Canonical PLAY transition exception accepted")
              .addRaw("Known PLAY failed: ERROR ENTITLEMENT_UNAVAILABLE after LOGIN. Held-admission qualification and authenticated cleanup passed. No runtime qualification, image export, or publication.")
              .write();
            return;
          }
        }
        if (sameTupleCancellationDeadline !== null && Date.now() < sameTupleCancellationDeadline) {
          core.info("Cancelled-run replacement did not supply proof; checking again for the original attempt.");
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        core.setFailed(
          `Runtime images run ${matching.id} did not complete successfully: run=${matching.conclusion}`
        );
        return;
      }

      async function fenceCompletedRuntimeIdentity(label) {
        const resolved = await resolveCurrentIdentity(
          label, requireCurrentIdentity || matching.event === "repository_dispatch");
        if (!resolved || resolved.obsolete || sameTupleCancellationDeadline === null) return resolved;
        const eventComparison = {...resolved, sourceEvent: currentIdentity.sourceEvent};
        if (identityKey(eventComparison) === identityKey(currentIdentity)) return eventComparison;
        cancelledRecoveryMoved = true;
        requireCurrentIdentity = true;
        return resolved;
      }
      const latestIdentity = await fenceCompletedRuntimeIdentity("Stopping stale completed smoke gate for");
      if (latestIdentity?.obsolete) {
        return;
      }
      if (!latestIdentity || identityKey(latestIdentity) !== identityKey(currentIdentity)) {
        currentIdentity = latestIdentity;
        core.info(
          `Runtime images run ${matching.id} was not accepted because the current PR identity changed or is unavailable; waiting for a fresh exact run.`
        );
        continue;
      }

      if (cancelledRecoveryMoved && matching.event === "repository_dispatch") {
        if (matching.run_attempt != null && !positiveInteger(matching.run_attempt)) {
          core.setFailed("Typed runtime smoke producer lacks an exact attempt.");
          return;
        }
        if (matching.run_attempt == null) {
          // Re-list a sparse terminal inventory row before any exact proof lookup.
          const snapshotKey = `cancelled-move-list:${matching.id}:${identityKey(currentIdentity)}`;
          if (incompleteRefreshKey !== snapshotKey) {
            incompleteRefreshKey = snapshotKey;
            incompleteRefreshObservedAt = Date.now();
          }
          if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
            core.setFailed("Moved cancelled-run recovery lacks an exact attempt within the snapshot convergence allowance.");
            return;
          }
          await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
          continue smokeGatePolling;
        }
        let proof;
        try {
          const ordinaryProducerProof = matching.conclusion === "success" &&
            await verifyCanonicalSmokeProducer(matching, null, currentIdentity, true);
          const ordinaryProducerVerified = ordinaryProducerProof === true;
          proof = ordinaryProducerVerified ? "ordinary" :
            await verifyKnownPlayFailure(matching, null, currentIdentity, true, true);
          if (proof === false && ["snapshot-pending", "attempt-superseded"].includes(ordinaryProducerProof)) {
            proof = ordinaryProducerProof;
          }
          if (proof === "ordinary" && !ordinaryProducerVerified) {
            const ordinaryProof = await verifyCanonicalSmokeProducer(matching, null, currentIdentity, true);
            if (ordinaryProof !== true) {
              proof = ["snapshot-pending", "attempt-superseded"].includes(ordinaryProof)
                ? ordinaryProof : false;
            }
          }
        } catch (error) {
          if (error instanceof TerminalGitHubRequestError) throw error;
          if (!isTransientGitHubFailure(error)) throw error;
          core.warning(
            `Moved cancelled-run smoke proof is temporarily unavailable; retaining bounded polling: ${error.message ?? String(error)}`
          );
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (proof === "attempt-superseded") {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (proof === "snapshot-pending") {
          const snapshotKey = `cancelled-move:${matching.id}:${matching.run_attempt}:${identityKey(currentIdentity)}`;
          if (incompleteRefreshKey !== snapshotKey) {
            incompleteRefreshKey = snapshotKey;
            incompleteRefreshObservedAt = Date.now();
          }
          if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
            core.setFailed("Moved cancelled-run recovery timed out waiting for authenticated smoke proof.");
            return;
          }
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (proof !== "ordinary" && proof !== true) {
          core.setFailed("Moved cancelled-run recovery did not supply authenticated smoke proof.");
          return;
        }
        let freshIdentity = await resolveCurrentIdentity("Fencing moved cancelled-run recovery", true);
        if (freshIdentity?.obsolete) return;
        if (!freshIdentity || identityKey(freshIdentity) !== identityKey(currentIdentity)) {
          if (freshIdentity) currentIdentity = freshIdentity;
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (!await isCurrentCanonicalAttempt(matching)) {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        freshIdentity = await resolveCurrentIdentity(proof === "ordinary"
          ? "Fencing moved cancelled-run recovery" : "Fencing moved cancelled-run PLAY exception", true);
        if (freshIdentity?.obsolete) return;
        if (!freshIdentity || identityKey(freshIdentity) !== identityKey(currentIdentity)) {
          if (freshIdentity) currentIdentity = freshIdentity;
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (proof !== "ordinary" && !freshIdentity.canonicalPlayEligible) {
          core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
          return;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        if (!await isCurrentCanonicalAttempt(matching)) {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        freshIdentity = await resolveCurrentIdentity("Fencing moved cancelled-run recovery acceptance", true);
        if (freshIdentity?.obsolete) return;
        if (!freshIdentity || identityKey(freshIdentity) !== identityKey(currentIdentity)) {
          if (freshIdentity) currentIdentity = freshIdentity;
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        if (!await isCurrentCanonicalAttempt(matching, started + timeoutMs)) {
          if (Date.now() - started >= timeoutMs) break smokeGatePolling;
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        freshIdentity = await resolveCurrentIdentity("Fencing moved cancelled-run recovery acceptance", true);
        if (freshIdentity?.obsolete) return;
        if (!freshIdentity || identityKey(freshIdentity) !== identityKey(currentIdentity)) {
          if (freshIdentity) currentIdentity = freshIdentity;
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        if (proof === "ordinary") return;
        if (!freshIdentity.canonicalPlayEligible) {
          core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
          return;
        }
        core.setOutput("known_play_exception", "true");
        core.warning("Canonical PLAY transition exception accepted; no runtime qualification or image publication.");
        return;
      }

      let fullSmokeJob = null;
      let fullSmokeStep = null;
      let canonicalProducerVerified = false;
      const typedRuntimeProof = matching.event === "repository_dispatch";
      if (matching.run_attempt != null && !positiveInteger(matching.run_attempt)) {
        core.setFailed(typedRuntimeProof ? "Typed runtime smoke producer lacks an exact attempt." :
          "Native runtime smoke producer lacks an exact attempt.");
        return;
      }
      async function failNonTerminalSnapshot(reason) {
        if (await isCurrentPullRequestObsolete("Stopping obsolete stale-snapshot smoke gate for")) {
          return;
        }
        core.setFailed(
          `Runtime images run ${matching.id} did not expose a terminal PR Full-Stack Smoke job and smoke step ` +
          `${reason}: ` +
          `job=${fullSmokeJob?.status ?? "missing"}/${fullSmokeJob?.conclusion ?? "unknown"}, ` +
          `step=${fullSmokeStep?.status ?? "missing"}/${fullSmokeStep?.conclusion ?? "unknown"}`
        );
      }
      if (matching.run_attempt == null || matching.head_sha == null) {
        // Retrying the jobs lookup cannot fill a sparse run-list row.
        const snapshotKey = `typed-list-identity:${matching.id}:${matching.run_attempt ?? "missing"}:${identityKey(currentIdentity)}`;
        if (incompleteRefreshKey !== snapshotKey) {
          incompleteRefreshKey = snapshotKey;
          incompleteRefreshObservedAt = Date.now();
        }
        if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
          await failNonTerminalSnapshot(`without the ${typedRuntimeProof ? "typed" : "native"} run-list attempt or head SHA`);
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, snapshotSleepMs));
        continue smokeGatePolling;
      }
      const maxCompletedJobSnapshotRetries = 8;
      for (
        let completedJobSnapshotAttempt = 0;
        completedJobSnapshotAttempt <= maxCompletedJobSnapshotRetries;
        completedJobSnapshotAttempt += 1
      ) {
        const remainingBeforeJobLookupMs = timeoutMs - (Date.now() - started);
        if (remainingBeforeJobLookupMs <= 0) {
          await failNonTerminalSnapshot("before the workflow deadline");
          return;
        }
        let jobs;
        try {
          jobs = await withTransientGitHubRetry(
            "runtime-images job lookup",
            () => github.paginate(
              "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs",
              {
                owner,
                repo,
                run_id: matching.id,
                attempt_number: matching.run_attempt,
                per_page: 100,
              }
            )
          );
        } catch (error) {
          if (error instanceof TerminalGitHubRequestError) throw error;
          if (!isTransientGitHubFailure(error)) throw error;
          core.warning(`Runtime job snapshot is temporarily unavailable: ${error.message ?? String(error)}`);
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (await isCurrentPullRequestObsolete("Stopping obsolete completed smoke gate for")) {
          return;
        }
        const producerJobs = jobs.filter((job) =>
          job.name === canonicalSmokeJobName ||
          (!typedRuntimeProof && job.name === "PR Full-Stack Smoke")
        );
        if (producerJobs.length > 1) {
          await failNonTerminalSnapshot("with ambiguous producer jobs");
          return;
        }
        fullSmokeJob = producerJobs[0] ?? null;
        let attemptIdentityPending = false;
        if (typedRuntimeProof && fullSmokeJob) {
          const identityFields = [fullSmokeJob.run_id, fullSmokeJob.head_sha];
          if (identityFields.some(value => value == null)) {
            attemptIdentityPending = true;
          } else if (fullSmokeJob.run_id !== matching.id ||
              (Object.hasOwn(fullSmokeJob, "run_attempt") && fullSmokeJob.run_attempt !== matching.run_attempt) ||
              fullSmokeJob.head_sha !== matching.head_sha) {
            await failNonTerminalSnapshot("with a producer from a different runtime attempt");
            return;
          }
        }
        fullSmokeStep = fullSmokeJob?.steps?.find(
          (step) => step.name === "Run credential-free full-stack smoke"
        ) ?? null;
        if (fullSmokeJob?.status === "completed" && !attemptIdentityPending) {
          // Typed success is ordinary proof only through the complete canonical producer.
          if (typedRuntimeProof && fullSmokeJob.name === canonicalSmokeJobName &&
              fullSmokeJob.conclusion === "success") {
            let canonicalProof = false;
            try {
              canonicalProof = await verifyCanonicalSmokeProducer(
                matching, fullSmokeJob, currentIdentity, true
              );
            } catch (error) {
              if (error instanceof TerminalGitHubRequestError) throw error;
              if (isTransientGitHubFailure(error)) {
                core.warning(`Canonical smoke producer proof is temporarily unavailable: ${error.message ?? String(error)}`);
                await new Promise((resolve) => setTimeout(resolve, sleepMs));
                continue smokeGatePolling;
              }
              core.warning(`Canonical smoke producer proof is unavailable: ${error.message}`);
            }
            if (canonicalProof === "attempt-superseded") {
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            canonicalProducerVerified = canonicalProof === true;
            if (canonicalProducerVerified) break;
            // Marker-only lag retains its dedicated exact-attempt proof below.
            // Other missing terminal evidence keeps this typed snapshot pending.
            const markerNeedsVerification = !(fullSmokeJob.steps ?? []).some((step) =>
              step.name === "Known canonical transition PLAY failure with successful authenticated cleanup" &&
              step.status === "completed" && step.conclusion != null);
            if ((fullSmokeStep?.status === "completed" && markerNeedsVerification) ||
                (canonicalProof !== "snapshot-pending" &&
                !hasPendingCanonicalSmokeTerminalEvidence(fullSmokeJob))) break;
          } else if (fullSmokeStep?.status === "completed") {
            // The native pull_request path keeps its existing step-proof behavior.
            break;
          }
          if (!typedRuntimeProof && fullSmokeJob.name === canonicalSmokeJobName &&
              fullSmokeJob.conclusion === "success") {
            try {
              canonicalProducerVerified = (await verifyCanonicalSmokeProducer(
                matching, fullSmokeJob, currentIdentity
              )) === true;
            } catch (error) {
              if (error instanceof TerminalGitHubRequestError) throw error;
              core.warning(`Canonical smoke producer proof is unavailable: ${error.message}`);
            }
            if (canonicalProducerVerified) break;
          }
        }
        if (typedRuntimeProof) {
          const latest = await readLatestCanonicalAttempt(matching);
          if (latest && latest.run_attempt > matching.run_attempt) {
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
        }
        if (completedJobSnapshotAttempt < maxCompletedJobSnapshotRetries) {
          const remainingBeforeSnapshotSleepMs = timeoutMs - (Date.now() - started);
          if (remainingBeforeSnapshotSleepMs <= 0) {
            await failNonTerminalSnapshot("before the workflow deadline");
            return;
          }
          core.info(
            `Runtime images run ${matching.id} succeeded but its PR Full-Stack Smoke job/step snapshot is not terminal yet: ` +
            `job=${fullSmokeJob?.status ?? "missing"}/${fullSmokeJob?.conclusion ?? "unknown"}, ` +
            `step=${fullSmokeStep?.status ?? "missing"}/${fullSmokeStep?.conclusion ?? "unknown"}; ` +
            `retrying ${completedJobSnapshotAttempt + 1}/${maxCompletedJobSnapshotRetries}`
          );
          await new Promise((resolve) => setTimeout(
            resolve,
            Math.min(snapshotSleepMs, remainingBeforeSnapshotSleepMs)
          ));
          continue;
        }
        const snapshotRetrySummary = maxCompletedJobSnapshotRetries === 0
          ? "before the remaining workflow deadline allowed a retry"
          : `after ${maxCompletedJobSnapshotRetries} retries`;
        await failNonTerminalSnapshot(snapshotRetrySummary);
        return;
      }

      // A continued probe has API conclusion=success even when its native
      // outcome failed. The immutable marker distinguishes that exception.
      if (fullSmokeJob?.name === canonicalSmokeJobName) {
        const markers = (fullSmokeJob.steps ?? []).filter((step) =>
          step.name === "Known canonical transition PLAY failure with successful authenticated cleanup"
        );
        if (markers.length > 1 || (markers.length === 1 && markers[0].conclusion != null &&
            !["success", "skipped"].includes(markers[0].conclusion))) {
          core.setFailed("Runtime smoke proof is missing its unambiguous transition-exception disposition.");
          return;
        }
        let markerProof = false;
        if (matching.event === "repository_dispatch" &&
            (markers.length === 0 || (markers.length === 1 &&
              (markers[0].status !== "completed" || markers[0].conclusion == null)))) {
          try {
            markerProof = await verifyKnownPlayFailure(
              matching, fullSmokeJob, currentIdentity, true, true);
          } catch (error) {
            if (error instanceof TerminalGitHubRequestError) throw error;
            if (!isTransientGitHubFailure(error)) throw error;
            core.warning(`Canonical PLAY marker proof is temporarily unavailable: ${error?.message ?? String(error)}`);
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
          if (markerProof === "attempt-superseded") {
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
          if (markerProof === "ordinary") {
            try {
              const ordinaryProof = await verifyCanonicalSmokeProducer(
                matching, fullSmokeJob, currentIdentity, true
              );
              if (ordinaryProof === "attempt-superseded") {
                await new Promise((resolve) => setTimeout(resolve, sleepMs));
                continue smokeGatePolling;
              }
              if (ordinaryProof === "snapshot-pending") markerProof = "snapshot-pending";
              canonicalProducerVerified = ordinaryProof === true;
            } catch (error) {
              if (error instanceof TerminalGitHubRequestError) throw error;
              if (isTransientGitHubFailure(error)) {
                core.warning(`Canonical ordinary smoke proof is temporarily unavailable: ${error?.message ?? String(error)}`);
                await new Promise((resolve) => setTimeout(resolve, sleepMs));
                continue smokeGatePolling;
              }
              core.warning(`Canonical ordinary smoke proof is unavailable: ${error?.message ?? String(error)}`);
            }
          }
          if (markerProof === "snapshot-pending") {
            const snapshotKey = `marker:${matching.id}:${matching.run_attempt}:${identityKey(currentIdentity)}`;
            if (incompleteRefreshKey !== snapshotKey) {
              incompleteRefreshKey = snapshotKey;
              incompleteRefreshObservedAt = Date.now();
            }
            if (Date.now() - incompleteRefreshObservedAt < completedSnapshotTimeoutMs) {
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
          }
        }
        if (markerProof === true || (markers.length === 1 && markers[0].status === "completed" &&
            markers[0].conclusion === "success")) {
          let knownPlayVerified = markerProof === true;
          try {
            if (!knownPlayVerified) knownPlayVerified = await verifyKnownPlayFailure(
              matching, fullSmokeJob, currentIdentity, matching.event === "repository_dispatch");
          } catch (error) {
            if (error instanceof TerminalGitHubRequestError) throw error;
            if (isTransientGitHubFailure(error)) {
              core.warning(`Canonical PLAY transition proof is temporarily unavailable: ${error?.message ?? String(error)}`);
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            core.warning(`Canonical PLAY transition exception proof is unavailable: ${error?.message ?? String(error)}`);
          }
          if (knownPlayVerified === "attempt-superseded") {
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
          if (knownPlayVerified === "snapshot-pending") {
            const snapshotKey = `successful:${matching.id}:${matching.run_attempt}:${identityKey(currentIdentity)}`;
            if (incompleteRefreshKey !== snapshotKey) {
              incompleteRefreshKey = snapshotKey;
              incompleteRefreshObservedAt = Date.now();
            }
            if (Date.now() - incompleteRefreshObservedAt >= completedSnapshotTimeoutMs) {
              core.setFailed("Terminal canonical refresh did not expose complete smoke-job proof within the snapshot convergence allowance.");
              return;
            }
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
          if (knownPlayVerified !== true) {
            core.setFailed("Canonical PLAY transition exception could not be verified; runtime qualification remains blocked.");
            return;
          }
          const needsLiveTuple = matching.event === "repository_dispatch";
          const freshIdentity = await resolveCurrentIdentity("Stopping stale canonical transition PLAY exception", requireCurrentIdentity || needsLiveTuple);
          const comparableFreshIdentity = needsLiveTuple && freshIdentity
            ? {...freshIdentity, sourceEvent: currentIdentity.sourceEvent}
            : freshIdentity;
          if (freshIdentity?.obsolete) return;
          if (!freshIdentity || identityKey(comparableFreshIdentity) !== identityKey(currentIdentity)) {
            if (needsLiveTuple) requireCurrentIdentity = true;
            currentIdentity = freshIdentity;
            continue smokeGatePolling;
          }
          if (!freshIdentity.canonicalPlayEligible) {
            core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
            return;
          }
          if (!await isCurrentCanonicalAttempt(matching)) {
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
          for (let pass = 0; pass < (needsLiveTuple ? 3 : 1); pass++) {
            if (Date.now() - started >= timeoutMs) break smokeGatePolling;
            if ((pass > 0 || !needsLiveTuple) &&
                !await isCurrentCanonicalAttempt(matching, started + timeoutMs)) {
              if (Date.now() - started >= timeoutMs) break smokeGatePolling;
              await new Promise((resolve) => setTimeout(resolve, sleepMs));
              continue smokeGatePolling;
            }
            if (Date.now() - started >= timeoutMs) break smokeGatePolling;
            const finalIdentity = await resolveCurrentIdentity(
              "Stopping stale canonical transition PLAY exception", requireCurrentIdentity || needsLiveTuple);
            const comparableFinalIdentity = needsLiveTuple && finalIdentity
              ? {...finalIdentity, sourceEvent: currentIdentity.sourceEvent}
              : finalIdentity;
            if (finalIdentity?.obsolete) return;
            if (!finalIdentity || identityKey(comparableFinalIdentity) !== identityKey(currentIdentity)) {
              if (finalIdentity) {
                if (needsLiveTuple) requireCurrentIdentity = true;
                currentIdentity = finalIdentity;
              }
              continue smokeGatePolling;
            }
            if (!finalIdentity.canonicalPlayEligible) {
              core.setFailed("Canonical PLAY transition exception label is absent or no longer eligible.");
              return;
            }
          }
          if (Date.now() - started >= timeoutMs) break smokeGatePolling;
          core.setOutput("known_play_exception", "true");
          core.warning("Canonical PLAY transition exception accepted: LOGIN succeeded, direct backend PLAY failed ERROR ENTITLEMENT_UNAVAILABLE. No runtime qualification or image publication.");
          await core.summary.addHeading("Canonical PLAY transition exception accepted")
            .addRaw("Known PLAY failed: ERROR ENTITLEMENT_UNAVAILABLE after LOGIN. Held-admission qualification and authenticated cleanup passed. CI passed under exception; no runtime qualification, image export, or publication.")
            .write();
          return;
        }
        if (!canonicalProducerVerified && (markers.length !== 1 ||
            markers[0].status !== "completed" || markers[0].conclusion !== "skipped")) {
          core.setFailed("Runtime smoke proof is missing its unambiguous transition-exception disposition.");
          return;
        }
        if (typedRuntimeProof && !canonicalProducerVerified) {
          if (!await isCurrentCanonicalAttempt(matching)) {
            await new Promise((resolve) => setTimeout(resolve, sleepMs));
            continue smokeGatePolling;
          }
          core.setFailed(
            "Typed ordinary runtime smoke lacks canonical native job, authenticated cleanup, or terminal-guard proof."
          );
          return;
        }
      }

      if (fullSmokeJob?.conclusion !== "success") {
        if (await isCurrentPullRequestObsolete("Stopping obsolete failed full-smoke gate for")) {
          return;
        }
        core.setFailed(
          `Runtime images run ${matching.id} succeeded, but PR Full-Stack Smoke job did not complete successfully: ` +
          `job=${fullSmokeJob?.status ?? "missing"}/${fullSmokeJob?.conclusion ?? "unknown"}`
        );
        return;
      }
      if (!canonicalProducerVerified && fullSmokeStep?.conclusion !== "success") {
        if (await isCurrentPullRequestObsolete("Stopping obsolete skipped full-smoke gate for")) {
          return;
        }
        core.setFailed(
          `Runtime images run ${matching.id} succeeded, but its credential-free full-stack smoke step did not pass: ` +
          `step=${fullSmokeStep?.status ?? "missing"}/${fullSmokeStep?.conclusion ?? "unknown"}`
        );
        return;
      }
      const finalIdentity = await fenceCompletedRuntimeIdentity("Stopping stale smoke gate before accepting full-stack proof");
      if (finalIdentity?.obsolete) {
        return;
      }
      if (!finalIdentity || identityKey(finalIdentity) !== identityKey(currentIdentity)) {
        currentIdentity = finalIdentity;
        core.info(
          `Runtime images run ${matching.id} was not accepted because the current PR identity changed after its smoke snapshot; waiting for a fresh exact run.`
        );
        continue smokeGatePolling;
      }
      if (typedRuntimeProof) {
        if (!await isCurrentCanonicalAttempt(matching)) {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        const fencedIdentity = await fenceCompletedRuntimeIdentity("Stopping stale smoke gate before accepting full-stack proof");
        if (fencedIdentity?.obsolete) return;
        if (!fencedIdentity || identityKey(fencedIdentity) !== identityKey(currentIdentity)) {
          currentIdentity = fencedIdentity;
          core.info(`Runtime images run ${matching.id} was not accepted because its PR identity changed during the attempt lookup.`);
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        if (!await isCurrentCanonicalAttempt(matching)) {
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        const acceptedIdentity = await fenceCompletedRuntimeIdentity(
          "Stopping stale smoke gate after the final source attempt");
        if (acceptedIdentity?.obsolete) return;
        if (!acceptedIdentity || identityKey(acceptedIdentity) !== identityKey(currentIdentity)) {
          currentIdentity = acceptedIdentity;
          continue smokeGatePolling;
        }
        if (!await isCurrentCanonicalAttempt(matching, started + timeoutMs)) {
          if (Date.now() - started >= timeoutMs) break smokeGatePolling;
          await new Promise((resolve) => setTimeout(resolve, sleepMs));
          continue smokeGatePolling;
        }
        const finalComparison = await fenceCompletedRuntimeIdentity(
          "Stopping stale smoke gate after the final source attempt");
        if (finalComparison?.obsolete) return;
        if (!finalComparison || identityKey(finalComparison) !== identityKey(currentIdentity)) {
          currentIdentity = finalComparison;
          continue smokeGatePolling;
        }
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
      } else if (!await isCurrentCanonicalAttempt(matching, started + timeoutMs)) {
        if (Date.now() - started >= timeoutMs) break smokeGatePolling;
        await new Promise((resolve) => setTimeout(resolve, sleepMs));
        continue smokeGatePolling;
      }
      return;
    }

    core.info(
      `No exact ${currentIdentity.sourceEvent} runtime-images/full-smoke run found yet for PR #${prNumber} ` +
      `base ${currentIdentity.baseSha} head ${currentIdentity.headSha} merge ${currentIdentity.mergeSha}; waiting...`
    );
    await new Promise((resolve) => setTimeout(resolve, sleepMs));
  }

  try {
    if (await isCurrentPullRequestObsolete("Stopping obsolete timed-out smoke gate for")) {
      return;
    }
  } catch (error) {
    core.warning(`Timed-out smoke gate could not re-check current PR identity: ${error.message}`);
  }
  const timeoutIdentity = currentIdentity
    ? `base ${currentIdentity.baseSha} head ${currentIdentity.headSha} merge ${currentIdentity.mergeSha}`
    : `event base ${eventBaseSha} head ${headSha} merge ${eventMergeSha}`;
  core.setFailed(
    `Timed out waiting for the exact runtime-images/full-smoke run for PR #${prNumber} ${timeoutIdentity}. ` +
    `Diagnostic: ${identityDiagnostic}`
  );
};
