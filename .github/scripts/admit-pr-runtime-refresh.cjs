const {execFileSync} = require('node:child_process');
const {createHash, randomBytes} = require('node:crypto');
const {resolve} = require('node:path');

module.exports = async function admitPrRuntimeRefresh({
  github,
  context,
  core,
  input,
  admissionAttempt = process.env.GITHUB_RUN_ATTEMPT,
  sleep = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds)),
  now = () => Date.now(),
}) {
  const runtimePath = '.github/workflows/runtime-images.yml';
  const admissionPath = '.github/workflows/admit-pr-runtime-refresh.yml';
  const requiredFields = ['pr_number', 'base_ref', 'base_sha', 'head_sha', 'merge_sha'];
  const shaPattern = /^[0-9a-f]{40}$/;
  const isSha = value => typeof value === 'string' && value.length === 40 && shaPattern.test(value);
  const activeStatuses = new Set(['queued', 'waiting', 'requested', 'pending', 'in_progress']);
  const inventoryEvents = ['pull_request', 'repository_dispatch'];
  const inventoryPages = 3;
  const pageSize = 100;
  const inventoryLimit = inventoryPages * pageSize;
  const claimGenerationLimit = 300;
  const admissionJobTimeoutMs = 4 * 60 * 1000;
  const minimumClaimBudgetMs = 70 * 1000;
  const ownerReceiptReserveMs = 20 * 1000;
  const nativeReceiptStepReserveMs = 5 * 1000;
  const identityRequestTimeoutMs = 5000;
  const claimWriteTimeoutMs = 10_000;
  const dispatchTimeoutMs = 15_000;

  class IdentityThrottle extends Error {
    constructor(cause, retryAt) {
      super('Exact runtime comparison read is rate limited.', {cause});
      this.retryAt = retryAt;
    }
  }

  const fail = message => { throw new Error(message); };
  const isRecord = value => value !== null && typeof value === 'object' && !Array.isArray(value);
  const isPositiveInteger = value => Number.isSafeInteger(value) && value > 0;
  const isCanonicalId = value => typeof value === 'string' &&
    isPositiveInteger(Number(value)) && String(Number(value)) === value;
  const isSafeBranchRef = value => {
    if (typeof value !== 'string' || value.length === 0 || value === '@' ||
        value.startsWith('/') || value.endsWith('/') || value.endsWith('.') ||
        value.includes('//') || value.includes('..') || value.includes('@{') ||
        /[\u0000-\u0020\u007f~^:?*\\\[]/.test(value)) return false;
    return value.split('/').every(part => part.length > 0 && part[0] !== '.' && !part.endsWith('.lock'));
  };
  const isNotFound = error => error?.status === 404 || error?.response?.status === 404;
  const transientIdentityRead = error => {
    const status = error?.status ?? error?.response?.status;
    if (status === 403 || status === 429) {
      const headers = error?.response?.headers;
      const header = name => isRecord(headers)
        ? Object.entries(headers).filter(([key]) => key.toLowerCase() === name).map(([, value]) => value)
        : [];
      const seconds = name => {
        const values = header(name);
        if (values.length !== 1 || typeof values[0] !== 'string' || !/^(0|[1-9][0-9]*)$/.test(values[0])) return null;
        const milliseconds = Number(values[0]) * 1000;
        return Number.isSafeInteger(milliseconds) ? milliseconds : null;
      };
      const remaining = header('x-ratelimit-remaining');
      const primaryLimit = remaining.includes('0');
      const retryAfterHeader = header('retry-after');
      const delay = seconds('retry-after');
      const message = error?.response?.data?.message ?? error?.message;
      const secondaryLimit = typeof message === 'string' && /\bsecondary rate limit\b/i.test(message);
      if (!primaryLimit && !secondaryLimit && status !== 429 && retryAfterHeader.length === 0) throw error;
      const observedAt = now();
      const resetAt = seconds('x-ratelimit-reset');
      const retryAfter = delay !== null && Number.isSafeInteger(observedAt + delay)
        ? observedAt + delay : null;
      const retryAt = primaryLimit
        ? remaining.length === 1 && resetAt !== null && resetAt > 0
          ? Math.max(observedAt, resetAt, retryAfter ?? 0)
          : Infinity
        : retryAfter ?? (retryAfterHeader.length === 0 && (secondaryLimit || status === 429)
          ? observedAt + 60_000 : Infinity);
      return {error: new IdentityThrottle(error, retryAt)};
    }
    if ([408, 500, 502, 503, 504].includes(status)) return {error};
    throw error;
  };
  const dataOf = response => response && isRecord(response.data) ? response.data : null;

  if (!isRecord(input) ||
      Reflect.ownKeys(input).some(field => !requiredFields.includes(field) && field !== 'preview_only') ||
      requiredFields.some(field => !Object.hasOwn(input, field)) ||
      (Object.hasOwn(input, 'preview_only') && input.preview_only !== true)) {
    fail('Invalid runtime refresh input.');
  }
  if (requiredFields.some(field => typeof input[field] !== 'string')) fail('Invalid runtime refresh input.');
  if (!/^[1-9][0-9]*$/.test(input.pr_number) || !Number.isSafeInteger(Number(input.pr_number)) ||
      Number(input.pr_number) <= 0 || !isSafeBranchRef(input.base_ref) ||
      !shaPattern.test(input.base_sha) || !shaPattern.test(input.head_sha) || !shaPattern.test(input.merge_sha)) {
    fail('Invalid runtime refresh input.');
  }

  const repository = context?.payload?.repository;
  const contextRepo = context?.repo;
  if (!isRecord(repository) || !isRecord(contextRepo) ||
      typeof contextRepo.owner !== 'string' || contextRepo.owner.length === 0 ||
      typeof contextRepo.repo !== 'string' || contextRepo.repo.length === 0 ||
      repository.full_name !== `${contextRepo.owner}/${contextRepo.repo}` ||
      !isSafeBranchRef(repository.default_branch)) {
    fail('Repository identity or default branch is unavailable.');
  }
  const fullName = repository.full_name;
  const defaultBranch = repository.default_branch;
  const pullNumber = Number(input.pr_number);

  const validChronology = value => typeof value === 'string' &&
    /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/.test(value) &&
    Number.isFinite(Date.parse(value));
  const boundedRequest = (deadline, requestLimitMs) => {
    const timeoutMs = Math.floor(Math.min(deadline - now(), requestLimitMs));
    if (timeoutMs <= 0) throw new Error('Runtime refresh request deadline expired.');
    return {request: {retries: 0, signal: AbortSignal.timeout(timeoutMs)}};
  };
  const identityRequest = deadline =>
    deadline === undefined ? {} : boundedRequest(deadline, identityRequestTimeoutMs);
  const pullMatches = pull => pull && pull.number === pullNumber && pull.state === 'open' &&
    pull.head?.repo?.full_name === fullName && pull.base?.repo?.full_name === fullName &&
    pull.head?.sha === input.head_sha && pull.base?.ref === input.base_ref &&
    (pull.mergeable === true || pull.mergeable === null) &&
    typeof pull.mergeable_state === 'string' && !['dirty', 'conflicting'].includes(pull.mergeable_state);
  const baseMatches = async deadline => {
    try {
      const ref = dataOf(await github.rest.git.getRef({...contextRepo, ref: `heads/${input.base_ref}`,
        ...identityRequest(deadline)}));
      return ref?.ref === `refs/heads/${input.base_ref}` && ref.object?.sha === input.base_sha;
    } catch (error) {
      if (isNotFound(error)) return false;
      return transientIdentityRead(error);
    }
  };
  const transitionLabelAbsent = pull => Array.isArray(pull.labels) &&
    pull.labels.every(label => typeof label?.name === 'string') &&
    !pull.labels.some(label => label.name === 'canonical-play-transition');
  const observeIdentity = async (deadline, requireNoTransitionLabel) => {
    let pullResponse;
    try {
      pullResponse = await github.rest.pulls.get({...contextRepo, pull_number: pullNumber,
        ...identityRequest(deadline)});
    } catch (error) {
      if (isNotFound(error)) return false;
      return transientIdentityRead(error);
    }
    const pull = dataOf(pullResponse);
    if (!pullMatches(pull)) return false;

    const initialBaseMatches = await baseMatches(deadline);
    if (initialBaseMatches !== true) return initialBaseMatches;

    const reportedMerge = pull.merge_commit_sha;
    if (pull.mergeable === null || pull.mergeable_state === 'unknown' || reportedMerge === null) return null;
    if (typeof reportedMerge !== 'string' || !shaPattern.test(reportedMerge)) return false;

    let commitResponse;
    try {
      commitResponse = await github.rest.repos.getCommit({...contextRepo, ref: reportedMerge,
        ...identityRequest(deadline)});
    } catch (error) {
      if (isNotFound(error)) return null;
      return transientIdentityRead(error);
    }
    const commit = dataOf(commitResponse);
    if (commit?.sha !== reportedMerge || !Array.isArray(commit.parents) || commit.parents.length !== 2 ||
        !commit.parents.every(parent => isSha(parent?.sha))) return false;
    const mergeBase = commit.parents[0]?.sha;
    const mergeHead = commit.parents[1]?.sha;
    if (reportedMerge !== input.merge_sha) {
      // The live target can be current before GitHub refreshes its test merge.
      return mergeBase !== input.base_sha || mergeHead !== input.head_sha ? null : false;
    }
    if (mergeBase !== input.base_sha || mergeHead !== input.head_sha) return false;
    const previewOnly = Object.hasOwn(input, 'preview_only');
    if (previewOnly) {
      const finalBaseMatches = await baseMatches(deadline);
      if (finalBaseMatches !== true) return finalBaseMatches;
    }
    let fresh;
    try {
      fresh = dataOf(await github.rest.pulls.get({...contextRepo, pull_number: pullNumber,
        ...identityRequest(deadline)}));
    } catch (error) {
      if (isNotFound(error)) return false;
      return transientIdentityRead(error);
    }
    if (!pullMatches(fresh)) return false;
    if (fresh.mergeable === null || fresh.mergeable_state === 'unknown' || fresh.merge_commit_sha === null) return null;
    if (fresh.merge_commit_sha !== reportedMerge ||
        (requireNoTransitionLabel && !transitionLabelAbsent(fresh))) return false;
    if (previewOnly) {
      try {
        execFileSync('python3', [
          resolve(__dirname, '../../dev-tools/hosted/preview/preview-eligibility.py'), '--revalidate-deploy',
          '--expected-repository', fullName, '--expected-head-sha', input.head_sha,
        ], {input: JSON.stringify(fresh), encoding: 'utf8'});
      } catch (error) {
        if (error.status !== 1) throw error;
        core.info('Canonical preview eligibility refused the current PR; no dispatch.');
        return false;
      }
    }
    return baseMatches(deadline);
  };

  const currentIdentity = async (deadline, requireNoTransitionLabel = false) => {
    for (let observation = 0; observation < 6; observation++) {
      if (deadline !== undefined && now() >= deadline) {
        throw new Error('Exact runtime comparison read deadline expired.');
      }
      const result = await observeIdentity(deadline, requireNoTransitionLabel);
      if (deadline !== undefined && now() >= deadline) {
        throw result?.error instanceof IdentityThrottle ? result.error
          : new Error('Exact runtime comparison read deadline expired.');
      }
      if (typeof result === 'boolean') return result;
      if (result !== null && observation === 5) throw result.error;
      if (observation < 5) {
        if (result?.error instanceof IdentityThrottle && deadline === undefined) {
          // The first read can throttle before we know the native deadline.
          // Wait locally within the initial read budget before using the same token again.
          const delayMs = Math.max(0, result.error.retryAt - now());
          if (delayMs >= admissionJobTimeoutMs - minimumClaimBudgetMs) throw result.error;
          await sleep(delayMs);
          deadline = await admissionJobDeadline();
          continue;
        }
        const delayMs = result?.error instanceof IdentityThrottle
          ? Math.max(0, result.error.retryAt - now()) : 2000;
        if (deadline !== undefined && delayMs >= deadline - now()) {
          throw result?.error instanceof IdentityThrottle ? result.error
            : new Error('Exact runtime comparison read deadline expired.');
        }
        await sleep(delayMs);
      }
    }
    throw new Error('Exact runtime comparison is still unavailable after bounded merge computation.');
  };

  const admissionJobDeadline = async () => {
    if (!isPositiveInteger(context.runId) || !isCanonicalId(admissionAttempt)) {
      fail('Current admission run identity is unavailable.');
    }
    const inventory = dataOf(await github.rest.actions.listJobsForWorkflowRunAttempt({
      ...contextRepo, run_id: context.runId, attempt_number: Number(admissionAttempt), per_page: pageSize, page: 1,
    }));
    if (!inventory || !Number.isSafeInteger(inventory.total_count) || inventory.total_count < 1 ||
        inventory.total_count > pageSize || !Array.isArray(inventory.jobs) ||
        inventory.jobs.length !== inventory.total_count) {
      fail('Current admission job timing is unavailable.');
    }
    const jobs = inventory.jobs.filter(job => job?.name === 'Admit Exact Runtime Tuple');
    if (jobs.length !== 1 || !isPositiveInteger(jobs[0].id) || jobs[0].run_id !== context.runId ||
        (Object.hasOwn(jobs[0], 'run_attempt') && jobs[0].run_attempt !== Number(admissionAttempt)) ||
        jobs[0].head_sha !== context.sha || jobs[0].status !== 'in_progress' ||
        !validChronology(jobs[0].started_at)) {
      fail('Current admission job timing is ambiguous.');
    }
    return Date.parse(jobs[0].started_at) + admissionJobTimeoutMs;
  };

  if (!await currentIdentity()) {
    core.info('Runtime refresh tuple is obsolete; no dispatch.');
    return 'obsolete';
  }

  const {data: runtimeWorkflow} = await github.rest.actions.getWorkflow({
    ...contextRepo,
    workflow_id: 'runtime-images.yml',
  });
  if (runtimeWorkflow?.path !== runtimePath || !isPositiveInteger(runtimeWorkflow.id)) {
    fail('Runtime workflow identity is unproven.');
  }

  const expectedTitle = 'Build Runtime Images secure-pr-artifact ' +
    `pr-${input.pr_number} base-${input.base_sha} head-${input.head_sha} merge-${input.merge_sha} mode-required`;
  const exactNativeTuple = run => {
    if (!isRecord(run) || run.workflow_id !== runtimeWorkflow.id ||
        run.display_title !== expectedTitle || run.repository?.full_name !== fullName ||
        run.head_repository?.full_name !== fullName) return false;

    const barePath = run.path === runtimePath;
    if (run.event === 'repository_dispatch') {
      return (barePath || run.path === `${runtimePath}@${defaultBranch}` ||
        run.path === `${runtimePath}@refs/heads/${defaultBranch}`) &&
        run.head_branch === defaultBranch;
    }
    if (run.event === 'pull_request') {
      const associations = run.pull_requests;
      return (barePath || run.path === `${runtimePath}@refs/pull/${pullNumber}/merge`) &&
        run.head_sha === input.head_sha && Array.isArray(associations) && associations.length === 1 &&
        associations[0]?.number === pullNumber && associations[0]?.head?.sha === input.head_sha &&
        associations[0]?.base?.sha === input.base_sha && associations[0]?.base?.ref === input.base_ref;
    }
    return false;
  };
  const isExactActiveRun = run => exactNativeTuple(run) &&
    isPositiveInteger(run.id) && isPositiveInteger(run.run_attempt) &&
    activeStatuses.has(run.status) && run.conclusion == null && validChronology(run.created_at);
  const secondsUtc = timestamp => new Date(timestamp).toISOString().replace(/\.\d{3}Z$/, 'Z');

  const collectInventory = async (event, status, createdSince, runs, createdUntil) => {
    let total;
    let seen = 0;
    const queryIds = new Set();
    for (let page = 1; page <= inventoryPages; page++) {
      const {data: inventory} = await github.rest.actions.listWorkflowRuns({
        ...contextRepo, workflow_id: runtimeWorkflow.id, event, per_page: pageSize, page,
        ...(status ? {status} : {}),
        ...(event === 'pull_request' ? {head_sha: input.head_sha} : {}),
        ...(createdSince ? {created: `${createdSince}..${createdUntil ?? "*"}`} : {}),
      });
      if (!Number.isSafeInteger(inventory?.total_count) || inventory.total_count < 0 ||
          !Array.isArray(inventory.workflow_runs) ||
          inventory.workflow_runs.length > pageSize || (total !== undefined && inventory.total_count !== total)) {
        throw new Error('Incomplete runtime run inventory.');
      }
      total = inventory.total_count;
      if (total > inventoryLimit) {
        if ((!status || createdUntil) && page === 1) return false;
        throw new Error('Incomplete runtime run inventory.');
      }
      seen += inventory.workflow_runs.length;
      for (const run of inventory.workflow_runs) {
        if (run?.event !== event || (status && run.status !== status)) {
          throw new Error('Runtime inventory contains an unexpected event or status.');
        }
        if (isPositiveInteger(run.id)) {
          if (queryIds.has(run.id)) throw new Error('Duplicate runtime run ID in inventory.');
          queryIds.add(run.id);
        }
        if (!exactNativeTuple(run)) continue;
        if (!isPositiveInteger(run.id) || !isPositiveInteger(run.run_attempt) ||
            !validChronology(run.created_at) ||
            (createdSince && Date.parse(run.created_at) < Date.parse(createdSince)) ||
            (createdUntil && Date.parse(run.created_at) >= Date.parse(createdUntil) + 1000)) {
          throw new Error('Exact runtime run has invalid native chronology.');
        }
        if (activeStatuses.has(run.status)) {
          if (run.conclusion != null) throw new Error('Active runtime run has a conclusion.');
        } else if (run.status !== 'completed' || typeof run.conclusion !== 'string' || run.conclusion.length === 0) {
          throw new Error('Exact runtime run status is unclear.');
        }
        runs.push(run);
      }
      if (seen === total) return true;
      if (seen > total || inventory.workflow_runs.length < pageSize) break;
    }
    throw new Error('Incomplete runtime run inventory.');
  };
  const sameRunAttemptIdentity = (left, right) => left.event === right.event && left.id === right.id &&
    left.run_attempt === right.run_attempt && left.workflow_id === right.workflow_id &&
    left.display_title === right.display_title && left.path === right.path &&
    left.head_branch === right.head_branch && left.head_sha === right.head_sha &&
    left.created_at === right.created_at && left.repository?.full_name === right.repository?.full_name &&
    left.head_repository?.full_name === right.head_repository?.full_name &&
    JSON.stringify(left.pull_requests ?? null) === JSON.stringify(right.pull_requests ?? null);
  const mergeRunObservations = runs => {
    const merged = new Map();
    for (const run of runs) {
      const identity = `${run.event}:${run.id}:${run.run_attempt}`;
      const prior = merged.get(identity);
      if (prior && !sameRunAttemptIdentity(prior, run)) {
        throw new Error('Runtime run observations disagree on immutable attempt identity.');
      }
      // Separate status queries are separate observations. Keep the later
      // response for an unchanged attempt, then reread it before suppressing.
      merged.set(identity, run);
    }
    return [...merged.values()];
  };
  const rankRuns = (left, right) => Date.parse(right.created_at) - Date.parse(left.created_at);
  const collectCompletedSuccessors = async (createdSince, runs, events = inventoryEvents) => {
    for (const event of events) {
      const completed = [];
      await collectInventory(event, 'completed', createdSince, completed);
      if (event === 'repository_dispatch' && completed.length > 0) {
        const claim = await latestClaim();
        if (claim) {
          for (const run of completed) {
            if (Date.parse(run.created_at) >= Date.parse(claim.date) &&
                await receiverClaimJobs(run, claim) && await completedReceiverStillCurrent(run)) {
              runs.push(run);
            }
          }
        }
      } else {
        runs.push(...completed);
      }
    }
  };
  const readNewestExact = async () => {
    const exactRuns = [];
    const completeEvents = [];
    try {
      for (const event of inventoryEvents) {
        const eventRuns = [];
        try {
          if (!await collectInventory(event, undefined, undefined, eventRuns)) {
            // Retained completed history must not exhaust the active-work budget.
            for (const status of activeStatuses) {
              await collectInventory(event, status, undefined, eventRuns);
            }
            // A producer can move across two status filters between their reads.
            // Confirm an empty split scan once before falling back to refresh.
            if (eventRuns.length === 0) {
              for (const status of activeStatuses) {
                await collectInventory(event, status, undefined, eventRuns);
              }
            }
          }
        } catch {
          core.warning('Runtime active-run inventory was incomplete or ambiguous; checking the independent producer route.');
          continue;
        }
        exactRuns.push(...eventRuns);
        completeEvents.push(event);
      }

      const candidates = mergeRunObservations(exactRuns.filter(run => activeStatuses.has(run.status)));
      const activeRuns = candidates.filter(run => run.event !== 'repository_dispatch');
      const dispatched = candidates.filter(run => run.event === 'repository_dispatch');
      if (candidates.length === 1) {
        // With no competing candidate, the final reread binds the dispatch.
        activeRuns.push(...dispatched);
      } else if (dispatched.length > 0) {
        // A dispatch title omits the base ref. Verify it before letting it
        // displace a native producer whose base is already known.
        try {
          const claim = await latestClaim();
          if (claim) {
            for (const run of dispatched) {
              if (Date.parse(run.created_at) < Date.parse(claim.date)) continue;
              const proven = await receiverClaimJobs(run, claim).catch(() => {
                core.warning('An active dispatch receiver could not be verified.');
                return false;
              });
              if (proven) activeRuns.push(run);
            }
          }
        } catch {
          core.warning('The dispatch could not be bound to this base; checking the independent native producer.');
        }
      }
      activeRuns.sort(rankRuns);
      if (activeRuns.length === 0) return null;
      // An older active producer only matters if no newer completed run supersedes it.
      await collectCompletedSuccessors(secondsUtc(Date.parse(activeRuns[0].created_at)), activeRuns, completeEvents);
      const mergedRuns = mergeRunObservations(activeRuns);
      mergedRuns.sort(rankRuns);
      if (mergedRuns.length > 1 && Date.parse(mergedRuns[0].created_at) === Date.parse(mergedRuns[1].created_at)) {
        throw new Error('Newest exact runtime runs have equal chronology.');
      }
      return mergedRuns[0];
    } catch {
      core.warning('Runtime active-run inventory was incomplete or ambiguous; preserving the required refresh fallback.');
      return null;
    }
  };

  const selectedProducerIsActive = async newestExact => {
    try {
      const latest = dataOf(await github.rest.actions.getWorkflowRun({
        ...contextRepo, run_id: newestExact.id,
      }));
      const sameActiveAttempt = observed => isExactActiveRun(observed) &&
        observed.id === newestExact.id && observed.run_attempt === newestExact.run_attempt &&
        observed.event === newestExact.event && observed.head_sha === newestExact.head_sha &&
        Date.parse(observed.created_at) === Date.parse(newestExact.created_at);
      if (!sameActiveAttempt(latest)) return false;
      if (latest.event === 'repository_dispatch') {
        // Dispatch titles omit the base ref. Bind the receiver to the exact claim.
        const claim = await latestClaim();
        if (claim === null || Date.parse(latest.created_at) < Date.parse(claim.date) ||
            !await receiverClaimJobs(latest, claim)) return false;
      }
      if (!await noCompletedSuccessor(newestExact)) return false;

      // The attempt can finish during either completed-run inventory read.
      const finalAttempt = dataOf(await github.rest.actions.getWorkflowRun({
        ...contextRepo, run_id: newestExact.id,
      }));
      return sameActiveAttempt(finalAttempt);
    } catch {
      core.warning('The exact active runtime producer could not be reread; preserving the required refresh fallback.');
      return false;
    }
  };
  const noCompletedSuccessor = async producer => {
    const completed = [];
    const producerTime = Date.parse(producer.created_at);
    try {
      await collectCompletedSuccessors(secondsUtc(producerTime), completed);
      return !completed.some(run => Date.parse(run.created_at) >= producerTime);
    } catch {
      core.warning('Runtime successor inventory was incomplete; preserving the required refresh fallback.');
      return false;
    }
  };
  const tuple = Object.fromEntries(requiredFields.map(field => [field, input[field]]));
  const sha256 = value => createHash('sha256').update(value, 'utf8').digest('hex');
  const baseRefHash = sha256(input.base_ref);
  const claimNamespace = `firemud-runtime-refresh-intent/v1/pr-${input.pr_number}/${input.merge_sha}/${baseRefHash}/`;
  const refPrefix = `refs/tags/${claimNamespace}`;
  const tagName = generation => `${claimNamespace}g${generation}`;
  const claimMessage = (generation, witness_sha256, owner_revision) =>
    `${JSON.stringify({...tuple, generation: String(generation), witness_sha256, owner_revision})}\n`;
  const tagger = {name: 'FireMUD Runtime Refresh', email: 'runtime-refresh@firemud.dev'};
  const unsent = {kind: 'unsent', description: 'Pre-dispatch refusal'};
  const dispatchRejection = {kind: 'rejected', description: 'Dispatch rejection'};
  const preSendUnavailable = {kind: 'pre-send-unavailable', description: 'Final identity read failure'};
  const ownerReceiptRefPrefix = (kind, tagSha) => `refs/tags/firemud-runtime-refresh-${kind}/v1/${tagSha}/`;
  const ownerReceiptIdentity = (claim, runId, attempt) =>
    `generation ${claim.generation} run ${runId} attempt ${attempt} tag ${claim.tag_sha}`;
  const isCanonicalDate = value => validChronology(value) && secondsUtc(Date.parse(value)) === value;
  const parseGeneration = value => {
    const generation = Number(value);
    if (!isPositiveInteger(generation) || String(generation) !== value) fail('Invalid runtime claim generation.');
    return generation;
  };
  const parseClaimTag = (tag, generation) => {
    if (tag?.tag !== tagName(generation) || !isSha(tag.sha) || tag.object?.type !== 'commit' ||
        typeof tag.message !== 'string' || tag.tagger?.name !== tagger.name || tag.tagger.email !== tagger.email ||
        !isCanonicalDate(tag.tagger.date)) return null;
    const annotation = JSON.parse(tag.message);
    if (!isRecord(annotation)) return null;
    const {witness_sha256: witnessDigest, owner_revision: ownerRevision} = annotation;
    if (Object.hasOwn(annotation, 'owner_revision') && !isSha(ownerRevision)) return null;
    // Older claims target the PR merge. Their canonical annotation has no owner revision.
    if (tag.object.sha !== (ownerRevision ?? input.merge_sha) ||
        typeof witnessDigest !== 'string' || witnessDigest.length !== 64 || !/^[0-9a-f]{64}$/.test(witnessDigest) ||
        tag.message !== claimMessage(generation, witnessDigest, ownerRevision)) return null;
    return {ownerRevision, witnessDigest};
  };

  const latestClaim = async () => {
    // Matching refs returns an array, not a count-backed paginated inventory.
    // Do not use a response that signals pagination or exceeds the inventory budget.
    const response = await github.rest.git.listMatchingRefs({...contextRepo, ref: `tags/${claimNamespace}`});
    const refs = response?.data;
    if (response?.status !== 200 || !isRecord(response.headers) ||
        Object.keys(response.headers).some(name => name.toLowerCase() === 'link') ||
        !Array.isArray(refs) || refs.length > inventoryLimit) fail('Incomplete runtime claim ref inventory.');

    const claims = new Map();
    const tagShas = new Set();
    for (const ref of refs) {
      if (typeof ref?.ref !== 'string' || !ref.ref.startsWith(`${refPrefix}g`) ||
          ref.object?.type !== 'tag' || !isSha(ref.object.sha)) fail('Invalid runtime claim ref.');
      const generation = parseGeneration(ref.ref.slice(refPrefix.length + 1));
      if (claims.has(generation) || tagShas.has(ref.object.sha)) fail('Duplicate runtime claim ref.');
      claims.set(generation, ref.object.sha);
      tagShas.add(ref.object.sha);
    }
    for (let generation = 1; generation <= claims.size; generation++) {
      if (!claims.has(generation)) fail('Gapped runtime claim ref inventory.');
    }

    if (claims.size === 0) return null;
    const generation = claims.size;
    const tag_sha = claims.get(generation);
    const tag = dataOf(await github.rest.git.getTag({...contextRepo, tag_sha}));
    const annotation = parseClaimTag(tag, generation);
    if (!annotation || tag.sha !== tag_sha) fail('Invalid runtime claim annotation.');
    return {generation, date: tag.tagger.date, tag_sha, ownerRevision: annotation.ownerRevision};
  };

  const ownerReceiptProven = async (claim, {kind}) => {
    try {
      // The ref only locates the attempt. The native step establishes the outcome.
      const prefix = ownerReceiptRefPrefix(kind, claim.tag_sha);
      const refs = await github.rest.git.listMatchingRefs({...contextRepo, ref: prefix.slice(5)});
      if (refs?.status !== 200 || !isRecord(refs.headers) ||
          Object.keys(refs.headers).some(name => name.toLowerCase() === 'link') ||
          !Array.isArray(refs.data) || refs.data.length !== 1) return false;
      const [locator] = refs.data;
      if (typeof locator?.ref !== 'string' || !locator.ref.startsWith(prefix) ||
          locator.object?.type !== 'tag' || locator.object.sha !== claim.tag_sha) return false;
      const owner = locator.ref.slice(prefix.length).split('/');
      if (owner.length !== 2 || !owner.every(isCanonicalId)) return false;
      const [runId, attempt] = owner.map(Number);
      const workflow = dataOf(await github.rest.actions.getWorkflow({
        ...contextRepo, workflow_id: 'admit-pr-runtime-refresh.yml',
      }));
      if (workflow?.path !== admissionPath || !isPositiveInteger(workflow.id)) return false;

      const getRun = async () => dataOf(await github.rest.actions.getWorkflowRun({...contextRepo, run_id: runId}));
      const isAttributableOwner = run => run?.id === runId && run.workflow_id === workflow.id &&
        run.event === 'repository_dispatch' &&
        run.repository?.full_name === fullName && run.head_repository?.full_name === fullName &&
        run.head_branch === defaultBranch && isSha(run.head_sha) &&
        (claim.ownerRevision === undefined || run.head_sha === claim.ownerRevision) &&
        [admissionPath, `${admissionPath}@${defaultBranch}`, `${admissionPath}@refs/heads/${defaultBranch}`].includes(run.path);
      const isSuccessfulOwner = run => isAttributableOwner(run) && run.run_attempt === attempt &&
        run.status === 'completed' && run.conclusion === 'success';
      const latestBefore = await getRun();
      if (!isAttributableOwner(latestBefore) || !isPositiveInteger(latestBefore.run_attempt)) return false;
      const {run_attempt: latestAttempt, path: latestPath, status: latestStatus, conclusion: latestConclusion} = latestBefore;
      const historical = latestAttempt > attempt;
      let run = latestBefore;
      if (historical) {
        // Only this typed failure proves the owner stopped before invoking dispatch.
        if (kind !== preSendUnavailable.kind || claim.ownerRevision === undefined) return false;
        const terminalConclusions = ['success', 'failure', 'neutral', 'cancelled', 'skipped',
          'timed_out', 'action_required', 'stale', 'startup_failure'];
        if (latestStatus === 'completed' ? !terminalConclusions.includes(latestConclusion) :
          !activeStatuses.has(latestStatus) || latestConclusion !== null) return false;
        const response = await github.rest.actions.getWorkflowRunAttempt({
          ...contextRepo, run_id: runId, attempt_number: attempt,
        });
        if (response?.status !== 200) return false;
        run = dataOf(response);
      }
      if (!isSuccessfulOwner(run)) return false;

      const inventory = dataOf(await github.rest.actions.listJobsForWorkflowRunAttempt({
        ...contextRepo, run_id: runId, attempt_number: attempt, per_page: pageSize, page: 1,
      }));
      if (inventory?.total_count !== 1 || !Array.isArray(inventory.jobs) || inventory.jobs.length !== 1) return false;
      const [job] = inventory.jobs;
      if (!isPositiveInteger(job?.id) || job.run_id !== runId || job.head_sha !== run.head_sha ||
          (Object.hasOwn(job, 'run_attempt') && job.run_attempt !== attempt) ||
          job.name !== 'Admit Exact Runtime Tuple' || job.status !== 'completed' || job.conclusion !== 'success' ||
          !Array.isArray(job.steps) || job.steps.some(step => typeof step?.name !== 'string')) return false;
      const markerPrefix = `Runtime refresh ${kind} claim`;
      const markers = job.steps.filter(step => step.name.startsWith(markerPrefix));
      if (markers.length !== 1 || markers[0].status !== 'completed' || markers[0].conclusion !== 'success' ||
          markers[0].name !== `${markerPrefix} ${ownerReceiptIdentity(claim, runId, attempt)}`) return false;
      if (historical && job.steps.some(step =>
        [unsent, dispatchRejection].some(outcome => step.name.startsWith(`Runtime refresh ${outcome.kind} claim`)) &&
        (step.status !== 'completed' || step.conclusion !== 'skipped'))) return false;

      const latest = await getRun();
      if (historical) {
        // Close the read against the same attributable latest attempt observed at entry.
        return isAttributableOwner(latest) && latest.run_attempt === latestAttempt &&
          latest.path === latestPath && latest.status === latestStatus && latest.conclusion === latestConclusion;
      }
      return isSuccessfulOwner(latest) && latest.head_sha === run.head_sha;
    } catch {
      // An uncertain locator or marker cannot release a claim.
      return false;
    }
  };

  const isTrustedAdmission = () => context.eventName === 'repository_dispatch' &&
    context.payload.action === 'pr-runtime-base-refresh-request' &&
    context.ref === `refs/heads/${defaultBranch}` && isSha(context.sha);
  const isTrustedReceiptOwner = () => isTrustedAdmission() &&
    isPositiveInteger(context.runId) && isCanonicalId(admissionAttempt);

  const receiptWriteDeadline = claim => claim.jobDeadline - nativeReceiptStepReserveMs;
  const recordOwnerReceipt = async (claim, {kind, description}) => {
    const ref = `${ownerReceiptRefPrefix(kind, claim.tag_sha)}${context.runId}/${admissionAttempt}`;
    try {
      const locator = await github.rest.git.createRef({...contextRepo, ref, sha: claim.tag_sha,
        ...boundedRequest(receiptWriteDeadline(claim), claimWriteTimeoutMs)});
      if (locator?.status !== 201 || locator.data?.ref !== ref ||
          locator.data.object?.type !== 'tag' || locator.data.object.sha !== claim.tag_sha) {
        fail(`${description} locator creation is unproven.`);
      }
    } catch {
      core.warning(`${description} locator creation is unproven; keeping the claim held.`);
      return false;
    }
    // A failed output write must fail the owning step and prevent its success marker.
    core.setOutput(`${kind}_claim`, ownerReceiptIdentity(claim, context.runId, admissionAttempt));
    return true;
  };

  const isDefinitiveDispatchRejection = error => {
    // GitHub uses 422 for both validation failures and spam protection. Require
    // the structured validation shape for this exact authenticated POST.
    const response = error?.response;
    const endpoint = `https://api.github.com/repos/${fullName}/dispatches`;
    if (error?.status !== 422 || response?.status !== 422 ||
        error.request?.method !== 'POST' || error.request.url !== endpoint || response.url !== endpoint ||
        !isRecord(response.headers)) return false;

    const headers = Object.entries(response.headers).map(([key, value]) => [key.toLowerCase(), value]);
    const throttling = /abuse|spam|throttl|rate[\s_-]*limit|too[\s_-]+many[\s_-]+requests|retry[\s_-]*after/i;
    const rateLimitMetadata = ['x-ratelimit-limit', 'x-ratelimit-reset', 'x-ratelimit-used', 'x-ratelimit-resource'];
    const hasThrottlingHeader = headers.some(([key, value]) => key === 'x-ratelimit-remaining'
      ? typeof value !== 'string' || !/^[1-9][0-9]*$/.test(value)
      : !rateLimitMetadata.includes(key) && throttling.test(key));
    if (!headers.some(([key, value]) => key === 'x-github-request-id' &&
        typeof value === 'string' && /^[0-9a-f]+(?::[0-9a-f]+)+$/i.test(value)) ||
        hasThrottlingHeader ||
        (typeof error.message === 'string' && throttling.test(error.message))) return false;

    const body = response.data;
    if (!isRecord(body) || body.message !== 'Validation Failed' ||
        typeof body.documentation_url !== 'string' ||
        !/^https:\/\/docs\.github\.com\/(?:en\/)?rest\/repos\/repos#create-a-repository-dispatch-event$/.test(body.documentation_url) ||
        Object.keys(body).some(key => !['message', 'documentation_url', 'errors', 'status'].includes(key)) ||
        (Object.hasOwn(body, 'status') && body.status !== '422' && body.status !== 422) ||
        !Array.isArray(body.errors) || body.errors.length === 0) return false;

    return body.errors.every(detail => isRecord(detail) &&
      ['invalid', 'missing_field', 'unprocessable'].includes(detail.code) &&
      ['event_type', 'client_payload'].includes(detail.field) &&
      Object.keys(detail).every(key => ['code', 'field', 'message', 'resource', 'index', 'value'].includes(key)) &&
      ['message', 'resource'].every(key => !Object.hasOwn(detail, key) ||
        (typeof detail[key] === 'string' && !throttling.test(detail[key]))) &&
      (!Object.hasOwn(detail, 'index') || Number.isSafeInteger(detail.index)) &&
      (!Object.hasOwn(detail, 'value') || detail.value === null || Number.isSafeInteger(detail.value) ||
        (typeof detail.value === 'string' && !throttling.test(detail.value)) ||
        (Array.isArray(detail.value) && detail.value.every(value => typeof value === 'string' && !throttling.test(value)))));
  };

  const receiverClaimJobs = async (run, claim) => {
    if (!isSha(run.head_sha)) fail('Invalid terminal runtime receiver head.');
    let total;
    const jobIds = new Set();
    const attemptJobs = [];
    let metadataJob;
    for (let page = 1; page <= inventoryPages; page++) {
      const jobs = dataOf(await github.rest.actions.listJobsForWorkflowRunAttempt({
        ...contextRepo, run_id: run.id, attempt_number: run.run_attempt, per_page: pageSize, page,
      }));
      if (!Number.isSafeInteger(jobs?.total_count) || jobs.total_count < 0 || jobs.total_count > inventoryLimit ||
          (total !== undefined && jobs.total_count !== total) || !Array.isArray(jobs.jobs) ||
          jobs.jobs.length !== Math.min(pageSize, jobs.total_count - jobIds.size)) {
        fail('Incomplete runtime receiver job inventory.');
      }
      total = jobs.total_count;
      for (const job of jobs.jobs) {
        if (!isPositiveInteger(job?.id) || jobIds.has(job.id) || job.run_id !== run.id ||
            (Object.hasOwn(job, 'run_attempt') && job.run_attempt !== run.run_attempt) ||
            job.head_sha !== run.head_sha || typeof job.name !== 'string') {
          fail('Invalid runtime receiver job identity.');
        }
        jobIds.add(job.id);
        attemptJobs.push(job);
        if (job.name !== 'Derive Runtime Image Metadata') continue;
        if (metadataJob) fail('Duplicate runtime receiver metadata job.');
        metadataJob = job;
      }
      if (jobIds.size === total) break;
    }
    if (jobIds.size !== total) fail('Incomplete runtime receiver job inventory.');
    if (!metadataJob) return false;
    const steps = metadataJob.steps;
    if (!Array.isArray(steps) || steps.some(step => typeof step?.name !== 'string')) {
      fail('Invalid runtime receiver step inventory.');
    }
    const markerPrefix = 'Runtime refresh claim generation';
    const markers = steps.filter(step => step.name.startsWith(markerPrefix));
    if (markers.length === 0) return false;
    if (markers.length !== 1) fail('Ambiguous runtime receiver claim marker.');
    const [marker] = markers;
    const expected = `${markerPrefix} ${claim.generation} attempt ${run.run_attempt} tag ${claim.tag_sha}`;
    if (marker.name === expected) {
      if (metadataJob.status !== 'completed' || marker.status !== 'completed' || marker.conclusion !== 'success') {
        fail('Unsuccessful runtime receiver claim marker.');
      }
      return attemptJobs;
    }

    const suffix = marker.name.slice(markerPrefix.length);
    if (marker.status === 'completed' && marker.conclusion === 'skipped' &&
        /^(?:[1-9][0-9]*|attempt\s+tag)?$/.test(suffix.trim())) return false;

    const identity = /^ ([1-9][0-9]*) attempt ([1-9][0-9]*) tag ([0-9a-f]{40})$/.exec(suffix);
    if (identity?.[0] !== suffix) fail('Invalid runtime receiver claim marker.');
    const generation = parseGeneration(identity[1]);
    const attempt = Number(identity[2]);
    if (!isPositiveInteger(attempt) || attempt > run.run_attempt) fail('Invalid runtime receiver marker attempt.');
    // The title omits the base ref. Even an exact native run can carry another
    // claim's tag, or retain a marker from a prior partial rerun attempt.
    if (identity[3] !== claim.tag_sha) return false;
    if (generation !== claim.generation) fail('Inconsistent runtime receiver marker generation.');
    return false;
  };

  const terminalReceiver = async claim => {
    const runs = [];
    const ranges = [[Date.parse(claim.date) / 1000, Math.floor(now() / 1000)]];
    // Search the entire observed claim interval, including its creation second.
    // Subdivide only overfull inventories. A dense second or exhausted budget
    // cannot prove a unique receiver.
    for (let searches = 0; ranges.length > 0; searches++) {
      if (searches >= 32) fail('Runtime receiver inventory search budget exhausted.');
      const [start, end] = ranges.pop();
      if (start > end) fail('Invalid runtime receiver inventory interval.');
      if (await collectInventory('repository_dispatch', 'completed',
        secondsUtc(start * 1000), runs, secondsUtc(end * 1000))) continue;
      if (start === end) fail('Incomplete runtime receiver inventory for a creation second.');
      const midpoint = Math.floor((start + end) / 2);
      ranges.push([start, midpoint], [midpoint + 1, end]);
    }
    if (new Set(runs.map(run => run.id)).size !== runs.length) fail('Duplicate terminal runtime receiver run.');
    let receiver;
    for (const run of runs) {
      const jobs = await receiverClaimJobs(run, claim);
      if (!jobs) continue;
      if (receiver) fail('Multiple terminal runtime receivers for the same claim.');
      receiver = {run, jobs};
    }
    return receiver && await completedReceiverStillCurrent(receiver.run) ? receiver : null;
  };

  const completedReceiverStillCurrent = async (receiver, deadline) => {
    const latest = dataOf(await github.rest.actions.getWorkflowRun({
      ...contextRepo, run_id: receiver.id, ...identityRequest(deadline),
    }));
    return exactNativeTuple(latest) && latest.event === 'repository_dispatch' && latest.id === receiver.id &&
      latest.run_attempt === receiver.run_attempt && latest.head_sha === receiver.head_sha &&
      latest.created_at === receiver.created_at && latest.status === 'completed' &&
      latest.conclusion === receiver.conclusion &&
      (deadline === undefined || sameRunAttemptIdentity(receiver, latest));
  };

  const priorAttemptsCouldNotPublish = async (run, deadline) => {
    for (let attempt = 1; attempt < run.run_attempt; attempt++) {
      const historical = dataOf(await github.rest.actions.getWorkflowRunAttempt({
        ...contextRepo, run_id: run.id, attempt_number: attempt, ...identityRequest(deadline),
      }));
      // An earlier successful attempt may already have handed off fixed tags,
      // regardless of the newest attempt's outcome or artifact visibility.
      if (!historical || !sameRunAttemptIdentity(
        {...run, run_attempt: attempt}, {...historical, created_at: run.created_at}
      ) || historical.status !== 'completed' ||
          !['failure', 'cancelled', 'timed_out'].includes(historical.conclusion)) return false;
    }
    return true;
  };

  const successfulProducerOf = ({jobs}) => {
    const producerName = /^PR Full-Stack Smoke \(runtime-required=(?:true|false)\)$/;
    const producers = jobs.filter(job => producerName.test(job.name));
    const [producer] = producers;
    if (producers.length !== 1 || producer.status !== 'completed' || producer.conclusion !== 'success' ||
        !['Build Runtime Images', expectedTitle].includes(producer.workflow_name) || !Array.isArray(producer.steps)) return null;
    return producer;
  };
  const exactStep = (job, name) => {
    const steps = job.steps.filter(step => step?.name === name);
    return steps.length === 1 ? steps[0] : null;
  };
  const stepCompletedWith = (step, conclusion) => step?.status === 'completed' && step.conclusion === conclusion;
  const successfulStep = (job, name) => {
    const step = exactStep(job, name);
    return stepCompletedWith(step, 'success') ? step : null;
  };
  const diagnosticStepName = 'Known canonical transition PLAY failure with successful authenticated cleanup';
  const uploadStepName = 'Upload preview image artifact';
  const diagnosticWithoutUpload = receiver => {
    const producer = successfulProducerOf(receiver);
    return producer?.name.endsWith('=true)') &&
      successfulStep(producer, diagnosticStepName) &&
      successfulStep(producer, 'Stop smoke stack') &&
      successfulStep(producer, 'Require successful runtime smoke and authenticated cleanup') &&
      stepCompletedWith(exactStep(producer, 'Export fixed-tag preview image artifact'), 'skipped') &&
      stepCompletedWith(exactStep(producer, uploadStepName), 'skipped');
  };
  const expiredUploadCanBeRebuilt = async (receiver, deadline) => {
    const {run} = receiver;
    const producer = successfulProducerOf(receiver);
    if (!producer) return false;
    const diagnostic = producer.steps.filter(step => step?.name === diagnosticStepName);
    const upload = successfulStep(producer, uploadStepName);
    if (diagnostic.length !== 1 || diagnostic[0].status !== 'completed' || diagnostic[0].conclusion !== 'skipped' || !upload ||
        producer.steps.some(step => step?.status !== 'completed' || !['success', 'skipped'].includes(step.conclusion)) ||
        producer.name.endsWith('=true)') && !['Run credential-free full-stack smoke', 'Stop smoke stack',
          'Require successful runtime smoke and authenticated cleanup'].every(name => successfulStep(producer, name))) return false;
    const timestamp = value => {
      if (typeof value !== 'string') return NaN;
      const wallTime = value.replace(/[+-]\d{2}:\d{2}$/, 'Z');
      // Round-trip the original wall clock so Date.parse cannot normalize an invalid day.
      if (!validChronology(wallTime) ||
          secondsUtc(Date.parse(wallTime)) !== wallTime.replace(/\.\d+Z$/, 'Z')) return NaN;
      return Date.parse(value);
    };
    const [runCreated, jobStart, uploadStart, uploadEnd, jobEnd] =
      [run.created_at, producer.started_at, upload.started_at, upload.completed_at, producer.completed_at].map(timestamp);
    if (![runCreated, jobStart, uploadStart, uploadEnd, jobEnd].every(Number.isFinite) ||
        runCreated > jobStart || jobStart > uploadStart || uploadStart > uploadEnd || uploadEnd > jobEnd) return false;

    const request = fields => ({...contextRepo, ...fields, ...identityRequest(deadline)});
    const completeRows = (data, key) => Array.isArray(data?.[key]) && data[key].length <= pageSize &&
      data.total_count === data[key].length && data[key].every(row => isPositiveInteger(row?.id)) &&
      new Set(data[key].map(row => row.id)).size === data[key].length;
    const artifactName = `pr-runtime-images-pr-merge-${input.merge_sha}-attempt-${run.run_attempt}`;
    const artifacts = dataOf(await github.rest.actions.listWorkflowRunArtifacts(request({
      run_id: run.id, name: artifactName, per_page: pageSize, page: 1,
    })));
    if (!completeRows(artifacts, 'artifacts') || artifacts.total_count !== 1) return false;
    const [artifact] = artifacts.artifacts;
    const artifactTime = timestamp(artifact?.created_at);
    if (!isPositiveInteger(artifact?.id) || artifact.name !== artifactName || artifact.expired !== true ||
        artifact.workflow_run?.id !== run.id || artifact.workflow_run.head_sha !== run.head_sha ||
        !/^sha256:[0-9a-f]{64}$/.test(artifact.digest ?? '') || !Number.isFinite(artifactTime) ||
        artifactTime < Math.floor(uploadStart / 1000) * 1000 || artifactTime > Math.floor(uploadEnd / 1000) * 1000 + 999) return false;
    const nativeAttempt = dataOf(await github.rest.actions.getWorkflowRunAttempt(request({
      run_id: run.id, attempt_number: run.run_attempt,
    })));
    const [attemptCreated, attemptStart, attemptEnd] =
      [nativeAttempt?.created_at, nativeAttempt?.run_started_at, nativeAttempt?.updated_at].map(timestamp);
    if (!nativeAttempt || !sameRunAttemptIdentity(run, {...nativeAttempt, created_at: run.created_at}) ||
        !['Build Runtime Images', expectedTitle].includes(nativeAttempt.name) ||
        nativeAttempt.status !== 'completed' || nativeAttempt.conclusion !== 'success' ||
        ![attemptCreated, attemptStart, attemptEnd].every(Number.isFinite) ||
        attemptCreated < runCreated || attemptCreated > attemptEnd || attemptStart < runCreated || attemptStart > attemptEnd ||
        jobStart < Math.floor(attemptStart / 1000) * 1000 || jobEnd > Math.floor(attemptEnd / 1000) * 1000 + 999) return false;

    const publisherName = 'Publish PR Runtime Images';
    const publisherFile = 'publish-pr-runtime-images.yml';
    const publisherPath = `.github/workflows/${publisherFile}`;
    const owner = dataOf(await github.rest.actions.getWorkflow(request({workflow_id: publisherFile})));
    if (!isPositiveInteger(owner?.id) || owner.path !== publisherPath || owner.name !== publisherName) return false;
    const dispatchTitle = `${publisherName} source-run-${run.id}`;
    const callbackTitle = `${publisherName} ${run.display_title}`;
    const callbackSource = `${callbackTitle} source-run-${run.id}`;
    const suffix = ` attempt-${run.run_attempt}`;
    const readPublisher = async () => {
      // A publisher can accept a handoff before the runtime artifact is uploaded.
      const ids = new Set();
      const possible = [];
      let total;
      for (let page = 1; page <= inventoryPages; page++) {
        const listing = dataOf(await github.rest.actions.listWorkflowRuns(request({
          workflow_id: owner.id, created: `${run.created_at}..*`, per_page: pageSize, page,
        })));
        if (!Number.isSafeInteger(listing?.total_count) || listing.total_count < 0 ||
            listing.total_count > inventoryLimit || (total !== undefined && listing.total_count !== total) ||
            !Array.isArray(listing.workflow_runs) || listing.workflow_runs.length > pageSize) return null;
        total = listing.total_count;
        for (const candidate of listing.workflow_runs) {
          if (!isPositiveInteger(candidate?.id) || ids.has(candidate.id)) return null;
          ids.add(candidate.id);
          if ([dispatchTitle, callbackTitle, callbackSource, dispatchTitle + suffix, callbackSource + suffix]
              .includes(candidate.display_title)) possible.push(candidate);
        }
        if (possible.length > 1 || ids.size > total) return null;
        if (ids.size === total) return possible[0] ?? null;
        if (listing.workflow_runs.length < pageSize) return null;
      }
      return null;
    };
    const publisher = await readPublisher();
    if (!isPositiveInteger(publisher?.id) || publisher.workflow_id !== owner.id || publisher.run_attempt !== 1 ||
        publisher.head_branch !== defaultBranch || !isSha(publisher.head_sha) || timestamp(publisher.created_at) < artifactTime ||
        !Number.isFinite(timestamp(publisher.created_at)) || publisher.status !== 'completed' || publisher.conclusion !== 'failure' ||
        ![publisherPath, `${publisherPath}@${defaultBranch}`, `${publisherPath}@refs/heads/${defaultBranch}`].includes(publisher.path) ||
        (publisher.event === 'repository_dispatch' ? publisher.display_title !== dispatchTitle + suffix :
          publisher.event !== 'workflow_run' || publisher.display_title !== callbackSource + suffix)) return false;
    const samePublisher = other => other && [publisherName, publisher.display_title].includes(other.name) &&
      other.repository?.full_name === fullName && other.head_repository?.full_name === fullName &&
      ['id', 'workflow_id', 'run_attempt', 'path', 'display_title', 'event', 'head_branch',
        'head_sha', 'created_at', 'status', 'conclusion'].every(field => other[field] === publisher[field]);
    if (!samePublisher(publisher)) return false;
    const evidence = dataOf(await github.rest.actions.listJobsForWorkflowRunAttempt(request({
      run_id: publisher.id, attempt_number: publisher.run_attempt, per_page: pageSize, page: 1,
    })));
    if (!completeRows(evidence, 'jobs')) return false;
    const exactJob = name => {
      const matching = evidence.jobs.filter(job => job?.name === name);
      const [job] = matching;
      return matching.length === 1 && isPositiveInteger(job.id) && job.run_id === publisher.id &&
        (!Object.hasOwn(job, 'run_attempt') || job.run_attempt === publisher.run_attempt) &&
        job.head_sha === publisher.head_sha && job.status === 'completed' ? job : null;
    };
    const fixed = exactJob('Publish Fixed PR Merge Image Tags');
    const resolver = exactJob('Resolve Exact Runtime Publication Source');
    if (!Array.isArray(resolver?.steps) ||
        !successfulStep(resolver, 'Resolve successful exact source run')) return false;
    const markers = resolver.steps.filter(step => step?.name?.startsWith('Exact runtime artifact expired'));
    const neverStarted = step => {
      if (step?.status !== 'completed' || step.conclusion !== 'skipped' ||
          Object.hasOwn(step, 'started_at') !== Object.hasOwn(step, 'completed_at')) return false;
      if (step.started_at == null || step.completed_at == null) {
        return step.started_at === step.completed_at && step.started_at == null;
      }
      // GitHub can give an unexecuted conditional step the same start and end instant.
      const started = timestamp(step.started_at);
      return Number.isFinite(started) && started >= timestamp(publisher.created_at) &&
        started === timestamp(step.completed_at);
    };
    if (fixed?.conclusion === 'skipped') {
      if (resolver.conclusion !== 'failure' ||
          (fixed.steps !== null && (!Array.isArray(fixed.steps) || !fixed.steps.every(neverStarted)))) return false;
      if (markers.length !== 1 || markers[0].status !== 'completed' || markers[0].conclusion !== 'failure' ||
          markers[0].name !== `Exact runtime artifact expired source-${run.id}-${run.run_attempt} artifact-${artifact.id} ${artifact.digest}`) return false;
    } else {
      if (resolver.conclusion !== 'success' || markers.length !== 0 ||
          fixed?.conclusion !== 'failure' || !Array.isArray(fixed.steps)) return false;
      const validation = exactStep(fixed, 'Validate exact PR source and artifact before registry login');
      const download = exactStep(fixed, 'Download successful PR image artifacts');
      const load = exactStep(fixed, 'Load fixed-tag images');
      const fence = exactStep(fixed, 'Fence current source attempt before registry login');
      const login = exactStep(fixed, 'Login to GHCR');
      const write = exactStep(fixed, 'Publish fixed PR image tags');
      const expiryPrefix = 'Exact runtime artifact expired after download failure';
      const expiryMarks = fixed.steps.filter(step => step?.name?.startsWith(expiryPrefix));
      const [expiryMark] = expiryMarks;
      const expiredDuringDownload = stepCompletedWith(download, 'failure') && expiryMarks.length === 1 &&
        stepCompletedWith(expiryMark, 'failure') &&
        expiryMark.name === `${expiryPrefix} source-${run.id}-${run.run_attempt} artifact-${artifact.id} ${artifact.digest}` &&
        neverStarted(validation) && fixed.steps.indexOf(download) < fixed.steps.indexOf(expiryMark) &&
        fixed.steps.indexOf(expiryMark) < fixed.steps.indexOf(validation);
      const refusedBeforeLogin = stepCompletedWith(download, 'success') &&
        stepCompletedWith(validation, 'success') &&
        fixed.steps.indexOf(download) < fixed.steps.indexOf(validation) &&
        fixed.steps.indexOf(validation) < fixed.steps.indexOf(fence) &&
        fixed.steps.indexOf(fence) < fixed.steps.indexOf(login) &&
        (stepCompletedWith(fence, 'failure') ||
          (stepCompletedWith(load, 'failure') && neverStarted(fence) &&
            fixed.steps.indexOf(validation) < fixed.steps.indexOf(load) &&
            fixed.steps.indexOf(load) < fixed.steps.indexOf(fence)));
      if ((!stepCompletedWith(validation, 'failure') && !expiredDuringDownload && !refusedBeforeLogin) ||
          !neverStarted(login) || !neverStarted(write) ||
          fixed.steps.indexOf(validation) >= fixed.steps.indexOf(login) ||
          fixed.steps.indexOf(login) >= fixed.steps.indexOf(write) || fixed.steps.some(step =>
        step?.name?.startsWith('PR runtime publication receipt') && !neverStarted(step))) return false;
    }
    if (!samePublisher(await readPublisher())) return false;
    return samePublisher(dataOf(await github.rest.actions.getWorkflowRun(request({run_id: publisher.id})))) &&
      await completedReceiverStillCurrent(run, deadline);
  };

  if (!await currentIdentity()) {
    core.info('Runtime refresh tuple changed during admission; no dispatch.');
    return 'obsolete';
  }
  const currentProducer = await readNewestExact();
  if (currentProducer && isExactActiveRun(currentProducer) && await selectedProducerIsActive(currentProducer)) {
    core.info('The unique newest exact runtime producer is already active; no dispatch.');
    return 'already-active';
  }
  if (!await currentIdentity()) {
    core.info('Runtime refresh tuple changed during the final producer lookup; no dispatch.');
    return 'obsolete';
  }

  let claim;
  let witness;
  let replacingDiagnostic = false;
  try {
    const prior = await latestClaim();
    if (prior?.generation >= claimGenerationLimit) {
      core.info('Runtime refresh claim inventory is full; no dispatch.');
      return 'claim-held';
    }
    let jobDeadline;
    let receiver;
    if (prior) {
      const provenPreSendOutcome = await ownerReceiptProven(prior, unsent) ||
        await ownerReceiptProven(prior, dispatchRejection) ||
        await ownerReceiptProven(prior, preSendUnavailable);
      if (!provenPreSendOutcome) receiver = await terminalReceiver(prior);
      if (!provenPreSendOutcome && !receiver) {
        core.info('Runtime refresh claim has no proven terminal receiver or trusted owner outcome; no dispatch.');
        return 'claim-held';
      }
      if (receiver?.run.run_attempt > 1) {
        jobDeadline = await admissionJobDeadline();
        if (!await priorAttemptsCouldNotPublish(receiver.run, jobDeadline - minimumClaimBudgetMs)) {
          core.info('Earlier runtime receiver attempts may have published fixed tags; retaining the claim.');
          return 'claim-held';
        }
      }
      if (receiver?.run.conclusion === 'success') {
        jobDeadline = await admissionJobDeadline();
        const proofDeadline = jobDeadline - minimumClaimBudgetMs;
        const diagnostic = diagnosticWithoutUpload(receiver);
        if (diagnostic) {
          // A later diagnostic attempt does not settle any earlier upload or publication.
          if (receiver.run.run_attempt !== 1 || now() >= proofDeadline ||
              !await currentIdentity(proofDeadline, true)) {
            core.info('The exact receiver produced only a PLAY transition diagnostic. No runtime archive was published.');
            return 'diagnostic-no-publication';
          }
        } else if (now() >= proofDeadline || !await expiredUploadCanBeRebuilt(receiver, proofDeadline)) {
          core.info('The exact runtime producer already succeeded. Retaining its claim without proven pre-write expiry.');
          return 'already-complete';
        }
        if (!diagnostic && !await currentIdentity(proofDeadline)) {
          core.info('Runtime refresh tuple changed during replacement verification; no dispatch.');
          return 'obsolete';
        }
        replacingDiagnostic = Boolean(diagnostic);
      }
      if (provenPreSendOutcome && !await currentIdentity()) {
        core.info('Runtime refresh tuple changed during owner outcome verification; no dispatch.');
        return 'obsolete';
      }
    }
    jobDeadline ??= await admissionJobDeadline();
    if (jobDeadline - now() < minimumClaimBudgetMs) {
      core.info('Insufficient admission job time remains to claim and record a pre-send outcome; no dispatch.');
      return 'admission-budget-exhausted';
    }
    const generation = (prior?.generation ?? 0) + 1;
    const date = secondsUtc(now());
    if (!isPositiveInteger(generation) || (prior && date < prior.date)) fail('Invalid successor runtime claim.');
    if (!isTrustedAdmission()) fail('Runtime claim owner revision is unproven.');
    // GitHub binds the native repository_dispatch SHA to its default branch.
    // The PR merge stays in the annotation and never becomes newly referenced.
    const ownerRevision = context.sha;
    const candidateWitness = randomBytes(32).toString('hex');
    const witnessDigest = sha256(candidateWitness);
    const tag = await github.rest.git.createTag({
      ...contextRepo, tag: tagName(generation), message: claimMessage(generation, witnessDigest, ownerRevision),
      object: ownerRevision, type: 'commit', tagger: {...tagger, date},
      ...boundedRequest(jobDeadline - ownerReceiptReserveMs, claimWriteTimeoutMs),
    });
    const annotation = parseClaimTag(tag?.data, generation);
    if (tag?.status !== 201 || annotation?.ownerRevision !== ownerRevision ||
        annotation.witnessDigest !== witnessDigest || tag.data.tagger.date !== date) {
      fail('Runtime claim tag creation is unproven.');
    }
    const ref = `refs/tags/${tagName(generation)}`;
    if (receiver && !await completedReceiverStillCurrent(receiver.run, jobDeadline - ownerReceiptReserveMs)) {
      core.info('Runtime refresh predecessor attempt changed before claiming a successor; no dispatch.');
      return 'obsolete';
    }
    const created = await github.rest.git.createRef({...contextRepo, ref, sha: tag.data.sha,
      ...boundedRequest(jobDeadline - ownerReceiptReserveMs, claimWriteTimeoutMs)});
    if (created?.status !== 201 || created.data?.ref !== ref ||
        created.data.object?.type !== 'tag' || created.data.object.sha !== tag.data.sha) {
      fail('Runtime claim ref creation is unproven.');
    }
    claim = {generation, tag_sha: tag.data.sha, jobDeadline};
    witness = candidateWitness;
  } catch {
    // A lost response is not ownership. Never adopt, update, delete, or retry a claim ref.
    core.warning('Runtime refresh claim ownership or predecessor evidence is unproven; no dispatch.');
    return 'claim-held';
  }

  let identityIsCurrent;
  let dispatchRequest;
  try {
    identityIsCurrent = await currentIdentity(claim.jobDeadline - ownerReceiptReserveMs, replacingDiagnostic);
    if (identityIsCurrent) {
      dispatchRequest = boundedRequest(claim.jobDeadline - ownerReceiptReserveMs, dispatchTimeoutMs).request;
    }
  } catch (error) {
    core.warning('Runtime refresh tuple could not be rechecked after claiming; no dispatch.');
    if (!isTrustedReceiptOwner()) return 'claim-held';
    if (error instanceof IdentityThrottle) {
      const receiptWriteCutoff = receiptWriteDeadline(claim);
      if (Math.max(now(), error.retryAt) >= receiptWriteCutoff) {
        core.warning('Provider throttle outlasts the bounded receipt window; keeping the claim held.');
        return 'claim-held';
      }
      if (error.retryAt > now()) await sleep(error.retryAt - now());
      if (now() < error.retryAt || now() >= receiptWriteCutoff) return 'claim-held';
    }
    return await recordOwnerReceipt(claim, preSendUnavailable) ? 'pre-send-unavailable' : 'claim-held';
  }

  if (!identityIsCurrent) {
    core.info('Runtime refresh tuple changed after claiming; no dispatch.');
    if (!isTrustedReceiptOwner() || !await recordOwnerReceipt(claim, unsent)) return 'claim-held';
    return 'obsolete';
  }

  try {
    const dispatched = await github.rest.repos.createDispatchEvent({
      ...contextRepo,
      event_type: 'pr-runtime-base-refresh',
      client_payload: {
        ...tuple,
        image_tag: `pr-merge-${input.merge_sha}`,
        runtime_refresh_claim: String(claim.generation),
        runtime_refresh_claim_witness: witness,
      },
      request: {...dispatchRequest, redirect: 'error'},
    });
    if (dispatched?.status !== 204) fail('Unexpected runtime refresh dispatch status.');
  } catch (error) {
    if (isTrustedReceiptOwner() && isDefinitiveDispatchRejection(error) &&
        await recordOwnerReceipt(claim, dispatchRejection)) {
      core.info('GitHub rejected the runtime refresh request at validation. Recorded the claim outcome.');
      return 'dispatch-rejected';
    }
    core.warning('Runtime refresh dispatch acceptance is unproven; leaving the claim held without retry.');
    return 'claim-held';
  } finally {
    witness = undefined;
  }
  // Registration is asynchronous. A visible run cannot establish ownership;
  // later admission reads the exact receiver receipt before advancing the claim.
  core.info('GitHub accepted the dispatch request. The exact receiver receipt is still pending.');
  return 'dispatch-accepted';
};
