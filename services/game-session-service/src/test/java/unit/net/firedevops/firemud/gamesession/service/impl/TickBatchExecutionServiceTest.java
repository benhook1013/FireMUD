package net.firedevops.firemud.gamesession.service.impl;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.entity.RuntimeRegionStatus;
import net.firedevops.firemud.gamesession.entity.TickBatch;
import net.firedevops.firemud.gamesession.entity.TickEffect;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameplayCommandRepository;
import net.firedevops.firemud.gamesession.repository.RuntimeRegionStatusRepository;
import net.firedevops.firemud.gamesession.repository.TickBatchRepository;
import net.firedevops.firemud.gamesession.repository.TickEffectRepository;
import net.firedevops.firemud.gamesession.service.DurableGameplayCommandExecutionService;
import net.firedevops.firemud.gamesession.service.DurableGameplayCommandExecutionService.DurableGameplayCommandExecutionResult;
import net.firedevops.firemud.gamesession.service.DurableRemoteFollowupExecutionService;
import net.firedevops.firemud.gamesession.service.RemoteFollowupDrainService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

class TickBatchExecutionServiceTest {
  private SimpleMeterRegistry meterRegistry;
  private RedisTemplate<String, Object> redisTemplate;
  private ListOperations<String, Object> listOps;
  private GameplayCommandRepository gameplayCommandRepository;
  private TickBatchRepository tickBatchRepository;
  private TickEffectRepository tickEffectRepository;
  private RuntimeRegionStatusRepository runtimeRegionStatusRepository;
  private RemoteFollowupDrainService remoteFollowupDrainService;
  private DurableGameplayCommandExecutionService durableGameplayCommandExecutionService;
  private DurableRemoteFollowupExecutionService durableRemoteFollowupExecutionService;
  private GameplayCommandExecutionFenceService gameplayCommandExecutionFenceService;
  private TickBatchExecutionService service;
  private TickQueueControlService tickQueueControlService;
  private TickQueueControlService.QueueLockLease activeLease;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setup() {
    meterRegistry = new SimpleMeterRegistry();
    redisTemplate = mock(RedisTemplate.class);
    listOps = mock(ListOperations.class);
    when(redisTemplate.opsForList()).thenReturn(listOps);
    when(redisTemplate.execute(any(), any(), any(Object[].class))).thenReturn(1L);
    gameplayCommandRepository = mock(GameplayCommandRepository.class);
    AtomicLong commandIds = new AtomicLong();
    when(gameplayCommandRepository.save(any()))
        .thenAnswer(invocation -> {
          GameplayCommand command = invocation.getArgument(0);
          if (command.getId() == null) {
            command.setId(commandIds.incrementAndGet());
          }
          return command;
        });
    tickBatchRepository = mock(TickBatchRepository.class);
    when(tickBatchRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    tickEffectRepository = mock(TickEffectRepository.class);
    when(tickEffectRepository.findByTickBatchId(any())).thenReturn(List.of());
    when(tickEffectRepository.saveAll(any())).thenAnswer(invocation -> invocation.getArgument(0));
    runtimeRegionStatusRepository = mock(RuntimeRegionStatusRepository.class);
    when(runtimeRegionStatusRepository.commitDrainedBatch(any(), any()))
        .thenAnswer(invocation -> {
          RuntimeRegionStatus expected = invocation.getArgument(0);
          expected.setLastCommittedTickBatchId(invocation.getArgument(1));
          return Optional.of(expected);
        });
    remoteFollowupDrainService = mock(RemoteFollowupDrainService.class);
    durableGameplayCommandExecutionService = mock(DurableGameplayCommandExecutionService.class);
    durableRemoteFollowupExecutionService = mock(DurableRemoteFollowupExecutionService.class);
    gameplayCommandExecutionFenceService = mock(GameplayCommandExecutionFenceService.class);
    when(gameplayCommandExecutionFenceService.validate(any(), any())).thenReturn(Optional.empty());
    activeLease = mock(TickQueueControlService.QueueLockLease.class);
    when(activeLease.key()).thenReturn("gamesession:tick:lock:1:2");
    when(activeLease.token()).thenReturn("lease-token");
    tickQueueControlService = spy(newTickQueueControlService());
    service = newService(new ImmediateTransactionOperations());

    RuntimeRegionStatus currentOwnership = runtimeOwnership(1L, 2L, 1L, "fence-a", false);
    when(runtimeRegionStatusRepository.findByTenantIdAndGameInstanceId(1L, 2L))
        .thenReturn(Optional.of(currentOwnership));
  }

  @Test
  void markBatchDrainedPersistsOwnershipAndGameplayCommandState() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-1");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setExecutorFence("fence-a");
    batch.setCommandCount(1);
    TickQueuedCommandEnvelope entry = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    GameplayCommand command = gameplayCommand("cmd-1");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-1")))
        .thenReturn(List.of(command));

    service.markBatchDrained(batch, List.of(entry));

    assertEquals("DRAINED", batch.getStatus());
    assertEquals("DRAINED", command.getExecutionOutcome());
    assertEquals("PENDING", command.getGameplayResult());
    assertEquals("GAMEPLAY_COMMAND", command.getQueueSourceKind());
    assertEquals("REDIS_PENDING_CLAIMED", command.getQueueSourceState());
    assertEquals(1L, command.getQueueSourceOrdinal());
  }

  @Test
  void markBatchDrainedPreservesTimerSourceTupleOnGameplayCommand() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-1");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setExecutorFence("fence-a");
    batch.setCommandCount(1);
    TickQueuedCommandEnvelope entry = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    GameplayCommand command = gameplayCommand("cmd-1");
    command.setDueTickId(14L);
    command.setOriginSourceKind("SCHEDULE_TIMER");
    command.setOriginSourceState("SCHEDULE_DUE_CLAIMED");
    command.setOriginSourceOrdinal(5000L);
    command.setOriginSourceDueAtMs(9000L);
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-1")))
        .thenReturn(List.of(command));

    service.markBatchDrained(batch, List.of(entry));

