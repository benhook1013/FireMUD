package net.firedevops.firemud.gamesession.service.impl;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.LoggingUtil;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.entity.RuntimeRegionStatus;
import net.firedevops.firemud.gamesession.entity.TickBatch;
import net.firedevops.firemud.gamesession.entity.TickEffect;
import net.firedevops.firemud.gamesession.repository.GameplayCommandRepository;
import net.firedevops.firemud.gamesession.repository.TickBatchRepository;
import net.firedevops.firemud.gamesession.repository.TickEffectRepository;
import net.firedevops.firemud.gamesession.service.DurableGameplayCommandExecutionService;
import net.firedevops.firemud.gamesession.service.DurableRemoteFollowupExecutionService;
import net.firedevops.firemud.gamesession.service.RemoteFollowupDrainService;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.GenericToStringSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class TickBatchExecutionService {
  private static final Logger logger = LoggingUtil.getLogger(TickBatchExecutionService.class);
  private static final int PENDING_REPLAY_RESTORE_ALERT_CONSECUTIVE_FAILURES = 3;
  private static final String REMOTE_FOLLOWUP_BATCH_SOURCE = "REMOTE_FOLLOWUP_DRAIN";
  private static final DefaultRedisScript<Long> RESTORE_PENDING_PROJECTION_SCRIPT =
      buildRestorePendingProjectionScript();

  private final MeterRegistry meterRegistry;
  private final RedisTemplate<String, Object> redisTemplate;
  private final GameplayCommandRepository gameplayCommandRepository;
  private final TickBatchRepository tickBatchRepository;
  private final TickEffectRepository tickEffectRepository;
  private final DurableGameplayCommandExecutionService durableGameplayCommandExecutionService;
  private final DurableRemoteFollowupExecutionService durableRemoteFollowupExecutionService;
  private final RemoteFollowupDrainService remoteFollowupDrainService;
  private final TickQueueControlService tickQueueControlService;
  private final GameplayCommandExecutionFenceService gameplayCommandExecutionFenceService;
  private final TransactionOperations transactionOperations;
  private final RedisTemplate<String, Object> fencedScriptRedisTemplate;
  private final Counter pendingReplayRestoreFailuresCounter;
  private final Counter pendingReplayRestoreAlertCounter;
  // This is intentionally service-process-wide and unlabelled; exact scope remains durable
  // tick-batch/runtime-health evidence rather than a high-cardinality metric dimension.
  private final AtomicInteger consecutivePendingReplayRestoreFailures = new AtomicInteger();

  @Autowired
  TickBatchExecutionService(
      MeterRegistry meterRegistry,
      @CoordinationRedis RedisTemplate<String, Object> redisTemplate,
      GameplayCommandRepository gameplayCommandRepository,
      TickBatchRepository tickBatchRepository,
      TickEffectRepository tickEffectRepository,
      DurableGameplayCommandExecutionService durableGameplayCommandExecutionService,
      DurableRemoteFollowupExecutionService durableRemoteFollowupExecutionService,
      RemoteFollowupDrainService remoteFollowupDrainService,
      TickQueueControlService tickQueueControlService,
      GameplayCommandExecutionFenceService gameplayCommandExecutionFenceService,
      PlatformTransactionManager transactionManager) {
    this(
        meterRegistry,
        redisTemplate,
        gameplayCommandRepository,
        tickBatchRepository,
        tickEffectRepository,
        durableGameplayCommandExecutionService,
        durableRemoteFollowupExecutionService,
        remoteFollowupDrainService,
        tickQueueControlService,
        gameplayCommandExecutionFenceService,
        new TransactionTemplate(transactionManager));
  }

  TickBatchExecutionService(
      MeterRegistry meterRegistry,
      @CoordinationRedis RedisTemplate<String, Object> redisTemplate,
      GameplayCommandRepository gameplayCommandRepository,
      TickBatchRepository tickBatchRepository,
      TickEffectRepository tickEffectRepository,
      DurableGameplayCommandExecutionService durableGameplayCommandExecutionService,
      DurableRemoteFollowupExecutionService durableRemoteFollowupExecutionService,
      RemoteFollowupDrainService remoteFollowupDrainService,
      TickQueueControlService tickQueueControlService,
      GameplayCommandExecutionFenceService gameplayCommandExecutionFenceService,
      TransactionOperations transactionOperations) {
    this.meterRegistry = meterRegistry;
    this.redisTemplate = redisTemplate;
    this.gameplayCommandRepository = gameplayCommandRepository;
    this.tickBatchRepository = tickBatchRepository;
    this.tickEffectRepository = tickEffectRepository;
    this.durableGameplayCommandExecutionService = durableGameplayCommandExecutionService;
    this.durableRemoteFollowupExecutionService = durableRemoteFollowupExecutionService;
    this.remoteFollowupDrainService = remoteFollowupDrainService;
    this.tickQueueControlService = tickQueueControlService;
    this.gameplayCommandExecutionFenceService = gameplayCommandExecutionFenceService;
    this.transactionOperations = transactionOperations;
    this.fencedScriptRedisTemplate = FencedRedisScriptSupport.createTemplate(redisTemplate);
    this.pendingReplayRestoreFailuresCounter =
        meterRegistry.counter("tick_pending_replay_restore_failures_total");
    this.pendingReplayRestoreAlertCounter =
        meterRegistry.counter("tick_pending_replay_restore_alert_total");
    Gauge.builder(
            "tick_pending_replay_restore_consecutive_failures",
            consecutivePendingReplayRestoreFailures,
            AtomicInteger::get)
        .register(meterRegistry);
    Gauge.builder(
            "tick_pending_replay_restore_alert_threshold_failures",
            this,
            ignored -> PENDING_REPLAY_RESTORE_ALERT_CONSECUTIVE_FAILURES)
        .register(meterRegistry);
  }

  void restorePendingProjection(
      TickQueueControlService.QueueLockLease lease,
      Long tenantId,
      Long gameInstanceId,
      List<TickQueuedCommandEnvelope> pendingEntries,
      List<TickQueuedCommandEnvelope> sealedEntries) {
    restorePendingProjection(
        lease, tenantId, gameInstanceId, pendingEntries, sealedEntries, List.of());
  }

  void restorePendingProjection(
      TickQueueControlService.QueueLockLease lease,
      Long tenantId,
      Long gameInstanceId,
      List<TickQueuedCommandEnvelope> pendingEntries,
      List<TickQueuedCommandEnvelope> sealedEntries,
      List<TickQueuedCommandEnvelope> terminalizedEntries) {
    if (lease == null) {
      throw new IllegalArgumentException("Active tick lease is required for pending projection");
    }
    tickQueueControlService.ensureCommandIndex(lease, tenantId, gameInstanceId);
    requireRestorableCommandIdentifiers(pendingEntries);
    requireRestorableCommandIdentifiers(sealedEntries);
    requireRestorableCommandIdentifiers(terminalizedEntries);
    List<TickQueuedCommandEnvelope> redisOnlyEntries =
        redisOnlyEntries(pendingEntries, sealedEntries, terminalizedEntries);
    String pendingKey = tickQueueControlService.pendingKey(tenantId, gameInstanceId);
    String queueKey = tickQueueControlService.queueKey(tenantId, gameInstanceId);
    String commandIndexKey = tickQueueControlService.commandIndexKey(tenantId, gameInstanceId);
    List<Object> scriptArguments = new ArrayList<>();
    scriptArguments.add(lease.token());
    scriptArguments.add(String.valueOf(pendingEntries.size()));
    pendingEntries.forEach(
        entry -> scriptArguments.add(restoreQueuePayloadArgument(queuePayload(entry))));
    scriptArguments.add(String.valueOf(sealedEntries.size()));
    sealedEntries.forEach(
        entry -> scriptArguments.add(restoreQueuePayloadArgument(queuePayload(entry))));
    scriptArguments.add(String.valueOf(redisOnlyEntries.size()));
    redisOnlyEntries.forEach(
        entry -> scriptArguments.add(restoreQueuePayloadArgument(queuePayload(entry))));
    scriptArguments.add(String.valueOf(terminalizedEntries.size()));
    terminalizedEntries.forEach(
        entry -> scriptArguments.add(restoreQueuePayloadArgument(queuePayload(entry))));
    Long restored;
    try {
      restored =
          executeRestorePendingProjectionScript(
              List.of(pendingKey, queueKey, commandIndexKey, lease.key()),
              scriptArguments.toArray());
    } catch (RuntimeException ex) {
      recordPendingReplayRestoreFailure(tenantId, gameInstanceId, "exception");
      throw ex;
    }
    if (Long.valueOf(-1L).equals(restored)) {
      recordPendingReplayRestoreFailure(tenantId, gameInstanceId, "lease_lost");
      lease.markLost();
      throw new TickQueueControlService.QueueUnavailableException(
          "Lost tick lock " + lease.key() + " during Redis pending projection reconciliation");
    }
    if (!Long.valueOf(1L).equals(restored)) {
      recordPendingReplayRestoreFailure(tenantId, gameInstanceId, "not_committed");
      throw new IllegalStateException(
          "Redis pending projection reconciliation did not commit for gameInstanceId="
              + gameInstanceId);
    }
    boolean durableRequeueRecorded = true;
    try {
      if (!redisOnlyEntries.isEmpty()) {
        recordRequeuedActions(tenantId, gameInstanceId, redisOnlyEntries);
      }
    } catch (RuntimeException ex) {
      durableRequeueRecorded = false;
      recordPendingReplayRestoreFailure(tenantId, gameInstanceId, "durable_requeue");
      logger.warn(
          "Pending replay restore durable requeue reconciliation failed after Redis commit "
              + "tenantId={} gameInstanceId={} redisOnlyCount={}",
          tenantId,
          gameInstanceId,
          redisOnlyEntries.size(),
          ex);
    }
    if (durableRequeueRecorded) {
      consecutivePendingReplayRestoreFailures.set(0);
    }
  }

  private void recordPendingReplayRestoreFailure(
      Long tenantId, Long gameInstanceId, String failureKind) {
    pendingReplayRestoreFailuresCounter.increment();
    int consecutiveFailures = consecutivePendingReplayRestoreFailures.incrementAndGet();
    if (consecutiveFailures == PENDING_REPLAY_RESTORE_ALERT_CONSECUTIVE_FAILURES) {
      pendingReplayRestoreAlertCounter.increment();
      logger.warn(
          "Pending replay restore failure threshold reached tenantId={} gameInstanceId={} "
              + "failureKind={} consecutiveFailures={} threshold={}",
          tenantId,
          gameInstanceId,
          failureKind,
          consecutiveFailures,
          PENDING_REPLAY_RESTORE_ALERT_CONSECUTIVE_FAILURES);
    }
  }

  private Long executeRestorePendingProjectionScript(List<String> keys, Object... arguments) {
    if (fencedScriptRedisTemplate == null) {
      return redisTemplate.execute(
          RESTORE_PENDING_PROJECTION_SCRIPT, keys, unwrapRestoreScriptArguments(arguments));
    }
    RedisSerializer<?> valueSerializer = fencedScriptRedisTemplate.getValueSerializer();
    if (valueSerializer == null) {
      return redisTemplate.execute(
          RESTORE_PENDING_PROJECTION_SCRIPT, keys, unwrapRestoreScriptArguments(arguments));
    }
    return fencedScriptRedisTemplate.execute(
        RESTORE_PENDING_PROJECTION_SCRIPT,
        restorePendingProjectionScriptArgumentSerializer(valueSerializer),
        new GenericToStringSerializer<>(Long.class),
        keys,
        arguments);
  }

  private Object[] unwrapRestoreScriptArguments(Object[] arguments) {
    return java.util.Arrays.stream(arguments)
        .map(argument ->
            argument instanceof RestoreQueuePayloadArgument payload ? payload.value() : argument)
        .toArray();
  }

  static Object restoreQueuePayloadArgument(String value) {
    return new RestoreQueuePayloadArgument(value);
  }

  static RedisSerializer<Object> restorePendingProjectionScriptArgumentSerializer(
      RedisSerializer<?> valueSerializer) {
    return new RestorePendingProjectionScriptArgumentSerializer(valueSerializer);
  }

  private record RestoreQueuePayloadArgument(String value) {}

  private static final class RestorePendingProjectionScriptArgumentSerializer
      implements RedisSerializer<Object> {
    private static final StringRedisSerializer RAW_STRING_SERIALIZER = new StringRedisSerializer();

    @SuppressWarnings("unchecked")
    private RestorePendingProjectionScriptArgumentSerializer(RedisSerializer<?> valueSerializer) {
      this.valueSerializer = (RedisSerializer<Object>) valueSerializer;
    }

    private final RedisSerializer<Object> valueSerializer;

    @Override
    public byte[] serialize(Object value) {
      if (value instanceof RestoreQueuePayloadArgument payload) {
        return valueSerializer.serialize(payload.value());
      }
      if (value instanceof String string) {
        return RAW_STRING_SERIALIZER.serialize(string);
      }
      throw new IllegalArgumentException(
          "Restore script arguments must be strings or explicit queue payloads");
    }

    @Override
    public Object deserialize(byte[] bytes) {
      return RAW_STRING_SERIALIZER.deserialize(bytes);
    }
  }

  void preparePendingProjectionReconciliation(
      Long tenantId,
      Long gameInstanceId,
      List<TickQueuedCommandEnvelope> pendingEntries,
      List<TickQueuedCommandEnvelope> sealedEntries) {
    requireRestorableCommandIdentifiers(pendingEntries);
    requireRestorableCommandIdentifiers(sealedEntries);
    List<TickQueuedCommandEnvelope> redisOnlyEntries =
        redisOnlyEntries(pendingEntries, sealedEntries);
    if (redisOnlyEntries.isEmpty()) {
      return;
    }
    Instant now = Instant.now();
    updateGameplayCommands(
        tenantId,
        gameInstanceId,
        null,
        null,
        redisOnlyEntries,
        "RETRY_QUEUED",
        "PENDING",
        now,
        "MANIFEST_MISMATCH",
        "Redis pending entry was returned to queue because sealed replay manifest won",
        false);
  }

  private List<TickQueuedCommandEnvelope> redisOnlyEntries(
      List<TickQueuedCommandEnvelope> pendingEntries,
      List<TickQueuedCommandEnvelope> sealedEntries) {
    return redisOnlyEntries(pendingEntries, sealedEntries, List.of());
  }

  private List<TickQueuedCommandEnvelope> redisOnlyEntries(
      List<TickQueuedCommandEnvelope> pendingEntries,
      List<TickQueuedCommandEnvelope> sealedEntries,
      List<TickQueuedCommandEnvelope> terminalizedEntries) {
    Set<String> sealedCommandIds =
        sealedEntries.stream()
            .map(TickQueuedCommandEnvelope::commandId)
            .collect(java.util.stream.Collectors.toSet());
    Set<String> terminalizedCommandIds =
        terminalizedEntries.stream()
            .map(TickQueuedCommandEnvelope::commandId)
            .collect(java.util.stream.Collectors.toSet());
    return pendingEntries.stream()
        .filter(entry ->
            entry.commandId() != null
                && !entry.commandId().isBlank()
                && !sealedCommandIds.contains(entry.commandId())
                && !terminalizedCommandIds.contains(entry.commandId()))
        .toList();
  }

  private String queuePayload(TickQueuedCommandEnvelope entry) {
    return tickQueueControlService.queuePayload(
        entry.requiresSoloTick(), entry.commandId(), entry.command());
  }

  private static DefaultRedisScript<Long> buildRestorePendingProjectionScript() {
    DefaultRedisScript<Long> script = new DefaultRedisScript<>();
    script.setResultType(Long.class);
    script.setScriptSource(
        new ResourceScriptSource(new ClassPathResource("redis/restore_pending_projection.lua")));
    return script;
  }

  static String restorePendingProjectionScriptText() {
    return RESTORE_PENDING_PROJECTION_SCRIPT.getScriptAsString();
  }

  void markBatchManifestMismatch(
      TickBatch batch, List<TickQueuedCommandEnvelope> entries, String actualManifestDigest) {
    requireNoEntityDispatch(batch);
    Instant now = Instant.now();
    String failureMessage =
        truncate(
            "Pending replay digest %s no longer matches sealed batch manifest %s"
                .formatted(actualManifestDigest, batch.getSelectedWorkManifestDigest()),
            500);
    batch.setStatus("ABANDONED");
    batch.setCompletedAt(now);
    batch.setFailureCode("MANIFEST_MISMATCH");
    batch.setFailureMessage(failureMessage);
    tickBatchRepository.save(batch);
    updateEffectStatuses(
        batch.getTickBatchId(), "ABANDONED", now, "MANIFEST_MISMATCH", failureMessage);
    updateGameplayCommands(
        batch.getTenantId(),
        batch.getGameInstanceId(),
        batch.getRegionId(),
        batch.getRegionEpoch(),
        entries,
        "RETRY_QUEUED",
        "PENDING",
        now,
        "MANIFEST_MISMATCH",
        failureMessage,
        false);
    recordRequeuedActions(batch.getTenantId(), batch.getGameInstanceId(), entries);
    meterRegistry.counter("tick_manifest_mismatch_total").increment();
  }

  void markBatchIncompatibleReplay(
      TickBatch batch, List<TickQueuedCommandEnvelope> entries, String failureMessage) {
    requireNoEntityDispatch(batch);
    Instant now = Instant.now();
    String message = truncate(failureMessage, 500);
    batch.setStatus("ABANDONED");
    batch.setCompletedAt(now);
    batch.setFailureCode("INCOMPATIBLE_SEALED_REPLAY");
    batch.setFailureMessage(message);
    tickBatchRepository.save(batch);
    updateEffectStatuses(
        batch.getTickBatchId(), "ABANDONED", now, "INCOMPATIBLE_SEALED_REPLAY", message);
    updateGameplayCommands(
        batch.getTenantId(),
        batch.getGameInstanceId(),
        batch.getRegionId(),
        batch.getRegionEpoch(),
        entries,
        "RETRY_QUEUED",
        "PENDING",
        now,
        "INCOMPATIBLE_SEALED_REPLAY",
        message,
        false);
    recordRequeuedActions(batch.getTenantId(), batch.getGameInstanceId(), entries);
    // One abandoned batch produces one metric even when its sealed entries are replayed together.
    meterRegistry.counter("tick_incompatible_sealed_replay_total").increment();
  }

  void markBatchDrained(TickBatch batch, List<TickQueuedCommandEnvelope> entries) {
    BatchDrainState originalState = BatchDrainState.capture(batch);
    Instant now = Instant.now();
    try {
      transactionOperations.executeWithoutResult(
          status -> markBatchDrainedInTransaction(batch, entries, now));
    } catch (RuntimeException | Error ex) {
      originalState.restore(batch);
      throw ex;
    }
    logger.info(
        "Drained durable tick batch tickBatchId={} tenantId={} gameInstanceId={} commandCount={}",
        batch.getTickBatchId(),
        batch.getTenantId(),
        batch.getGameInstanceId(),
        batch.getCommandCount());
  }

  private void markBatchDrainedInTransaction(
      TickBatch batch, List<TickQueuedCommandEnvelope> entries, Instant completedAt) {
    RuntimeRegionStatus ownership =
        requireCurrentOwnership(batch, false).orElseThrow(IllegalStateException::new);
    batch.setStatus("DRAINED");
    batch.setCompletedAt(completedAt);
    tickBatchRepository.save(batch);
    updateEffectStatuses(batch.getTickBatchId(), "DRAINED", completedAt, null, null);
    updateGameplayCommands(
        batch.getTenantId(),
        batch.getGameInstanceId(),
        batch.getRegionId(),
        batch.getRegionEpoch(),
        entries,
        "DRAINED",
        "PENDING",
        completedAt,
        null,
        null,
        false);
    ownership.setUpdatedAt(completedAt);
    tickQueueControlService.commitDrainedBatch(ownership, batch.getTickBatchId());
  }

  void markRemoteFollowupBatchDrained(TickBatch batch) {
    BatchDrainState originalState = BatchDrainState.capture(batch);
    Instant now = Instant.now();
    try {
      transactionOperations.executeWithoutResult(
          status -> markRemoteFollowupBatchDrainedInTransaction(batch, now));
    } catch (RuntimeException | Error ex) {
      originalState.restore(batch);
      throw ex;
    }
    logger.info(
        "Drained durable remote followup batch tickBatchId={} tenantId={} gameInstanceId={}",
        batch.getTickBatchId(),
        batch.getTenantId(),
        batch.getGameInstanceId());
  }

  private void markRemoteFollowupBatchDrainedInTransaction(TickBatch batch, Instant completedAt) {
    RuntimeRegionStatus ownership =
        requireCurrentOwnership(batch, false).orElseThrow(IllegalStateException::new);
    batch.setStatus("DRAINED");
    batch.setCompletedAt(completedAt);
    tickBatchRepository.save(batch);
    updateEffectStatuses(batch.getTickBatchId(), "DRAINED", completedAt, null, null);
    ownership.setUpdatedAt(completedAt);
    tickQueueControlService.commitDrainedBatch(ownership, batch.getTickBatchId());
  }

  private record BatchDrainState(
      String status, Instant completedAt, String failureCode, String failureMessage) {
    private static BatchDrainState capture(TickBatch batch) {
      return new BatchDrainState(
          batch.getStatus(),
          batch.getCompletedAt(),
          batch.getFailureCode(),
          batch.getFailureMessage());
    }

    private void restore(TickBatch batch) {
      batch.setStatus(status);
      batch.setCompletedAt(completedAt);
      batch.setFailureCode(failureCode);
      batch.setFailureMessage(failureMessage);
    }
  }

  void requireCompleteEffectSet(TickBatch batch) {
    List<TickEffect> effects = tickEffectRepository.findByTickBatchId(batch.getTickBatchId());
    int actualEffectCount = effects.size();
    if (actualEffectCount != batch.getExpectedEffectCount()) {
      throw new IllegalStateException(
          "Durable tick batch effect count mismatch for tickBatchId=%s expected=%d actual=%d"
              .formatted(
                  batch.getTickBatchId(), batch.getExpectedEffectCount(), actualEffectCount));
    }
  }

  void markBatchAbandoned(
      TickBatch batch,
      List<TickQueuedCommandEnvelope> entries,
      String failureCode,
      String failureMessage,
      TickQueueControlService.QueueLockLease tickLease) {
    Instant now = Instant.now();
    boolean wasDrained = "DRAINED".equals(batch.getStatus());
    if (isRemoteFollowupBatch(batch)) {
      markRemoteFollowupBatchAbandoned(batch, failureCode, failureMessage);
      return;
    }
    if (wasDrained) {
      abandonDrainedBatch(batch, failureCode, failureMessage, tickLease);
      return;
    }
    requireNoEntityDispatch(batch);
    batch.setStatus("ABANDONED");
    batch.setCompletedAt(now);
    batch.setFailureCode(failureCode);
    batch.setFailureMessage(truncate(failureMessage, 500));
    tickBatchRepository.save(batch);
    updateEffectStatuses(batch.getTickBatchId(), "ABANDONED", now, failureCode, failureMessage);
    updateGameplayCommands(
        batch.getTenantId(),
        batch.getGameInstanceId(),
        batch.getRegionId(),
        batch.getRegionEpoch(),
        entries,
        "RETRY_QUEUED",
        "PENDING",
        now,
        failureCode,
        failureMessage,
        false);
    recordRequeuedActions(batch.getTenantId(), batch.getGameInstanceId(), entries);
    remoteFollowupDrainService.releaseClaimedFollowups(
        batch.getTickBatchId(), failureCode, failureMessage);
    logger.warn(
        "Abandoned durable tick batch tickBatchId={} tenantId={} gameInstanceId={} code={} message={}",
        batch.getTickBatchId(),
        batch.getTenantId(),
        batch.getGameInstanceId(),
        failureCode,
        truncate(failureMessage, 500));
  }

  void markRemoteFollowupBatchAbandoned(
      TickBatch batch, String failureCode, String failureMessage) {
    Instant now = Instant.now();
    BatchDrainState originalState = BatchDrainState.capture(batch);
    try {
      transactionOperations.executeWithoutResult(status ->
          markRemoteFollowupBatchAbandonedInTransaction(batch, now, failureCode, failureMessage));
    } catch (RuntimeException | Error ex) {
      originalState.restore(batch);
      throw ex;
    }
    logger.warn(
        "Abandoned durable remote followup batch tickBatchId={} tenantId={} gameInstanceId={} code={} message={}",
        batch.getTickBatchId(),
        batch.getTenantId(),
        batch.getGameInstanceId(),
        failureCode,
        truncate(failureMessage, 500));
  }

  private void markRemoteFollowupBatchAbandonedInTransaction(
      TickBatch batch, Instant completedAt, String failureCode, String failureMessage) {
    batch.setStatus("ABANDONED");
    batch.setCompletedAt(completedAt);
    batch.setFailureCode(failureCode);
    batch.setFailureMessage(truncate(failureMessage, 500));
    tickBatchRepository.save(batch);
    abandonUnfinishedRemoteFollowupEffects(
        batch.getTickBatchId(), completedAt, failureCode, failureMessage);
    remoteFollowupDrainService.releaseClaimedFollowups(
        batch.getTickBatchId(), failureCode, failureMessage);
  }

  void executeDurableEffects(
      Long tenantId, Long gameInstanceId, TickQueueControlService.QueueLockLease tickLease) {
    Objects.requireNonNull(tickLease, "Active tick lease is required to execute durable effects");
    List<TickBatch> drainedBatches =
        tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            tenantId, gameInstanceId, "DRAINED");
    batchLoop:
    for (TickBatch batch : drainedBatches) {
      try {
        requireCurrentOwnership(batch, false);
      } catch (TickQueueControlService.StaleOwnershipException ex) {
        if (isRemoteFollowupBatch(batch)) {
          markRemoteFollowupBatchAbandoned(batch, "STALE_EXECUTOR_FENCE", ex.getMessage());
        } else {
          abandonDrainedBatch(batch, "STALE_EXECUTOR_FENCE", ex.getMessage(), tickLease);
        }
        continue;
      }
      requireCompleteEffectSet(batch);
      List<TickEffect> drainedEffects =
          tickEffectRepository.findUnfinishedByTickBatchId(batch.getTickBatchId());
      if (drainedEffects.isEmpty()) {
        batch.setStatus("APPLIED");
        tickBatchRepository.save(batch);
        continue;
      }
      for (TickEffect effect : drainedEffects) {
        try {
          requireCurrentOwnership(batch, false);
          executeDurableEffect(batch, effect);
        } catch (TickQueueControlService.StaleOwnershipException ex) {
          if (isRemoteFollowupBatch(batch)) {
            markRemoteFollowupBatchAbandoned(batch, "STALE_EXECUTOR_FENCE", ex.getMessage());
          } else {
            abandonDrainedBatch(batch, "STALE_EXECUTOR_FENCE", ex.getMessage(), tickLease);
          }
          continue batchLoop;
        }
      }
      if (tickEffectRepository.findUnfinishedByTickBatchId(batch.getTickBatchId()).isEmpty()) {
        batch.setStatus("APPLIED");
        tickBatchRepository.save(batch);
      }
    }
  }

  Optional<RuntimeRegionStatus> requireCurrentOwnership(TickBatch batch, boolean allowPausedOwner) {
    RuntimeRegionStatus status =
        tickQueueControlService.requireRuntimeOwnership(
            batch.getTenantId(), batch.getGameInstanceId(), batch.getRegionId());
    if (status.getRegionEpoch() != batch.getRegionEpoch()
        || !status.getExecutorFence().equals(batch.getExecutorFence())
        || (!allowPausedOwner && status.isPaused())) {
      throw new TickQueueControlService.StaleOwnershipException(
          "Stale runtime ownership for tickBatchId=%s expected=(epoch=%d,fence=%s) actual=(epoch=%d,fence=%s,paused=%s)"
              .formatted(
                  batch.getTickBatchId(),
                  batch.getRegionEpoch(),
                  batch.getExecutorFence(),
                  status.getRegionEpoch(),
                  status.getExecutorFence(),
                  status.isPaused()));
    }
    return Optional.of(status);
  }

  private void abandonDrainedBatch(
      TickBatch batch,
      String failureCode,
      String failureMessage,
      TickQueueControlService.QueueLockLease tickLease) {
    transactionOperations.executeWithoutResult(status -> {
      Instant now = Instant.now();
      List<TickEffect> unfinished =
          tickEffectRepository.lockUnfinishedByTickBatchId(batch.getTickBatchId());
      List<TickEffect> safeToRequeue =
          unfinished.stream().filter(effect -> !effect.entityDispatched()).toList();
      requeueRemainingDrainedEffects(
          batch, safeToRequeue, now, failureCode, failureMessage, tickLease);
      if (safeToRequeue.size() != unfinished.size()) {
        // The original owner may have lost the reply after Entity committed.
        return;
      }
      remoteFollowupDrainService.releaseClaimedFollowups(
          batch.getTickBatchId(), failureCode, failureMessage);
      batch.setStatus("ABANDONED");
      batch.setCompletedAt(now);
      batch.setFailureCode(failureCode);
      batch.setFailureMessage(truncate(failureMessage, 500));
      tickBatchRepository.save(batch);
      logger.warn(
          "Abandoned drained tick batch tickBatchId={} code={} requeuedEffects={}",
          batch.getTickBatchId(),
          failureCode,
          safeToRequeue.size());
    });
  }

  private void requeueRemainingDrainedEffects(
      TickBatch batch,
      List<TickEffect> drainedEffects,
      Instant now,
      String failureCode,
      String failureMessage,
      TickQueueControlService.QueueLockLease tickLease) {
    if (drainedEffects.isEmpty()) {
      return;
    }
    List<GameplayCommand> commands = loadCommandsForEffects(batch, drainedEffects);
    requeueCommands(batch.getTenantId(), batch.getGameInstanceId(), commands, tickLease);
    for (TickEffect effect : drainedEffects) {
      effect.setStatus("ABANDONED");
      effect.setCompletedAt(now);
      effect.setFailureCode(failureCode);
      effect.setFailureMessage(truncate(failureMessage, 500));
    }
    tickEffectRepository.saveAll(drainedEffects);
    for (GameplayCommand command : commands) {
      command.setExecutionOutcome("RETRY_QUEUED");
      stampQueueSource(command, "RETRY_QUEUED", null, 0);
      command.setGameplayResult("PENDING");
      command.setCompletedAt(null);
      command.setLastAttemptAt(now);
      command.setFailureCode(failureCode);
      command.setFailureMessage(truncate(failureMessage, 500));
    }
    if (!commands.isEmpty()) {
      gameplayCommandRepository.saveAll(commands);
    }
    recordRequeuedCommands(commands);
  }

  private boolean isRemoteFollowupBatch(TickBatch batch) {
    return REMOTE_FOLLOWUP_BATCH_SOURCE.equals(batch.getBatchSource());
  }

  private void abandonUnfinishedRemoteFollowupEffects(
      String tickBatchId, Instant completedAt, String failureCode, String failureMessage) {
    List<TickEffect> unfinishedEffects =
        tickEffectRepository.findByTickBatchId(tickBatchId).stream()
            .filter(effect ->
                "STAGED".equals(effect.getStatus()) || "DRAINED".equals(effect.getStatus()))
            .toList();
    for (TickEffect effect : unfinishedEffects) {
      effect.setStatus("ABANDONED");
      effect.setCompletedAt(completedAt);
      effect.setFailureCode(failureCode);
      effect.setFailureMessage(truncate(failureMessage, 500));
    }
    if (!unfinishedEffects.isEmpty()) {
      tickEffectRepository.saveAll(unfinishedEffects);
    }
  }

  private void requeueCommands(
      Long tenantId,
      Long gameInstanceId,
      List<GameplayCommand> commands,
      TickQueueControlService.QueueLockLease tickLease) {
    Objects.requireNonNull(tickLease, "Active tick lease is required to requeue drained commands");
    for (GameplayCommand command : commands) {
      requireRestorableCommandId(command.getCommandId());
    }
    for (int index = commands.size() - 1; index >= 0; index--) {
      GameplayCommand command = commands.get(index);
      tickQueueControlService.requeueCommand(
          tickLease,
          tenantId,
          gameInstanceId,
          command.getCommandId(),
          command.getCommandText(),
          command.isRequiresSoloTick());
    }
  }

  private void requireRestorableCommandIdentifiers(List<TickQueuedCommandEnvelope> entries) {
    for (TickQueuedCommandEnvelope entry : entries) {
      requireRestorableCommandId(entry.commandId());
    }
  }

  private void requireRestorableCommandId(String commandId) {
    try {
      TickQueueControlService.requireDurableCommandIdWireSafe(commandId, "command_id");
    } catch (TickQueueControlService.MissingDurableCommandIdException ex) {
      throw new IllegalStateException(
          "Cannot restore or requeue tick work without a durable command id", ex);
    } catch (IllegalArgumentException ex) {
      throw new IllegalStateException(
          "Cannot restore or requeue tick work with an unsafe command id", ex);
    }
  }

  private void recordRequeuedActions(
      Long tenantId, Long gameInstanceId, List<TickQueuedCommandEnvelope> entries) {
    if (entries.isEmpty()) {
      return;
    }
    recordRequeuedCommands(loadCommands(tenantId, gameInstanceId, entries), entries.size());
  }

  private void recordRequeuedCommands(List<GameplayCommand> commands) {
    recordRequeuedCommands(commands, commands.size());
  }

  private void recordRequeuedCommands(List<GameplayCommand> commands, int fallbackCount) {
    if (!commands.isEmpty()) {
      Map<String, Long> countsBySource =
          commands.stream()
              .collect(
                  java.util.stream.Collectors.groupingBy(
                      this::requeueMetricSource, java.util.stream.Collectors.counting()));
      countsBySource.forEach((source, count) ->
          meterRegistry.counter("tick_requeued_action_total", "source", source).increment(count));
      return;
    }
    if (fallbackCount > 0) {
      meterRegistry
          .counter("tick_requeued_action_total", "source", "unknown")
          .increment(fallbackCount);
    }
  }

  private String requeueMetricSource(GameplayCommand command) {
    String sourceType = normalize(command.getSourceType()).trim();
    if ("PLAYER".equalsIgnoreCase(sourceType)) {
      return "player";
    }
    if ("AUTOMATION".equalsIgnoreCase(sourceType)) {
      return "automation";
    }
    if ("REMOTE_FOLLOWUP".equalsIgnoreCase(sourceType)) {
      return "remote_followup";
    }
    return "unknown";
  }

  private void executeDurableEffect(TickBatch batch, TickEffect effect) {
    if ("REMOTE_FOLLOWUP".equals(effect.getEffectType())) {
      transactionOperations.executeWithoutResult(status -> {
        DurableRemoteFollowupExecutionService.DurableRemoteFollowupExecutionResult result =
            durableRemoteFollowupExecutionService.execute(effect);
        if ("RETRY_QUEUED".equals(result.effectStatus())) {
          markEffectRetryable(effect, result.failureCode(), result.failureMessage());
        } else {
          markEffectTerminal(
              batch,
              effect,
              result.effectStatus(),
              "COMPLETED",
              "NOT_APPLIED",
              result.failureCode(),
              result.failureMessage());
        }
      });
      return;
    }
    if (effect.getCommandId() == null || effect.getCommandId().isBlank()) {
      markEffectTerminal(
          batch,
          effect,
          "REJECTED",
          "COMPLETED",
          "NOT_APPLIED",
          "COMMAND_ID_REQUIRED",
          "Durable effect execution requires a linked command id");
      return;
    }
    GameplayCommand command =
        gameplayCommandRepository
            .findByTenantIdAndGameInstanceIdAndCommandId(
                batch.getTenantId(), batch.getGameInstanceId(), effect.getCommandId())
            .orElse(null);
    if (command == null) {
      markEffectTerminal(
          batch,
          effect,
          "REJECTED",
          "COMPLETED",
          "NOT_APPLIED",
          "COMMAND_NOT_FOUND",
          "Durable effect execution could not load the linked gameplay command");
      return;
    }
    Optional<GameplayCommandExecutionFenceService.FenceFailure> fenceFailure =
        gameplayCommandExecutionFenceService.validate(batch, command);
    if (fenceFailure.isPresent()) {
      GameplayCommandExecutionFenceService.FenceFailure failure = fenceFailure.orElseThrow();
      markEffectTerminal(
          batch, effect, "REJECTED", "COMPLETED", "NOT_APPLIED", failure.code(), failure.message());
      return;
    }
    Optional<DurableGameplayCommandExecutionService.DurableGameplayCommandExecutionResult> result =
        durableGameplayCommandExecutionService.execute(effect, command);
    if (result.isEmpty()) {
      // Synchronous text commands have already completed; only their durable ledger row remains.
      markEffectTerminal(batch, effect, "APPLIED", "COMPLETED", "NOT_APPLIED", null, null);
      return;
    }
    DurableGameplayCommandExecutionService.DurableGameplayCommandExecutionResult applied =
        result.orElseThrow();
    if ("PENDING".equals(applied.gameplayResult())) {
      return;
    }
    if (effect.entityDispatched()) {
      // The effect and its command must either both finish or both remain replayable.
      transactionOperations.executeWithoutResult(status -> {
        Instant now = Instant.now();
        tickEffectRepository.finishEntityDispatch(
            effect,
            applied.effectStatus(),
            now,
            applied.failureCode(),
            truncate(applied.failureMessage(), 500));
        finishCommand(
            command,
            applied.commandExecutionOutcome(),
            applied.gameplayResult(),
            now,
            applied.failureCode(),
            applied.failureMessage());
      });
      return;
    }
    markEffectTerminal(
        batch,
        effect,
        applied.effectStatus(),
        applied.commandExecutionOutcome(),
        applied.gameplayResult(),
        applied.failureCode(),
        applied.failureMessage());
  }

  private void markEffectTerminal(
      TickBatch batch,
      TickEffect effect,
      String effectStatus,
      String commandExecutionOutcome,
      String gameplayResult,
      String failureCode,
      String failureMessage) {
    // Only finishEntityDispatch may settle a previously dispatched effect. A missing command,
    // failed fence or changed route supplies no evidence about the participant's outcome.
    if (effect.entityDispatched()) {
      return;
    }
    Instant now = Instant.now();
    effect.setStatus(effectStatus);
    effect.setCompletedAt(now);
    effect.setFailureCode(failureCode);
    effect.setFailureMessage(truncate(failureMessage, 500));
    tickEffectRepository.save(effect);
    if (effect.getCommandId() == null || effect.getCommandId().isBlank()) {
      return;
    }
    gameplayCommandRepository
        .findByTenantIdAndGameInstanceIdAndCommandId(
            batch.getTenantId(), batch.getGameInstanceId(), effect.getCommandId())
        .ifPresent(command ->
            finishCommand(
                command,
                commandExecutionOutcome,
                gameplayResult,
                now,
                failureCode,
                failureMessage));
  }

  private void finishCommand(
      GameplayCommand command,
      String outcome,
      String result,
      Instant now,
      String failureCode,
      String failureMessage) {
    command.setExecutionOutcome(outcome);
    command.setGameplayResult(result);
    command.setCompletedAt(now);
    command.setLastAttemptAt(now);
    command.setFailureCode(failureCode);
    command.setFailureMessage(truncate(failureMessage, 500));
    gameplayCommandRepository.save(command);
  }

  private void markEffectRetryable(TickEffect effect, String failureCode, String failureMessage) {
    effect.setFailureCode(failureCode);
    effect.setFailureMessage(truncate(failureMessage, 500));
    tickEffectRepository.save(effect);
  }

  private void requireNoEntityDispatch(TickBatch batch) {
    if (tickEffectRepository.findByTickBatchId(batch.getTickBatchId()).stream()
        .anyMatch(TickEffect::entityDispatched)) {
      throw new IllegalStateException("Cannot replace a batch with an unresolved Entity dispatch");
    }
  }

  private void updateEffectStatuses(
      String tickBatchId,
      String status,
      Instant completedAt,
      String failureCode,
      String failureMessage) {
    List<TickEffect> effects = tickEffectRepository.findByTickBatchId(tickBatchId);
    if (effects.isEmpty()) {
      return;
    }
    for (TickEffect effect : effects) {
      if (effect.entityDispatched()) {
        throw new IllegalStateException("Cannot overwrite an unresolved Entity dispatch");
      }
      effect.setStatus(status);
      effect.setCompletedAt(completedAt);
      effect.setFailureCode(failureCode);
      effect.setFailureMessage(truncate(failureMessage, 500));
    }
    tickEffectRepository.saveAll(effects);
  }

  private void updateGameplayCommands(
      Long tenantId,
      Long gameInstanceId,
      String regionId,
      Long regionEpoch,
      List<TickQueuedCommandEnvelope> entries,
      String executionOutcome,
      String gameplayResult,
      Instant attemptedAt,
      String failureCode,
      String failureMessage,
      boolean completed) {
    List<GameplayCommand> commands =
        loadCommands(tenantId, gameInstanceId, entries).stream()
            .filter(command ->
                commandMatchesScope(command, tenantId, gameInstanceId, regionId, regionEpoch))
            .toList();
    if (commands.isEmpty()) {
      return;
    }
    Map<String, Integer> entryIndexByCommandId = new HashMap<>();
    Map<String, TickQueuedCommandEnvelope> entriesByCommandId = new HashMap<>();
    for (int index = 0; index < entries.size(); index++) {
      TickQueuedCommandEnvelope entry = entries.get(index);
      if (entry.commandId() != null && !entry.commandId().isBlank()) {
        entryIndexByCommandId.putIfAbsent(entry.commandId(), index);
        entriesByCommandId.putIfAbsent(entry.commandId(), entry);
      }
    }
    for (GameplayCommand command : commands) {
      int fallbackIndex = entryIndexByCommandId.getOrDefault(command.getCommandId(), 0);
      stampQueueSource(
          command, executionOutcome, entriesByCommandId.get(command.getCommandId()), fallbackIndex);
      command.setExecutionOutcome(executionOutcome);
      command.setGameplayResult(gameplayResult);
      command.setLastAttemptAt(attemptedAt);
      command.setFailureCode(failureCode);
      command.setFailureMessage(truncate(failureMessage, 500));
      if (completed) {
        command.setCompletedAt(attemptedAt);
      }
    }
    gameplayCommandRepository.saveAll(commands);
  }

  private List<GameplayCommand> loadCommands(
      Long tenantId, Long gameInstanceId, List<TickQueuedCommandEnvelope> entries) {
    List<String> commandIds =
        entries.stream()
            .map(TickQueuedCommandEnvelope::commandId)
            .filter(commandId -> commandId != null && !commandId.isBlank())
            .distinct()
            .toList();
    if (commandIds.isEmpty()) {
      return List.of();
    }
    return gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
        tenantId, gameInstanceId, commandIds);
  }

  private List<GameplayCommand> loadCommandsForEffects(TickBatch batch, List<TickEffect> effects) {
    List<String> commandIds =
        effects.stream()
            .map(TickEffect::getCommandId)
            .filter(commandId -> commandId != null && !commandId.isBlank())
            .distinct()
            .toList();
    if (commandIds.isEmpty()) {
      return List.of();
    }
    return gameplayCommandRepository
        .findByTenantIdAndGameInstanceIdAndCommandIdIn(
            batch.getTenantId(), batch.getGameInstanceId(), commandIds)
        .stream()
        .filter(command ->
            commandMatchesScope(
                command,
                batch.getTenantId(),
                batch.getGameInstanceId(),
                batch.getRegionId(),
                batch.getRegionEpoch()))
        .toList();
  }

  private boolean commandMatchesScope(
      GameplayCommand command,
      Long tenantId,
      Long gameInstanceId,
      String regionId,
      Long regionEpoch) {
    return java.util.Objects.equals(tenantId, command.getTenantId())
        && java.util.Objects.equals(gameInstanceId, command.getGameInstanceId())
        && (regionId == null || java.util.Objects.equals(regionId, command.getRegionId()))
        && (regionEpoch == null || java.util.Objects.equals(regionEpoch, command.getRegionEpoch()));
  }

  private void stampQueueSource(
      GameplayCommand command,
      String targetExecutionOutcome,
      TickQueuedCommandEnvelope entry,
      int fallbackIndex) {
    command.setQueueSourceKind(queueSourceKind(command, targetExecutionOutcome));
    command.setQueueSourceState(queueSourceState(command, targetExecutionOutcome));
    command.setQueueSourceOrdinal(selectionSourceOrdinal(command, entry, fallbackIndex));
    command.setQueueSourceDueTickId(
        selectionSourceDueTickId(command, entry, targetExecutionOutcome));
    command.setQueueSourceDueAtMs(selectionSourceDueAtMs(command, entry, targetExecutionOutcome));
  }

  private long selectionSourceOrdinal(
      GameplayCommand command, TickQueuedCommandEnvelope entry, int fallbackIndex) {
    if (entry != null
        && entry.sealedQueueSource() != null
        && entry.sealedQueueSource().sourceOrdinal() > 0) {
      return entry.sealedQueueSource().sourceOrdinal();
    }
    if (command != null
        && command.getQueueSourceOrdinal() != null
        && command.getQueueSourceOrdinal() > 0) {
      return command.getQueueSourceOrdinal();
    }
    if (timerOriginSelection(command)
        && command.getOriginSourceOrdinal() != null
        && command.getOriginSourceOrdinal() > 0) {
      return command.getOriginSourceOrdinal();
    }
    if (command != null && command.getEnqueueSeq() != null && command.getEnqueueSeq() > 0) {
      return command.getEnqueueSeq();
    }
    return fallbackIndex + 1;
  }

  private String selectionSourceKind(GameplayCommand command) {
    if (command != null && "RETRY_QUEUED".equals(command.getExecutionOutcome())) {
      return "GAMEPLAY_RETRY";
    }
    if (timerOriginSelection(command)) {
      return "SCHEDULE_TIMER";
    }
    return "GAMEPLAY_COMMAND";
  }

  private String queueSourceKind(GameplayCommand command, String targetExecutionOutcome) {
    if ("RETRY_QUEUED".equals(targetExecutionOutcome)) {
      return "GAMEPLAY_RETRY";
    }
    return selectionSourceKind(command);
  }

  private String selectionSourceState(GameplayCommand command) {
    if (command != null && "RETRY_QUEUED".equals(command.getExecutionOutcome())) {
      return "REDIS_RETRY_CLAIMED";
    }
    if (timerOriginSelection(command)
        && command.getOriginSourceState() != null
        && !command.getOriginSourceState().isBlank()) {
      return command.getOriginSourceState();
    }
    return "REDIS_PENDING_CLAIMED";
  }

  private String queueSourceState(GameplayCommand command, String targetExecutionOutcome) {
    if ("RETRY_QUEUED".equals(targetExecutionOutcome)) {
      return "REDIS_RETRY_QUEUED";
    }
    return selectionSourceState(command);
  }

  private Long selectionSourceDueTickId(
      GameplayCommand command, TickQueuedCommandEnvelope entry, String targetExecutionOutcome) {
    if (entry != null
        && entry.sealedQueueSource() != null
        && entry.sealedQueueSource().sourceDueTickId() != null
        && entry.sealedQueueSource().sourceDueTickId() > 0) {
      return entry.sealedQueueSource().sourceDueTickId();
    }
    if ("RETRY_QUEUED".equals(targetExecutionOutcome)
        && command != null
        && command.getQueueSourceDueTickId() != null
        && command.getQueueSourceDueTickId() > 0) {
      return command.getQueueSourceDueTickId();
    }
    if (timerOriginSelection(command)
        && command.getOriginSourceDueTickId() != null
        && command.getOriginSourceDueTickId() > 0) {
      return command.getOriginSourceDueTickId();
    }
    return command == null ? null : command.getDueTickId();
  }

  private Long selectionSourceDueAtMs(
      GameplayCommand command, TickQueuedCommandEnvelope entry, String targetExecutionOutcome) {
    if (entry != null
        && entry.sealedQueueSource() != null
        && entry.sealedQueueSource().sourceDueAtMs() != null
        && entry.sealedQueueSource().sourceDueAtMs() > 0) {
      return entry.sealedQueueSource().sourceDueAtMs();
    }
    if ("RETRY_QUEUED".equals(targetExecutionOutcome)
        && command != null
        && command.getQueueSourceDueAtMs() != null
        && command.getQueueSourceDueAtMs() > 0) {
      return command.getQueueSourceDueAtMs();
    }
    if (timerOriginSelection(command)
        && command.getOriginSourceDueAtMs() != null
        && command.getOriginSourceDueAtMs() > 0) {
      return command.getOriginSourceDueAtMs();
    }
    return null;
  }

  private boolean timerOriginSelection(GameplayCommand command) {
    return command != null
        && !"RETRY_QUEUED".equals(command.getExecutionOutcome())
        && "SCHEDULE_TIMER".equals(command.getOriginSourceKind());
  }

  private String normalize(String value) {
    return value == null ? "" : value;
  }

  private String truncate(String value, int maxLength) {
    if (value == null || value.length() <= maxLength) {
      return value;
    }
    return value.substring(0, maxLength);
  }
}