    assertEquals("DRAINED", command.getExecutionOutcome());
    assertEquals("SCHEDULE_TIMER", command.getQueueSourceKind());
    assertEquals("SCHEDULE_DUE_CLAIMED", command.getQueueSourceState());
    assertEquals(5000L, command.getQueueSourceOrdinal());
    assertEquals(14L, command.getQueueSourceDueTickId());
    assertEquals(9000L, command.getQueueSourceDueAtMs());
  }

  @Test
  void markBatchDrainedKeepsAllDurableWritesInsideTransactionBoundary() {
    List<String> events = new ArrayList<>();
    service =
        newService(
            new TransactionOperations() {
              @Override
              public <T> T execute(TransactionCallback<T> action) {
                events.add("transaction-begin");
                T result = action.doInTransaction(new SimpleTransactionStatus());
                events.add("transaction-commit");
                return result;
              }
            });
    TickBatch batch = drainedBatch("tb-atomic", "fence-a");
    TickEffect effect = drainedEffect("tb-atomic", "cmd-atomic");
    GameplayCommand command = gameplayCommand("cmd-atomic");
    TickQueuedCommandEnvelope entry = new TickQueuedCommandEnvelope(false, "cmd-atomic", "look");
    when(tickEffectRepository.findByTickBatchId("tb-atomic")).thenReturn(List.of(effect));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-atomic")))
        .thenReturn(List.of(command));
    doAnswer(
            invocation -> {
              events.add("batch");
              return invocation.getArgument(0);
            })
        .when(tickBatchRepository)
        .save(any());
    doAnswer(
            invocation -> {
              events.add("effects");
              return invocation.getArgument(0);
            })
        .when(tickEffectRepository)
        .saveAll(any());
    doAnswer(
            invocation -> {
              events.add("commands");
              return invocation.getArgument(0);
            })
        .when(gameplayCommandRepository)
        .saveAll(any());
    doAnswer(
            invocation -> {
              events.add("ownership-cas");
              RuntimeRegionStatus expected = invocation.getArgument(0);
              expected.setLastCommittedTickBatchId(invocation.getArgument(1));
              return Optional.of(expected);
            })
        .when(runtimeRegionStatusRepository)
        .commitDrainedBatch(any(), any());

    service.markBatchDrained(batch, List.of(entry));

    assertEquals(
        List.of(
            "transaction-begin",
            "batch",
            "effects",
            "commands",
            "ownership-cas",
            "transaction-commit"),
        events);
  }

  @Test
  void markBatchDrainedStopsBeforeEffectWriteFailureAndOwnershipCas() {
    TickBatch batch = drainedBatch("tb-effect-failure", "fence-a");
    TickEffect effect = drainedEffect("tb-effect-failure", "cmd-effect-failure");
    when(tickEffectRepository.findByTickBatchId("tb-effect-failure")).thenReturn(List.of(effect));
    org.mockito.Mockito.doThrow(new IllegalStateException("effect write failed"))
        .when(tickEffectRepository)
        .saveAll(any());

    assertThrows(IllegalStateException.class, () -> service.markBatchDrained(batch, List.of()));

    verify(runtimeRegionStatusRepository, never()).commitDrainedBatch(any(), any());
  }

  @Test
  void markBatchDrainedRestoresCallerStateWhenTransactionFails() {
    TickBatch batch = drainedBatch("tb-state-restore", "fence-a");
    batch.setStatus("STAGED");
    Instant originalCompletedAt = Instant.parse("2026-04-19T00:00:00Z");
    batch.setCompletedAt(originalCompletedAt);
    batch.setFailureCode("ORIGINAL_FAILURE");
    batch.setFailureMessage("original failure");
    TickEffect effect = drainedEffect("tb-state-restore", "cmd-state-restore");
    when(tickEffectRepository.findByTickBatchId("tb-state-restore")).thenReturn(List.of(effect));
    doThrow(new IllegalStateException("effect write failed"))
        .when(tickEffectRepository)
        .saveAll(any());

    assertThrows(IllegalStateException.class, () -> service.markBatchDrained(batch, List.of()));

    assertEquals("STAGED", batch.getStatus());
    assertEquals(originalCompletedAt, batch.getCompletedAt());
    assertEquals("ORIGINAL_FAILURE", batch.getFailureCode());
    assertEquals("original failure", batch.getFailureMessage());
  }

  @Test
  void markBatchDrainedStopsBeforeLaterWritesWhenBatchWriteFails() {
    TickBatch batch = drainedBatch("tb-batch-failure", "fence-a");
    org.mockito.Mockito.doThrow(new IllegalStateException("batch write failed"))
        .when(tickBatchRepository)
        .save(any());

    assertThrows(IllegalStateException.class, () -> service.markBatchDrained(batch, List.of()));

    verify(tickEffectRepository, never()).saveAll(any());
    verify(gameplayCommandRepository, never()).saveAll(any());
    verify(runtimeRegionStatusRepository, never()).commitDrainedBatch(any(), any());
  }

  @Test
  void markBatchDrainedStopsBeforeCommandWriteFailureAndOwnershipCas() {
    TickBatch batch = drainedBatch("tb-command-failure", "fence-a");
    GameplayCommand command = gameplayCommand("cmd-command-failure");
    TickQueuedCommandEnvelope entry =
        new TickQueuedCommandEnvelope(false, "cmd-command-failure", "look");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-command-failure")))
        .thenReturn(List.of(command));
    org.mockito.Mockito.doThrow(new IllegalStateException("command write failed"))
        .when(gameplayCommandRepository)
        .saveAll(any());

    assertThrows(
        IllegalStateException.class, () -> service.markBatchDrained(batch, List.of(entry)));

    verify(runtimeRegionStatusRepository, never()).commitDrainedBatch(any(), any());
  }

  @Test
  void markBatchDrainedPropagatesOwnershipCasFailureAfterDurableWrites() {
    TickBatch batch = drainedBatch("tb-ownership-failure", "fence-a");
    org.mockito.Mockito.doThrow(new IllegalStateException("ownership CAS failed"))
        .when(runtimeRegionStatusRepository)
        .commitDrainedBatch(any(), any());

    assertThrows(IllegalStateException.class, () -> service.markBatchDrained(batch, List.of()));

    verify(tickBatchRepository).save(batch);
  }

  @Test
  void markBatchDrainedFailsClosedWhenPauseWinsBeforeOwnershipCas() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-stale-drain");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setExecutorFence("fence-a");
    batch.setCommandCount(0);
    org.mockito.Mockito.doReturn(Optional.empty())
        .when(runtimeRegionStatusRepository)
        .commitDrainedBatch(any(), any());

    org.junit.jupiter.api.Assertions.assertThrows(
        TickQueueControlService.StaleOwnershipException.class,
        () -> service.markBatchDrained(batch, List.of()));
  }

  @Test
  void markBatchManifestMismatchMarksRetryAndIncrementsMetric() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-1");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setSelectedWorkManifestDigest("expected");
    TickQueuedCommandEnvelope entry =
        new TickQueuedCommandEnvelope(
            false,
            "cmd-1",
            "look",
            new TickQueuedCommandEnvelope.SealedQueueSource(
                "SCHEDULE_TIMER", "SCHEDULE_DUE_CLAIMED", 5000L, 14L, 9000L));
    GameplayCommand command = gameplayCommand("cmd-1");
    command.setSourceType("AUTOMATION");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-1")))
        .thenReturn(List.of(command));

    service.markBatchManifestMismatch(batch, List.of(entry), "actual");

    assertEquals("ABANDONED", batch.getStatus());
    assertEquals("MANIFEST_MISMATCH", batch.getFailureCode());
    assertEquals("RETRY_QUEUED", command.getExecutionOutcome());
    assertEquals("GAMEPLAY_RETRY", command.getQueueSourceKind());
    assertEquals("REDIS_RETRY_QUEUED", command.getQueueSourceState());
    assertEquals(5000L, command.getQueueSourceOrdinal());
    assertEquals(14L, command.getQueueSourceDueTickId());
    assertEquals(9000L, command.getQueueSourceDueAtMs());
    assertEquals(1.0, meterRegistry.get("tick_manifest_mismatch_total").counter().count());
  }

  @Test
  void markBatchIncompatibleReplayAbandonsBatchAndIncrementsOneMetric() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-incompatible");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);

    List<TickQueuedCommandEnvelope> sealedEntries =
        List.of(
            new TickQueuedCommandEnvelope(false, "cmd-incompatible-one", "look"),
            new TickQueuedCommandEnvelope(false, "cmd-incompatible-two", "wave"));
    GameplayCommand first = gameplayCommand("cmd-incompatible-one");
    GameplayCommand second = gameplayCommand("cmd-incompatible-two");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-incompatible-one", "cmd-incompatible-two")))
        .thenReturn(List.of(first, second));

    service.markBatchIncompatibleReplay(
        batch, sealedEntries, "sealed replay evidence is incompatible");

    assertEquals("ABANDONED", batch.getStatus());
    assertEquals("INCOMPATIBLE_SEALED_REPLAY", batch.getFailureCode());
    assertEquals("RETRY_QUEUED", first.getExecutionOutcome());
    assertEquals("RETRY_QUEUED", second.getExecutionOutcome());
    assertEquals(1.0, meterRegistry.get("tick_incompatible_sealed_replay_total").counter().count());
  }

  @Test
  void executeDurableEffectsRequiresLeaseBeforeScanningDrainedBatches() {
    NullPointerException exception =
        assertThrows(NullPointerException.class, () -> service.executeDurableEffects(1L, 2L, null));

    assertEquals(
        "Active tick lease is required to execute durable effects", exception.getMessage());
    verify(tickBatchRepository, never())
        .findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(1L, 2L, "DRAINED");
  }

  @Test
  void executeDurableEffectsPreservesClaimedDueTupleWhenStaleFenceRequeues() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-stale");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(0L);
    batch.setExecutorFence("fence-old");
    TickEffect effect = new TickEffect();
    effect.setTickBatchId("tb-stale");
    effect.setCommandId("cmd-1");
    GameplayCommand command = gameplayCommand("cmd-1");
    command.setRegionEpoch(0L);
    command.setQueueSourceOrdinal(5000L);
    command.setQueueSourceDueTickId(14L);
    command.setQueueSourceDueAtMs(9000L);
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.lockUnfinishedByTickBatchId("tb-stale")).thenReturn(List.of(effect));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-1")))
        .thenReturn(List.of(command));

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("RETRY_QUEUED", command.getExecutionOutcome());
    assertEquals("GAMEPLAY_RETRY", command.getQueueSourceKind());
    assertEquals("REDIS_RETRY_QUEUED", command.getQueueSourceState());
    assertEquals(5000L, command.getQueueSourceOrdinal());
    assertEquals(14L, command.getQueueSourceDueTickId());
    assertEquals(9000L, command.getQueueSourceDueAtMs());
  }

  @Test
  void failedDropFinalizationKeepsOriginalDispatchUntilReconciledAndAllowsLaterWork() {
    TickBatch batch = drainedBatch("tb-dispatch", "fence-a");
    batch.setExpectedEffectCount(2);
    TickEffect drop = drainedEffect("tb-dispatch", "cmd-drop");
    drop.setStatus(TickEffect.ENTITY_DISPATCHED);
    Instant dispatch = Instant.parse("2026-04-24T00:00:00.123456Z");
    drop.setCompletedAt(dispatch);
    TickEffect other = drainedEffect("tb-dispatch", "cmd-other");
    GameplayCommand command = gameplayCommand("cmd-drop");
    command.setExecutionOutcome("DRAINED");
    GameplayCommand otherCommand = gameplayCommand("cmd-other");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findByTickBatchId("tb-dispatch")).thenReturn(List.of(drop, other));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-dispatch"))
        .thenAnswer(call ->
            List.of(drop, other).stream()
                .filter(row -> row.entityDispatched() || "DRAINED".equals(row.getStatus()))
                .toList());
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(1L, 2L, "cmd-drop"))
        .thenReturn(Optional.of(command));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(1L, 2L, "cmd-other"))
        .thenReturn(Optional.of(otherCommand));
    var applied =
        Optional.of(
            new DurableGameplayCommandExecutionResult("APPLIED", "APPLIED", "APPLIED", null, null));
    var pending =
        Optional.of(
            new DurableGameplayCommandExecutionResult(
                TickEffect.ENTITY_DISPATCHED,
                "DRAINED",
                "PENDING",
                "ENTITY_RECONCILIATION_REQUIRED",
                "Session replaced"));
    when(durableGameplayCommandExecutionService.execute(drop, command))
        .thenReturn(applied)
        .thenReturn(pending)
        .thenReturn(applied);
    when(durableGameplayCommandExecutionService.execute(other, otherCommand)).thenReturn(applied);
    doThrow(new IllegalStateException("Ledger unavailable"))
        .doAnswer(call -> {
          drop.setStatus("APPLIED");
          return null;
        })
        .when(tickEffectRepository)
        .finishEntityDispatch(eq(drop), eq("APPLIED"), any(), any(), any());

    assertThrows(
        IllegalStateException.class, () -> service.executeDurableEffects(1L, 2L, activeLease));
    service.executeDurableEffects(1L, 2L, activeLease);
    assertEquals("DRAINED", batch.getStatus());
    assertEquals("DRAINED", command.getExecutionOutcome());
    assertEquals("PENDING", command.getGameplayResult());
    assertEquals(TickEffect.ENTITY_DISPATCHED, drop.getStatus());
    assertEquals(dispatch, drop.getCompletedAt());
    assertEquals("APPLIED", other.getStatus());
    verify(gameplayCommandRepository, never()).save(command);
    verify(tickEffectRepository, never()).save(drop);

    service.executeDurableEffects(1L, 2L, activeLease);
    assertEquals("APPLIED", batch.getStatus());
    assertEquals("APPLIED", command.getGameplayResult());
    verify(durableGameplayCommandExecutionService).execute(other, otherCommand);
  }

  @Test
  void staleOwnerOnlyRequeuesUndispatchedWorkAndBulkUpdatesCannotReplaceTheAnchor() {
    TickBatch batch = drainedBatch("tb-mixed", "stale");
    TickEffect uncertain = drainedEffect("tb-mixed", "cmd-drop");
    Instant dispatch = Instant.parse("2026-04-24T00:00:00Z");
    uncertain.setStatus(TickEffect.ENTITY_DISPATCHED);
    uncertain.setCompletedAt(dispatch);
    TickEffect other = drainedEffect("tb-mixed", "cmd-retry");
    GameplayCommand retry = gameplayCommand("cmd-retry");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.lockUnfinishedByTickBatchId("tb-mixed"))
        .thenReturn(List.of(uncertain, other));
    when(tickEffectRepository.findByTickBatchId("tb-mixed")).thenReturn(List.of(uncertain, other));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-retry")))
        .thenReturn(List.of(retry));

    service.executeDurableEffects(1L, 2L, activeLease);
    assertEquals("RETRY_QUEUED", retry.getExecutionOutcome());
    assertEquals("ABANDONED", other.getStatus());
    verify(tickEffectRepository).saveAll(List.of(other));
    verify(tickBatchRepository, never()).save(batch);
    assertThrows(
        IllegalStateException.class,
        () -> service.markBatchIncompatibleReplay(batch, List.of(), "unavailable"));
    assertEquals("DRAINED", batch.getStatus());
    assertEquals(TickEffect.ENTITY_DISPATCHED, uncertain.getStatus());
    assertEquals(dispatch, uncertain.getCompletedAt());
  }

  @Test
  void executeDurableEffectsKeepsRemoteRetryEffectNonTerminal() {
    TickBatch batch = drainedBatch("tb-remote-retry", "fence-a");
    batch.setBatchSource("REMOTE_FOLLOWUP_DRAIN");
    TickEffect effect = remoteDrainedEffect("tb-remote-retry", "followup-1");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-remote-retry"))
        .thenAnswer(
            invocation -> "DRAINED".equals(effect.getStatus()) ? List.of(effect) : List.of());
    when(durableRemoteFollowupExecutionService.execute(effect))
        .thenReturn(
            new DurableRemoteFollowupExecutionService.DurableRemoteFollowupExecutionResult(
                "RETRY_QUEUED", "AUTH_UNAVAILABLE", "pointer authority unavailable"));

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("DRAINED", effect.getStatus());
    assertEquals("AUTH_UNAVAILABLE", effect.getFailureCode());
    assertEquals("DRAINED", batch.getStatus());
    verify(tickEffectRepository).save(effect);
    verify(tickBatchRepository, never()).save(batch);
  }

  @Test
  void executeDurableEffectsTerminalizesCommandsWithNoDurableExecutionRoute() {
    TickBatch batch = drainedBatch("tb-no-durable-route", "fence-a");
    TickEffect effect = drainedEffect("tb-no-durable-route", "cmd-look");
    GameplayCommand command = gameplayCommand("cmd-look");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-no-durable-route"))
        .thenAnswer(
            invocation -> "DRAINED".equals(effect.getStatus()) ? List.of(effect) : List.of());
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(1L, 2L, "cmd-look"))
        .thenReturn(Optional.of(command));
    when(durableGameplayCommandExecutionService.execute(effect, command))
        .thenReturn(Optional.empty());

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("APPLIED", effect.getStatus());
    assertEquals("APPLIED", batch.getStatus());
    assertEquals("COMPLETED", command.getExecutionOutcome());
    assertEquals("NOT_APPLIED", command.getGameplayResult());
    assertTrue(effect.getCompletedAt() != null);
    assertTrue(command.getCompletedAt() != null);
    verify(tickEffectRepository).save(effect);
    verify(gameplayCommandRepository).save(command);
  }

  @Test
  void executeDurableEffectsRequeuesAfterMidBatchStaleFenceAndContinuesNextBatch() {
    TickBatch staleBatch = drainedBatch("tb-stale-mid-batch", "fence-a");
    TickBatch subsequentBatch = drainedBatch("tb-subsequent", "fence-a");
    TickEffect appliedEffect = drainedEffect("tb-stale-mid-batch", "cmd-applied");
    TickEffect staleEffect = drainedEffect("tb-stale-mid-batch", "cmd-retry");
    TickEffect subsequentEffect = drainedEffect("tb-subsequent", "cmd-subsequent");
    GameplayCommand appliedCommand = gameplayCommand("cmd-applied");
    GameplayCommand retryCommand = gameplayCommand("cmd-retry");
    retryCommand.setCommandText("north");
    retryCommand.setQueueSourceOrdinal(5000L);
    retryCommand.setQueueSourceDueTickId(14L);
    retryCommand.setQueueSourceDueAtMs(9000L);
    GameplayCommand subsequentCommand = gameplayCommand("cmd-subsequent");
    RuntimeRegionStatus currentOwnership = runtimeOwnership(1L, 2L, 1L, "fence-a", false);
    RuntimeRegionStatus staleOwnership = runtimeOwnership(1L, 2L, 2L, "fence-b", false);

    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(staleBatch, subsequentBatch));
    when(runtimeRegionStatusRepository.findByTenantIdAndGameInstanceId(1L, 2L))
        .thenReturn(
            Optional.of(currentOwnership),
            Optional.of(currentOwnership),
            Optional.of(staleOwnership),
            Optional.of(currentOwnership),
            Optional.of(currentOwnership));
    when(tickEffectRepository.lockUnfinishedByTickBatchId("tb-stale-mid-batch"))
        .thenReturn(List.of(staleEffect));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-stale-mid-batch"))
        .thenAnswer(invocation ->
            List.of(appliedEffect, staleEffect).stream()
                .filter(effect -> "DRAINED".equals(effect.getStatus()))
                .toList());
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-subsequent"))
        .thenAnswer(invocation ->
            List.of(subsequentEffect).stream()
                .filter(effect -> "DRAINED".equals(effect.getStatus()))
                .toList());
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(
            1L, 2L, "cmd-applied"))
        .thenReturn(Optional.of(appliedCommand));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(
            1L, 2L, "cmd-subsequent"))
        .thenReturn(Optional.of(subsequentCommand));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-retry")))
        .thenReturn(List.of(retryCommand));
    when(durableGameplayCommandExecutionService.execute(any(), any()))
        .thenReturn(
            Optional.of(
                new DurableGameplayCommandExecutionService.DurableGameplayCommandExecutionResult(
                    "APPLIED", "COMPLETED", "APPLIED", null, null)));

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("ABANDONED", staleBatch.getStatus());
    assertEquals("STALE_EXECUTOR_FENCE", staleBatch.getFailureCode());
    assertEquals("APPLIED", appliedEffect.getStatus());
    assertEquals("ABANDONED", staleEffect.getStatus());
    assertEquals("STALE_EXECUTOR_FENCE", staleEffect.getFailureCode());
    assertEquals("RETRY_QUEUED", retryCommand.getExecutionOutcome());
    assertEquals("GAMEPLAY_RETRY", retryCommand.getQueueSourceKind());
    assertEquals("REDIS_RETRY_QUEUED", retryCommand.getQueueSourceState());
    assertEquals(5000L, retryCommand.getQueueSourceOrdinal());
    assertEquals(14L, retryCommand.getQueueSourceDueTickId());
    assertEquals(9000L, retryCommand.getQueueSourceDueAtMs());
    assertEquals("APPLIED", subsequentEffect.getStatus());
    assertEquals("APPLIED", subsequentBatch.getStatus());
    verify(listOps).leftPush("gamesession:tick:queue:1:2", "N|cmd-retry|north");
    verify(durableGameplayCommandExecutionService).execute(subsequentEffect, subsequentCommand);
  }

  @Test
  void executeDurableEffectsRejectsCommandWhenExecutionFenceFails() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-current");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setExecutorFence("fence-a");
    TickEffect effect = new TickEffect();
    effect.setTickBatchId("tb-current");
    effect.setCommandId("cmd-1");
    effect.setStatus("DRAINED");
    GameplayCommand command = gameplayCommand("cmd-1");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-current"))
        .thenReturn(List.of(effect), List.of());
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(1L, 2L, "cmd-1"))
        .thenReturn(Optional.of(command));
    when(gameplayCommandExecutionFenceService.validate(batch, command))
        .thenReturn(
            Optional.of(
                new GameplayCommandExecutionFenceService.FenceFailure(
                    "STALE_COMMAND_TIMELINE", "Command belongs to an old runtime timeline")));

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("REJECTED", effect.getStatus());
    assertEquals("STALE_COMMAND_TIMELINE", effect.getFailureCode());
    assertEquals("COMPLETED", command.getExecutionOutcome());
    assertEquals("NOT_APPLIED", command.getGameplayResult());
    assertEquals("STALE_COMMAND_TIMELINE", command.getFailureCode());
    verify(durableGameplayCommandExecutionService, never()).execute(any(), any());
  }

  @Test
  void executeDurableEffectsTerminalizesFinalScriptPinFenceRejectionWithoutGameplayMutation() {
    TickBatch batch = drainedBatch("tb-script-pin-fence", "fence-a");
    TickEffect effect = drainedEffect("tb-script-pin-fence", "cmd-script-pin-fence");
    GameplayCommand command = gameplayCommand("cmd-script-pin-fence");
    command.setSourceType("AUTOMATION");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-script-pin-fence"))
        .thenReturn(List.of(effect), List.of());
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(
            1L, 2L, "cmd-script-pin-fence"))
        .thenReturn(Optional.of(command));
    when(gameplayCommandExecutionFenceService.validate(batch, command))
        .thenReturn(
            Optional.of(
                new GameplayCommandExecutionFenceService.FenceFailure(
                    "STALE_SCRIPT_PIN_EPOCH",
                    "Gameplay command script pin epoch no longer matches the pinned instance epoch")));

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("REJECTED", effect.getStatus());
    assertEquals("STALE_SCRIPT_PIN_EPOCH", effect.getFailureCode());
    assertEquals("COMPLETED", command.getExecutionOutcome());
    assertEquals("NOT_APPLIED", command.getGameplayResult());
    assertEquals("STALE_SCRIPT_PIN_EPOCH", command.getFailureCode());
    verify(durableGameplayCommandExecutionService, never()).execute(any(), any());
  }

  @Test
  void executeDurableEffectsNeverLoadsOrMutatesCommandOutsideBatchScope() {
    TickBatch batch = drainedBatch("tb-cross-scope", "fence-a");
    batch.setExpectedEffectCount(1);
    TickEffect effect = drainedEffect("tb-cross-scope", "cmd-foreign");
    GameplayCommand foreignCommand = gameplayCommand("cmd-foreign");
    foreignCommand.setTenantId(99L);
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findByTickBatchId("tb-cross-scope")).thenReturn(List.of(effect));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-cross-scope"))
        .thenAnswer(
            invocation -> "DRAINED".equals(effect.getStatus()) ? List.of(effect) : List.of());
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandId(
            1L, 2L, "cmd-foreign"))
        .thenReturn(Optional.empty());

    service.executeDurableEffects(1L, 2L, activeLease);

    assertEquals("REJECTED", effect.getStatus());
    assertEquals("COMMAND_NOT_FOUND", effect.getFailureCode());
    assertEquals("STAGED", foreignCommand.getExecutionOutcome());
    verify(gameplayCommandRepository, times(2))
        .findByTenantIdAndGameInstanceIdAndCommandId(1L, 2L, "cmd-foreign");
    verify(gameplayCommandRepository, never()).save(foreignCommand);
    verify(durableGameplayCommandExecutionService, never()).execute(any(), any());
  }

  @Test
  void executeDurableEffectsRejectsPartialEffectSetBeforeExecutingAnything() {
    TickBatch batch = drainedBatch("tb-partial-execution", "fence-a");
    batch.setExpectedEffectCount(2);
    TickEffect effect = remoteDrainedEffect("tb-partial-execution", "followup-1");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findByTickBatchId("tb-partial-execution"))
        .thenReturn(List.of(effect));

    assertThrows(
        IllegalStateException.class, () -> service.executeDurableEffects(1L, 2L, activeLease));

    assertEquals("DRAINED", batch.getStatus());
    verify(durableRemoteFollowupExecutionService, never()).execute(any());
  }

  @Test
  void remoteFailureAbandonsOnlyUnfinishedEffectsAfterLaterFailure() {
    TickBatch batch = drainedBatch("tb-remote-partial", "fence-a");
    batch.setBatchSource("REMOTE_FOLLOWUP_DRAIN");
    batch.setExpectedEffectCount(2);
    TickEffect appliedEffect = remoteDrainedEffect("tb-remote-partial", "followup-1");
    TickEffect remainingEffect = remoteDrainedEffect("tb-remote-partial", "followup-2");
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    when(tickEffectRepository.findByTickBatchId("tb-remote-partial"))
        .thenReturn(List.of(appliedEffect, remainingEffect));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-remote-partial"))
        .thenAnswer(invocation ->
            List.of(appliedEffect, remainingEffect).stream()
                .filter(effect -> "DRAINED".equals(effect.getStatus()))
                .toList());
    when(durableRemoteFollowupExecutionService.execute(appliedEffect))
        .thenReturn(
            new DurableRemoteFollowupExecutionService.DurableRemoteFollowupExecutionResult(
                "APPLIED", null, null));
    doThrow(new IllegalStateException("later remote effect failed"))
        .when(durableRemoteFollowupExecutionService)
        .execute(remainingEffect);

    assertThrows(
        IllegalStateException.class, () -> service.executeDurableEffects(1L, 2L, activeLease));
    service.markRemoteFollowupBatchAbandoned(batch, "REMOTE_FAILURE", "later remote effect failed");

    assertEquals("ABANDONED", batch.getStatus());
    assertEquals("APPLIED", appliedEffect.getStatus());
    assertEquals("ABANDONED", remainingEffect.getStatus());
    verify(remoteFollowupDrainService)
        .releaseClaimedFollowups(
            "tb-remote-partial", "REMOTE_FAILURE", "later remote effect failed");
  }

  @Test
  void markRemoteFollowupBatchAbandonedPreservesTerminalEffects() {
    TickBatch batch = drainedBatch("tb-remote-terminal", "fence-a");
    batch.setBatchSource("REMOTE_FOLLOWUP_DRAIN");
    TickEffect appliedEffect = remoteDrainedEffect("tb-remote-terminal", "followup-1");
    appliedEffect.setStatus("APPLIED");
    TickEffect remainingEffect = remoteDrainedEffect("tb-remote-terminal", "followup-2");
    when(tickEffectRepository.findByTickBatchId("tb-remote-terminal"))
        .thenReturn(List.of(appliedEffect, remainingEffect));

    service.markRemoteFollowupBatchAbandoned(batch, "REMOTE_FAILURE", "remote failed");

    assertEquals("ABANDONED", batch.getStatus());
    assertEquals("APPLIED", appliedEffect.getStatus());
    assertEquals("ABANDONED", remainingEffect.getStatus());
    verify(tickBatchRepository).save(batch);
    verify(remoteFollowupDrainService)
        .releaseClaimedFollowups("tb-remote-terminal", "REMOTE_FAILURE", "remote failed");
  }

  @Test
  void markRemoteFollowupBatchAbandonedRestoresBatchStateWhenTransactionRollsBack() {
    List<String> events = new ArrayList<>();
    service =
        newService(
            new TransactionOperations() {
              @Override
              public <T> T execute(TransactionCallback<T> action) {
                events.add("transaction-begin");
                action.doInTransaction(new SimpleTransactionStatus());
                events.add("transaction-rollback");
                throw new IllegalStateException("transaction rolled back");
              }
            });
    TickBatch batch = drainedBatch("tb-remote-rollback", "fence-a");
    batch.setBatchSource("REMOTE_FOLLOWUP_DRAIN");
    batch.setStatus("STAGED");
    Instant originalCompletedAt = Instant.parse("2026-04-19T00:00:00Z");
    batch.setCompletedAt(originalCompletedAt);
    batch.setFailureCode("ORIGINAL_FAILURE");
    batch.setFailureMessage("original failure");
    TickEffect terminalEffect = remoteDrainedEffect("tb-remote-rollback", "followup-terminal");
    terminalEffect.setStatus("APPLIED");
    TickEffect stagedEffect = remoteDrainedEffect("tb-remote-rollback", "followup-staged");
    stagedEffect.setStatus("STAGED");
    TickEffect drainedEffect = remoteDrainedEffect("tb-remote-rollback", "followup-drained");
    when(tickEffectRepository.findByTickBatchId("tb-remote-rollback"))
        .thenReturn(List.of(terminalEffect, stagedEffect, drainedEffect));
    doAnswer(
            invocation -> {
              events.add("batch");
              return invocation.getArgument(0);
            })
        .when(tickBatchRepository)
        .save(any());
    doAnswer(
            invocation -> {
              events.add("effects");
              assertEquals(List.of(stagedEffect, drainedEffect), invocation.getArgument(0));
              return invocation.getArgument(0);
            })
        .when(tickEffectRepository)
        .saveAll(any());
    doAnswer(
            invocation -> {
              events.add("claims");
              return 2;
            })
        .when(remoteFollowupDrainService)
        .releaseClaimedFollowups("tb-remote-rollback", "REMOTE_FAILURE", "remote failure");

    assertThrows(
        IllegalStateException.class,
        () -> service.markRemoteFollowupBatchAbandoned(batch, "REMOTE_FAILURE", "remote failure"));

    assertEquals("STAGED", batch.getStatus());
    assertEquals(originalCompletedAt, batch.getCompletedAt());
    assertEquals("ORIGINAL_FAILURE", batch.getFailureCode());
    assertEquals("original failure", batch.getFailureMessage());
    assertEquals("APPLIED", terminalEffect.getStatus());
    assertEquals(
        List.of("transaction-begin", "batch", "effects", "claims", "transaction-rollback"), events);
  }

  @Test
  void remoteEffectSaveFailureRollsBackFollowupMutationInsideTransaction() {
    List<String> events = new ArrayList<>();
    service =
        newService(
            new TransactionOperations() {
              @Override
              public <T> T execute(TransactionCallback<T> action) {
                events.add("transaction-begin");
                try {
                  T result = action.doInTransaction(new SimpleTransactionStatus());
                  events.add("transaction-commit");
                  return result;
                } catch (RuntimeException | Error ex) {
                  events.add("transaction-rollback");
                  throw ex;
                }
              }
            });
    TickBatch batch = drainedBatch("tb-remote-effect-failure", "fence-a");
    batch.setBatchSource("REMOTE_FOLLOWUP_DRAIN");
    batch.setExpectedEffectCount(1);
    TickEffect effect = remoteDrainedEffect("tb-remote-effect-failure", "followup-1");
    when(tickEffectRepository.findByTickBatchId("tb-remote-effect-failure"))
        .thenReturn(List.of(effect));
    when(tickEffectRepository.findUnfinishedByTickBatchId("tb-remote-effect-failure"))
        .thenReturn(List.of(effect));
    when(tickBatchRepository.findByTenantIdAndGameInstanceIdAndStatusOrderByCompletedAtAsc(
            1L, 2L, "DRAINED"))
        .thenReturn(List.of(batch));
    doAnswer(
            invocation -> {
              events.add("remote-followup");
              return new DurableRemoteFollowupExecutionService.DurableRemoteFollowupExecutionResult(
                  "APPLIED", null, null);
            })
        .when(durableRemoteFollowupExecutionService)
        .execute(effect);
    doAnswer(
            invocation -> {
              events.add("effect-save");
              throw new IllegalStateException("effect write failed");
            })
        .when(tickEffectRepository)
        .save(any());

    assertThrows(
        IllegalStateException.class, () -> service.executeDurableEffects(1L, 2L, activeLease));

    assertEquals(
        List.of("transaction-begin", "remote-followup", "effect-save", "transaction-rollback"),
        events);
    verify(durableRemoteFollowupExecutionService).execute(effect);
    verify(tickEffectRepository).save(effect);
    verify(tickBatchRepository, never()).save(batch);
  }

  @Test
  void abandonDrainedBatchRequeuesOnlyEffectsThatRemainUnapplied() {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId("tb-partial");
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setStatus("DRAINED");
    TickEffect remaining = new TickEffect();
    remaining.setTickBatchId("tb-partial");
    remaining.setCommandId("cmd-retry");
    remaining.setStatus("DRAINED");
    GameplayCommand retryCommand = gameplayCommand("cmd-retry");
    retryCommand.setCommandText("north");
    when(tickEffectRepository.lockUnfinishedByTickBatchId("tb-partial"))
        .thenReturn(List.of(remaining));
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-retry")))
        .thenReturn(List.of(retryCommand));

    service.markBatchAbandoned(
        batch,
        List.of(
            new TickQueuedCommandEnvelope(false, "cmd-applied", "look"),
            new TickQueuedCommandEnvelope(false, "cmd-retry", "north")),
        "ROLLBACK_REQUEUED",
        "Plugin authority unavailable",
        activeLease);

    verify(tickQueueControlService)
        .requeueCommand(activeLease, 1L, 2L, "cmd-retry", "north", false);
    verify(listOps, never()).leftPush("gamesession:tick:queue:1:2", "N|cmd-applied|look");
    assertEquals("ABANDONED", remaining.getStatus());
    assertEquals("RETRY_QUEUED", retryCommand.getExecutionOutcome());
    assertEquals("GAMEPLAY_RETRY", retryCommand.getQueueSourceKind());
  }

  @Test
  void restorePendingProjectionRequeuesRedisOnlyEntriesAndRestoresSealedPendingList() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    TickQueuedCommandEnvelope redisOnly = new TickQueuedCommandEnvelope(false, "cmd-2", "wave");
    GameplayCommand command = gameplayCommand("cmd-2");
    command.setSourceType("AUTOMATION");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-2")))
        .thenReturn(List.of(command));

    service.preparePendingProjectionReconciliation(
        1L, 2L, List.of(sealed, redisOnly), List.of(sealed));
    service.restorePendingProjection(
        activeLease, 1L, 2L, List.of(sealed, redisOnly), List.of(sealed));

    ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
    ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);
    verify(redisTemplate).execute(any(), keys.capture(), arguments.capture());
    assertEquals(
        List.of(
            "gamesession:tick:pending:1:2",
            "gamesession:tick:queue:1:2",
            "gamesession:tick:command-index:1:2",
            "gamesession:tick:lock:1:2"),
        keys.getValue());
    assertEquals("lease-token", arguments.getValue()[0]);
    verify(redisTemplate, never()).delete(anyString());
    verify(listOps, never()).rightPush(anyString(), any());
    verify(listOps, never()).leftPush(anyString(), any());
    assertEquals("RETRY_QUEUED", command.getExecutionOutcome());
    assertEquals("GAMEPLAY_RETRY", command.getQueueSourceKind());
    assertTrue(
        meterRegistry
                .get("tick_requeued_action_total")
                .tag("source", "automation")
                .counter()
                .count()
            > 0.0);
  }

  @Test
  void restorePendingProjectionCompletesAfterPostCommitRequeueBookkeepingFailure() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    TickQueuedCommandEnvelope redisOnly = new TickQueuedCommandEnvelope(false, "cmd-2", "wave");
    doThrow(new IllegalStateException("command read failed"))
        .when(gameplayCommandRepository)
        .findByTenantIdAndGameInstanceIdAndCommandIdIn(1L, 2L, List.of("cmd-2"));

    assertDoesNotThrow(() ->
        service.restorePendingProjection(
            activeLease, 1L, 2L, List.of(sealed, redisOnly), List.of(sealed)));

    verify(redisTemplate).execute(any(), any(), any(Object[].class));
    assertEquals(
        1.0,
        meterRegistry.get("tick_pending_replay_restore_failures_total").counter().count(),
        0.001);
    assertEquals(
        1.0,
        meterRegistry.get("tick_pending_replay_restore_consecutive_failures").gauge().value(),
        0.001);
  }

  @Test
  void preparePendingProjectionReconciliationPersistsRedisOnlyRetryBeforeRedisMutation() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    TickQueuedCommandEnvelope redisOnly = new TickQueuedCommandEnvelope(false, "cmd-2", "wave");
    GameplayCommand command = gameplayCommand("cmd-2");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-2")))
        .thenReturn(List.of(command));

    service.preparePendingProjectionReconciliation(
        1L, 2L, List.of(sealed, redisOnly), List.of(sealed));

    assertEquals("RETRY_QUEUED", command.getExecutionOutcome());
    assertEquals("GAMEPLAY_RETRY", command.getQueueSourceKind());
    verify(gameplayCommandRepository).saveAll(any());
    verify(redisTemplate, never()).execute(any(), any(), any(Object[].class));
  }

  @Test
  void preparePendingProjectionReconciliationLeavesRedisUntouchedWhenDurableUpdateFails() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    TickQueuedCommandEnvelope redisOnly = new TickQueuedCommandEnvelope(false, "cmd-2", "wave");
    GameplayCommand command = gameplayCommand("cmd-2");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-2")))
        .thenReturn(List.of(command));
    doThrow(new IllegalStateException("database unavailable"))
        .when(gameplayCommandRepository)
        .saveAll(any());

    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () ->
                service.preparePendingProjectionReconciliation(
                    1L, 2L, List.of(sealed, redisOnly), List.of(sealed)));

    assertEquals("database unavailable", exception.getMessage());
    verify(redisTemplate, never()).execute(any(), any(), any(Object[].class));
  }

  @Test
  void restorePendingProjectionBoundsRequeueMetricSourceLabels() {
    List<TickQueuedCommandEnvelope> pendingEntries =
        List.of(
            new TickQueuedCommandEnvelope(false, "cmd-player", "look"),
            new TickQueuedCommandEnvelope(false, "cmd-automation", "look"),
            new TickQueuedCommandEnvelope(false, "cmd-remote", "look"),
            new TickQueuedCommandEnvelope(false, "cmd-unrecognized", "look"));
    GameplayCommand player = gameplayCommand("cmd-player");
    player.setSourceType("PLAYER");
    GameplayCommand automation = gameplayCommand("cmd-automation");
    automation.setSourceType("AUTOMATION");
    GameplayCommand remoteFollowup = gameplayCommand("cmd-remote");
    remoteFollowup.setSourceType("REMOTE_FOLLOWUP");
    GameplayCommand unrecognized = gameplayCommand("cmd-unrecognized");
    unrecognized.setSourceType("caller-controlled-source");
    when(gameplayCommandRepository.findByTenantIdAndGameInstanceIdAndCommandIdIn(
            1L, 2L, List.of("cmd-player", "cmd-automation", "cmd-remote", "cmd-unrecognized")))
        .thenReturn(List.of(player, automation, remoteFollowup, unrecognized));

    service.restorePendingProjection(activeLease, 1L, 2L, pendingEntries, List.of());

    assertEquals(
        1.0,
        meterRegistry.get("tick_requeued_action_total").tag("source", "player").counter().count(),
        0.001);
    assertEquals(
        1.0,
        meterRegistry
            .get("tick_requeued_action_total")
            .tag("source", "automation")
            .counter()
            .count(),
        0.001);
    assertEquals(
        1.0,
        meterRegistry
            .get("tick_requeued_action_total")
            .tag("source", "remote_followup")
            .counter()
            .count(),
        0.001);
    assertEquals(
        1.0,
        meterRegistry.get("tick_requeued_action_total").tag("source", "unknown").counter().count(),
        0.001);
    assertTrue(
        meterRegistry.getMeters().stream()
            .filter(meter -> "tick_requeued_action_total".equals(meter.getId().getName()))
            .allMatch(meter ->
                java.util.Set.of("player", "automation", "remote_followup", "unknown")
                    .contains(meter.getId().getTag("source"))));
  }

  @Test
  void restorePendingProjectionRejectsSentinelBeforeAnyRedisWrite() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "-", "look");

    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () ->
                service.restorePendingProjection(activeLease, 1L, 2L, List.of(), List.of(sealed)));

    assertTrue(exception.getMessage().contains("durable command id"));
    verify(redisTemplate, never()).delete(anyString());
    verify(listOps, never()).leftPush(any(), any());
    verify(listOps, never()).rightPush(any(), any());
  }

  @Test
  void restorePendingProjectionRejectsUnsafeMixedListBeforeAnyRedisWrite() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    TickQueuedCommandEnvelope unsafe = new TickQueuedCommandEnvelope(false, "cmd|unsafe", "wave");

    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () ->
                service.restorePendingProjection(
                    activeLease, 1L, 2L, List.of(sealed, unsafe), List.of(sealed)));

    assertTrue(exception.getMessage().contains("unsafe command id"));
    verify(redisTemplate, never()).delete(anyString());
    verify(listOps, never()).leftPush(any(), any());
    verify(listOps, never()).rightPush(any(), any());
  }

  @Test
  void restorePendingProjectionMarksLeaseLostWhenRestoreScriptReturnsNegativeOne() {
    when(redisTemplate.execute(any(), any(), any(Object[].class))).thenReturn(-1L);

    TickQueueControlService.QueueUnavailableException exception =
        assertThrows(
            TickQueueControlService.QueueUnavailableException.class,
            () -> service.restorePendingProjection(activeLease, 1L, 2L, List.of(), List.of()));

    assertTrue(exception.getMessage().contains("Lost tick lock"));
    verify(activeLease).markLost();
    assertEquals(
        1.0,
        meterRegistry.get("tick_pending_replay_restore_failures_total").counter().count(),
        0.001);
    assertEquals(
        1.0,
        meterRegistry.get("tick_pending_replay_restore_consecutive_failures").gauge().value(),
        0.001);
  }

  @Test
  void restorePendingProjectionFailsClosedForNonCommitResultsAndClearsSignalAfterSuccess() {
    when(redisTemplate.execute(any(), any(), any(Object[].class))).thenReturn(0L, 0L, 0L, 1L);

    for (int attempt = 0; attempt < 3; attempt++) {
      assertThrows(
          IllegalStateException.class,
          () -> service.restorePendingProjection(activeLease, 1L, 2L, List.of(), List.of()));
    }

    assertEquals(
        3.0,
        meterRegistry.get("tick_pending_replay_restore_failures_total").counter().count(),
        0.001);
    assertEquals(
        1.0, meterRegistry.get("tick_pending_replay_restore_alert_total").counter().count(), 0.001);
    assertEquals(
        3.0,
        meterRegistry.get("tick_pending_replay_restore_consecutive_failures").gauge().value(),
        0.001);
    assertEquals(
        3.0,
        meterRegistry.get("tick_pending_replay_restore_alert_threshold_failures").gauge().value(),
        0.001);

    service.restorePendingProjection(activeLease, 1L, 2L, List.of(), List.of());

    assertEquals(
        0.0,
        meterRegistry.get("tick_pending_replay_restore_consecutive_failures").gauge().value(),
        0.001);
  }

  @Test
  void restorePendingProjectionLeavesRedisUntouchedWhenAtomicReconciliationFails() {
    TickQueuedCommandEnvelope sealed = new TickQueuedCommandEnvelope(false, "cmd-1", "look");
    TickQueuedCommandEnvelope redisOnly = new TickQueuedCommandEnvelope(false, "cmd-2", "wave");
    when(redisTemplate.execute(any(), any(), any(Object[].class)))
        .thenThrow(new IllegalStateException("Redis unavailable"));

    IllegalStateException exception =
        assertThrows(
            IllegalStateException.class,
            () ->
                service.restorePendingProjection(
                    activeLease, 1L, 2L, List.of(sealed, redisOnly), List.of(sealed)));

    assertEquals("Redis unavailable", exception.getMessage());
    verify(listOps, never()).leftPush(anyString(), any());
    verify(listOps, never()).rightPush(anyString(), any());
  }

  private static GameplayCommand gameplayCommand(String commandId) {
    GameplayCommand command = new GameplayCommand();
    command.setCommandId(commandId);
    command.setTenantId(1L);
    command.setGameInstanceId(2L);
    command.setRegionId("2");
    command.setRegionEpoch(1L);
    command.setCommandText("look");
    command.setSanitizedCommandText("look");
    command.setAttemptCount(1);
    command.setExecutionOutcome("STAGED");
    command.setGameplayResult("PENDING");
    return command;
  }

  private TickBatchExecutionService newService(TransactionOperations transactionOperations) {
    return new TickBatchExecutionService(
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
        transactionOperations);
  }

  private TickQueueControlService newTickQueueControlService() {
    return new TickQueueControlService(
        redisTemplate,
        mock(StringRedisTemplate.class),
        mock(GameInstanceRepository.class),
        gameplayCommandRepository,
        runtimeRegionStatusRepository,
        new RuntimeIdentity(
            "game-session-service",
            "test-instance",
            "test-host",
            Instant.parse("2026-04-19T00:00:00Z"),
            null,
            null,
            null),
        mock(net.firedevops.firemud.gamesession.service.SessionAuthenticationService.class),
        mock(java.util.concurrent.ScheduledExecutorService.class));
  }

  private static TickBatch drainedBatch(String tickBatchId, String executorFence) {
    TickBatch batch = new TickBatch();
    batch.setTickBatchId(tickBatchId);
    batch.setTenantId(1L);
    batch.setGameInstanceId(2L);
    batch.setRegionId("2");
    batch.setRegionEpoch(1L);
    batch.setExecutorFence(executorFence);
    batch.setStatus("DRAINED");
    return batch;
  }

  private static TickEffect drainedEffect(String tickBatchId, String commandId) {
    TickEffect effect = new TickEffect();
    effect.setTickBatchId(tickBatchId);
    effect.setCommandId(commandId);
    effect.setStatus("DRAINED");
    return effect;
  }

  private static TickEffect remoteDrainedEffect(String tickBatchId, String followupId) {
    TickEffect effect = new TickEffect();
    effect.setTickBatchId(tickBatchId);
    effect.setEffectKey(followupId);
    effect.setEffectType("REMOTE_FOLLOWUP");
    effect.setStatus("DRAINED");
    return effect;
  }

  private static RuntimeRegionStatus runtimeOwnership(
      long tenantId, long gameInstanceId, long regionEpoch, String executorFence, boolean paused) {
    RuntimeRegionStatus status = new RuntimeRegionStatus();
    status.setTenantId(tenantId);
    status.setGameInstanceId(gameInstanceId);
    status.setRegionId(Long.toString(gameInstanceId));
    status.setRegionEpoch(regionEpoch);
    status.setExecutorFence(executorFence);
    status.setOwnerService("game-session-service");
    status.setOwnerInstanceId("test-instance");
    status.setPaused(paused);
    status.setUpdatedAt(Instant.parse("2026-04-19T00:00:00Z"));
    return status;
  }
}
