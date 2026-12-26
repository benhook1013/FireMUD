package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Deadline;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAccountIndexMember;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIssuerIndexObligation;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.postgresql.jdbc.PgConnection;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Native component composition: actual GS SQL/candidate/account-member/issuer/region/final owners.
 * Account lease, signer/JWKS, physical Account OPEN, World/Entity RPC response DTOs, incarnation,
 * launch and empty legacy cohort are controlled fixtures. Real mTLS clients mint private Entity
 * references; real region owners mint grants and ACKs. This does not exercise Account callbacks,
 * INITIAL protected observation, the full coordinator, external source custody or activation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTest
    extends CanonicalGameplayOriginalNewFinalAdmissionOwnerIntegrationTestSupport {
  @Container
  static final GenericContainer<?> REDIS =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @Override
  GenericContainer<?> redisContainer() {
    return REDIS;
  }

  @Test
  void emptyOwnerReplacementPreservesAcknowledgementAndRefusesRewritingBridgeForNewGrant()
      throws Exception {
    regionBinding =
        CanonicalGameplayRegionOwnerCompositionFixture.installExistingOriginalCandidate(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            fixture.transitionId(),
            sources.request,
            sources.resolver,
            sources.entity);
    var original = regionBinding.installation();
    var before = inventory.readSnapshot();
    var transfers = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(),
            CLOCK,
            transfers,
            capacityOwner(),
            new CanonicalGameplayControlledRegionTransferObservationFixture()
                .receiver(transfers, tags));
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            scope -> original.incarnation,
            sources.resolver,
            new net.firedevops.firemud.common.runtime.RuntimeIdentity(
                "game-session-service",
                "explicit-bridge-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-image"),
            java.time.Duration.ofSeconds(30),
            CLOCK);
    var acknowledgedBridge = regionBinding.acknowledgement().obligation();
    byte[] sessionBindingKey =
        ascii(
            CanonicalGameplayRegionRedisKeys.sessionBinding(
                original.status.tenantId(),
                original.status.gameInstanceId(),
                original.status.regionId(),
                acknowledgedBridge.runtimeEntityId()));
    byte[] sessionBindingBefore = admin.dump(sessionBindingKey);
    assertThat(sessionBindingBefore).isNotNull();
    assertThat(admin.pexpiretime(sessionBindingKey)).isEqualTo(-1L);
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThat(admin.get(ascii(original.grant.key()))).isNull();
    var installed =
        successor.installForTransition(
            null, fixture.transitionId(), sources.request, transfer, deadline());
    assertThat(
            fixture.dsl().fetchCount(org.jooq.impl.DSL.table("game_session_region_owner_transfer")))
        .isZero();
    assertThat(installed.status.executorFence()).isGreaterThan(original.status.executorFence());
    assertThat(admin.dump(sessionBindingKey)).containsExactly(sessionBindingBefore);
    assertThat(admin.pexpiretime(sessionBindingKey)).isEqualTo(-1L);
    assertThatThrownBy(() ->
            new CanonicalGameplayRegionBindingBridgeOwner(successor, sources.entity)
                .bridge(installed))
        .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage(
            "A completed region bridge acknowledgement cannot be rewritten for a new grant");
    assertThat(inventory.readSnapshot()).isEqualTo(before);
    assertThat(admin.dump(sessionBindingKey)).containsExactly(sessionBindingBefore);
    assertThat(admin.pexpiretime(sessionBindingKey)).isEqualTo(-1L);
  }

  @Test
  void regionCustodyReplacesALapsedGrantOnlyThroughTheExplicitTransfer() throws Exception {
    regionBinding =
        CanonicalGameplayRegionOwnerCompositionFixture.installExistingOriginalCandidate(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            fixture.transitionId(),
            sources.request,
            sources.resolver,
            sources.entity);
    var original = regionBinding.installation();
    var identity = decision.candidate();
    var region = OrdinaryGameplayRegionCustody.Region.of(identity);
    var transfers = new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(),
            CLOCK,
            transfers,
            capacityOwner(),
            new CanonicalGameplayControlledRegionTransferObservationFixture()
                .receiver(transfers, tags));
    var owner =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            scope -> original.incarnation,
            sources.resolver,
            new RuntimeIdentity(
                "game-session-service",
                "custody-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-image"),
            Duration.ofSeconds(30),
            CLOCK);
    byte[] leaseKey = ascii(original.grant.key());
    try (var held = new OrdinaryGameplayRegionCustody(owner, null, CLOCK);
        var transferring = new OrdinaryGameplayRegionCustody(owner, transfer, CLOCK)) {
      // Another process still holds the live grant, so neither composition may take the region.
      byte[] liveGrant = admin.get(leaseKey);
      assertThatThrownBy(() ->
              transferring.install(identity, fixture.transitionId(), sources.request, deadline()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(admin.get(leaseKey)).containsExactly(liveGrant);

      admin.pexpire(leaseKey, 0);
      assertThatThrownBy(
              () -> held.install(identity, fixture.transitionId(), sources.request, deadline()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED);
      assertThat(held.serving(region)).isEmpty();
      assertThat(admin.get(leaseKey)).isNull();

      var batches = new CanonicalMovementBatchRepository(fixture.dsl());
      var previousFence = original.status.executorFence();
      for (int lapse = 0; lapse < 2; lapse++) {
        var installed =
            transferring.install(identity, fixture.transitionId(), sources.request, deadline());
        assertThat(transferring.serving(region)).containsSame(installed);
        assertThat(installed.status.executorFence()).isGreaterThan(previousFence);
        previousFence = installed.status.executorFence();
        admin.pexpire(leaseKey, 5_000);
        owner.renewRegionGrant(installed);
        assertThat(admin.pttl(leaseKey)).isGreaterThan(20_000L);
        installed
            .observeMovementLedger(
                batches,
                CanonicalGameplayRegionExecutionCurrentness.Phase.READ,
                OperationDeadline.start(CLOCK, deadline()))
            .requireClear();
        admin.pexpire(leaseKey, 0);
      }
    }
  }

  @Test
  void compatibilityInstallationCannotReplaceAnExpiredOwnerWithoutFrozenTransfer() {
    repairAccountMember();
    bridge(false);
    var original = regionBinding.installation();
    // A caller holding the actual live private grant remains a supported compatibility case.
    assertThat(
            regionBinding
                .owner()
                .installForTransition(original, fixture.transitionId(), sources.request)
                .grant)
        .isSameAs(original.grant);
    var statuses = new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl());
    var before = statuses.find(original.source).orElseThrow();
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThat(admin.get(ascii(original.grant.key()))).isNull();
    String rows = sqlImage();
    assertThatThrownBy(() ->
            regionBinding.owner().installForTransition(fixture.transitionId(), sources.request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED);
    assertThat(statuses.find(original.source)).contains(before);
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(admin.get(ascii(original.grant.key()))).isNull();
  }

  @Test
  void finalSourceAcceptsMemberRepairAsTheLatestInventoryMutation() {
    regionBinding =
        CanonicalGameplayRegionOwnerCompositionFixture.installExistingOriginalCandidate(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            fixture.transitionId(),
            sources.request,
            sources.resolver,
            sources.entity);
    repairAccountMember();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    assertThat(source.candidate().transition().transitionId()).isEqualTo(fixture.transitionId());
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT completed_inventory_revision FROM"
                        + " game_session_canonical_account_member_repair_operation WHERE"
                        + " transition_id = ?",
                    fixture.transitionId())
                .get(0, java.math.BigDecimal.class)
                .toBigIntegerExact())
        .isEqualTo(inventory.readSnapshot().inventoryRevision());
  }

  @Test
  void committedSelectorReturningAfterOperationDeadlineCannotStartAccountConfirmation()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var readback =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      assertThat(inventory.commitOriginalNewFinalAdmission(readback).status())
          .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
    }
    var accountClient = mock(AccountGameplayAdmissionLeaseClient.class);
    var accountOwner = mock(CanonicalGameplayAccountInitialBarrierRedisOwner.class);
    when(accountOwner.verifyCurrentOpenForTarget(
            eq(accountOpen.accountId()),
            eq(accountOpen.tenantId()),
            eq(accountOpen.playableStateNamespaceId()),
            any(Clock.class),
            any(OperationDeadline.class)))
        .thenReturn(accountOpen);
    var issuerOwner = mock(CanonicalGameplayIssuerAdmissionBarrierRedisOwner.class);
    when(issuerOwner.initializeAndRead(
            eq(fixture.originalOperationId()), any(Clock.class), any(OperationDeadline.class)))
        .thenReturn(issuerOpen);
    var selectedDeadline = new AtomicReference<OperationDeadline>();
    var firstDependencyCutoff = new AtomicReference<io.grpc.Deadline>();
    var observedInventory = spy(inventory);
    doAnswer(
            call -> {
              OperationDeadline operation = call.getArgument(2);
              firstDependencyCutoff.set(operation.toGrpcDeadline());
              return call.callRealMethod();
            })
        .when(observedInventory)
        .readOriginalNewFinalAdmissionSource(eq(decision), eq(CLOCK), any(OperationDeadline.class));
    var capacity = spy(capacityOwner());
    var request = controlledCapacity.request();
    // This fixture supplies controlled upstream capacity. Keep the real committed selection.
    doReturn(
            new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                controlledCapacity.selectedOwnerId(), controlledCapacity.selectedOwnerFence()))
        .when(capacity)
        .requireRequestBinding(any(), eq(request), any(OperationDeadline.class));
    doAnswer(
            call -> {
              var selector = call.callRealMethod();
              OperationDeadline operation = call.getArgument(2);
              selectedDeadline.set(operation);
              assertThat(firstDependencyCutoff.get())
                  .as("first deadline-aware dependency captured the original operation cutoff")
                  .isNotNull();
              assertThat(operation.toGrpcDeadline().compareTo(firstDependencyCutoff.get()))
                  .as("the committed selector preserves the earliest observed operation cutoff")
                  .isEqualTo(0);
              TimeUnit.NANOSECONDS.sleep(Math.max(0, operation.remainingNanos()));
              assertThat(operation.isExpired()).isTrue();
              return selector;
            })
        .when(capacity)
        .requireCommittedRequest(any(), eq(request), any(OperationDeadline.class));
    var coordinator =
        new CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
            observedInventory,
            accountClient,
            accountOwner,
            issuerOwner,
            regionBinding.owner(),
            mock(),
            mock(),
            CLOCK,
            mock(),
            capacity);

    long absoluteDeadline = CLOCK.millis() + 1_500L;
    assertThatThrownBy(() ->
            coordinator.completeOriginalNew(
                decision,
                "unused",
                regionBinding.installation(),
                120_000L,
                absoluteDeadline,
                request))
        .isInstanceOfSatisfying(
            IllegalStateException.class,
            failure -> {
              if (selectedDeadline.get() == null || !selectedDeadline.get().isExpired()) {
                throw new AssertionError(
                    "The committed selector did not reach the original operation cutoff", failure);
              }
            });
    verifyNoInteractions(accountClient);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void finalRegionProofDoesNotReadEntityAfterTheRetainedWallExpiry(boolean expiresAfterFirstRead)
      throws Exception {
    var committed = commitOriginalForRegionProof();
    var now = new AtomicReference<>(CLOCK.instant());
    var wallClock = mock(Clock.class);
    when(wallClock.instant()).thenAnswer(ignored -> now.get());
    var wallExpiry = now.get().plusSeconds(4);
    var deadline =
        OperationDeadline.start(wallClock, Long.MAX_VALUE).withWallLimit(wallClock, wallExpiry);
    var entityReads = new AtomicInteger();
    sources.beforeEntityReply =
        () -> {
          entityReads.incrementAndGet();
          if (expiresAfterFirstRead) now.set(wallExpiry);
        };
    if (!expiresAfterFirstRead) now.set(wallExpiry);

    assertThatThrownBy(() ->
            regionBinding
                .owner()
                .revalidateOriginalNewFinalBinding(
                    regionBinding.installation(), committed, deadline, wallClock))
        .isInstanceOf(RuntimeException.class);
    assertThat(entityReads).hasValue(expiresAfterFirstRead ? 1 : 0);
    assertThat(deadline.isExpired()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void finalRegionProofRefusesLossOfAuthorityDuringSecondEntityReadAndKeepsReceipt(
      boolean pauseWithLiveGrant) throws Exception {
    var committed = commitOriginalForRegionProof();
    var receipt = committed.finalReceipt().orElseThrow();

    var installation = regionBinding.installation();
    byte[] grantKey = ascii(installation.grant.key());
    byte[] originalGrant = admin.get(grantKey);
    assertThat(originalGrant).isNotEmpty();
    var entityReads = new AtomicInteger();
    var pausedRows = new AtomicInteger();
    sources.beforeEntityReply =
        () -> {
          if (entityReads.incrementAndGet() != 2) return;
          if (pauseWithLiveGrant) {
            pausedRows.set(
                fixture
                    .dsl()
                    .execute(
                        "UPDATE game_session_region_runtime_status SET paused = TRUE"
                            + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                        installation.source.tenantId(),
                        installation.source.gameInstanceId(),
                        installation.source.regionId()));
          } else {
            admin.pexpire(grantKey, 0);
          }
        };

    assertThatThrownBy(() ->
            regionBinding
                .owner()
                .revalidateOriginalNewFinalBinding(
                    installation, committed, OperationDeadline.start(CLOCK, deadline()), CLOCK))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            pauseWithLiveGrant
                ? "Canonical Game Session region owner requires current exact assignment and lease evidence"
                : "Canonical Game Session region lease is unavailable");
    assertThat(entityReads.get()).isEqualTo(2);
    if (pauseWithLiveGrant) {
      assertThat(pausedRows.get()).isEqualTo(1);
      assertThat(admin.get(grantKey)).containsExactly(originalGrant);
    } else {
      assertThat(admin.get(grantKey)).isNull();
    }
    assertThat(inventory.readOriginalNewFinalAdmissionSource(decision).finalReceipt())
        .contains(receipt);
  }

  @Test
  void ordinaryMovementLedgerRequiresCurrentStorageIncarnation() throws Exception {
    commitOriginalForRegionProof();
    var original = regionBinding.installation();
    var transferRepository =
        new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(),
            CLOCK,
            transferRepository,
            capacityOwner(),
            new CanonicalGameplayControlledRegionTransferObservationFixture()
                .receiver(transferRepository, tags));
    var retained = original.incarnation;
    var currentIncarnation = new AtomicReference<>(retained);
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            scope -> currentIncarnation.get(),
            sources.resolver,
            new RuntimeIdentity(
                "game-session-service",
                "movement-incarnation-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-image"),
            Duration.ofSeconds(30),
            CLOCK);
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThat(admin.get(ascii(original.grant.key()))).isNull();
    var installed =
        successor.installForTransition(
            null, original.transitionId, sources.request, transfer, deadline());
    assertThat(installed.evidence).isNull();
    assertThat(installed.status.lastCommittedTickId()).isEqualTo(-1L);
    var batches = new CanonicalMovementBatchRepository(fixture.dsl());
    var phase = CanonicalGameplayRegionExecutionCurrentness.Phase.READ;
    var before =
        installed.observeMovementLedger(batches, phase, OperationDeadline.start(CLOCK, deadline()));
    before.requireClear();
    var beforeSql = sqlImage();
    var beforeRedis = physicalImage();
    var qualification = retained.timelineInitializationQualification();
    var differentDigest =
        retained.acceptedAttestationDigest().equals("a".repeat(64))
            ? "b".repeat(64)
            : "a".repeat(64);
    var changed =
        CanonicalGameplayRegionIncarnationSource.StableEvidence.fromCurrentSource(
            retained.scope(),
            retained.attestorBinding(),
            differentDigest,
            retained.targetDeploymentEvidence(),
            retained.coordOpsRoAclDigest(),
            retained.coordRedisConfigObservedDigest(),
            retained.qualifiedNonResetProfile(),
            qualification.qualifiedNonResetProfileId(),
            qualification.qualifiedNonResetProfileEvidenceDigest(),
            qualification.recoveryInactive(),
            qualification.recoveryInactiveEvidenceDigest(),
            qualification.noUnfinishedPriorWork(),
            qualification.noUnfinishedPriorWorkEvidenceDigest());
    assertThat(changed.digest()).isNotEqualTo(retained.digest());
    currentIncarnation.set(changed);
    assertThatThrownBy(() ->
            installed.observeMovementLedger(
                batches, phase, OperationDeadline.start(CLOCK, deadline())))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sqlImage()).isEqualTo(beforeSql);
    assertThat(physicalImage()).isEqualTo(beforeRedis);
    assertThat(batches.read(before.owner())).isEqualTo(before.snapshot());
    currentIncarnation.set(retained);
    assertThat(
            installed.observeMovementLedger(
                batches, phase, OperationDeadline.start(CLOCK, deadline())))
        // Each observation carries its own grant deadline.
        .usingRecursiveComparison()
        .ignoringFields("grantDeadline", "grantClock")
        .isEqualTo(before);
  }

  @Test
  void transferredOriginalRecheckAllowsSameSuccessorToCommitATickDuringReadback() throws Exception {
    var committed = commitOriginalForRegionProof();
    var original = regionBinding.installation();
    var transferRepository =
        new CanonicalGameplayRegionOwnerTransferRepository(fixture.dsl(), CLOCK, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            fixture.dsl(),
            CLOCK,
            transferRepository,
            capacityOwner(),
            new CanonicalGameplayControlledRegionTransferObservationFixture()
                .receiver(transferRepository, tags));
    var duringIncarnationRead = new AtomicReference<Runnable>();
    var successor =
        CanonicalGameplayRegionLeaseOwnerFactory.compose(
            fixture.dsl(),
            ownerClient,
            ownerUri,
            catalog,
            scope -> {
              var advance = duringIncarnationRead.getAndSet(null);
              if (advance != null) advance.run();
              return original.incarnation;
            },
            sources.resolver,
            new RuntimeIdentity(
                "game-session-service",
                "tick-progress-successor",
                "localhost",
                CLOCK.instant(),
                "test",
                "test",
                "controlled-image"),
            Duration.ofSeconds(30),
            CLOCK);
    admin.pexpire(ascii(original.grant.key()), 0);
    assertThat(admin.get(ascii(original.grant.key()))).isNull();
    var installed =
        successor.installForTransition(
            null, original.transitionId, sources.request, transfer, deadline());
    assertThat(installed.status.lastCommittedTickId()).isEqualTo(-1L);
    var source = installed.source;
    var meta =
        ascii(
            CanonicalGameplayRegionRedisKeys.meta(
                source.tenantId(), source.gameInstanceId(), source.regionId()));
    var updatedRows = new AtomicInteger();
    duringIncarnationRead.set(() -> {
      admin.hset(
          meta,
          Map.of(
              ascii("current_tick_id"), ascii("0"),
              ascii("current_tick_state"), ascii("APPLIED"),
              ascii("current_tick_terminal_at_ms"), ascii(Long.toString(CLOCK.millis()))));
      updatedRows.set(
          fixture
              .dsl()
              .execute(
                  "UPDATE game_session_region_runtime_status"
                      + " SET last_committed_tick_id = 0, last_committed_tick_batch_id = 'batch-0'"
                      + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                  source.tenantId(),
                  source.gameInstanceId(),
                  source.regionId()));
    });

    successor.requireCurrentTransferredOriginal(
        installed, committed, OperationDeadline.start(CLOCK, deadline()));

    assertThat(updatedRows).hasValue(1);
    var current =
        new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl())
            .find(source)
            .orElseThrow();
    assertThat(current.lastCommittedTickId()).isZero();
    assertThat(current.executorFence()).isEqualTo(installed.status.executorFence());
    assertThat(current.leaseTokenCorrelation()).isEqualTo(installed.status.leaseTokenCorrelation());
    assertThat(inventory.readOriginalNewFinalAdmissionSource(decision).finalReceipt())
        .isEqualTo(committed.finalReceipt());
  }

  @Test
  void retainedFinalGrantAcceptsCommittedProgressAndRejectsRedisBehindSql() throws Exception {
    repairAccountMember();
    bridge();
    var installation = regionBinding.installation();
    var owner = regionBinding.owner();
    var finalSource = inventory.readOriginalNewFinalAdmissionSource(decision);
    assertThat(installation.status.lastCommittedTickId()).isEqualTo(-1L);
    var baseline = owner.revalidateOriginalNewFinalBinding(installation, finalSource);

    var source = installation.source;
    byte[] meta =
        ascii(
            CanonicalGameplayRegionRedisKeys.meta(
                source.tenantId(), source.gameInstanceId(), source.regionId()));
    admin.hset(
        meta,
        Map.of(
            ascii("current_tick_id"), ascii("1"),
            ascii("current_tick_state"), ascii("APPLIED"),
            ascii("current_tick_terminal_at_ms"), ascii(Long.toString(CLOCK.millis()))));
    assertThat(
            fixture
                .dsl()
                .execute(
                    "UPDATE game_session_region_runtime_status"
                        + " SET last_committed_tick_id = 1, last_committed_tick_batch_id = 'batch-1'"
                        + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                    source.tenantId(),
                    source.gameInstanceId(),
                    source.regionId()))
        .isEqualTo(1);
    var advanced = owner.revalidateOriginalNewFinalBinding(installation, finalSource);
    assertThat(baseline.proof().sameRetainedBindingEvidenceAs(advanced.proof())).isTrue();

    admin.hset(meta, ascii("current_tick_id"), ascii("0"));
    assertThatThrownBy(() -> owner.revalidateOriginalNewFinalBinding(installation, finalSource))
        .isInstanceOf(IllegalStateException.class)
        .hasStackTraceContaining("verifyInitializedTimeline");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void finalRegionProofUsesOneRedisConnectionAndRefusesItsLoss(boolean loseConnection) {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var placementReads = new AtomicInteger();
    var lostConnections = new AtomicInteger();
    sources.beforePlacementReply =
        () -> {
          // The second World read falls between the proof's first and last Redis checks.
          if (placementReads.incrementAndGet() == 2 && loseConnection) {
            lostConnections.addAndGet(
                admin
                    .clientKill(io.lettuce.core.KillArgs.Builder.user(PRINCIPAL).skipme())
                    .intValue());
          }
        };
    long connectionsBefore = redisConnectionsReceived();
    org.assertj.core.api.ThrowableAssert.ThrowingCallable check =
        () ->
            regionBinding
                .owner()
                .revalidateOriginalNewFinalBinding(
                    regionBinding.installation(),
                    source,
                    OperationDeadline.start(CLOCK, deadline()),
                    CLOCK);

    if (loseConnection) {
      assertThatThrownBy(check)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Canonical Game Session region lease is unavailable");
      assertThat(lostConnections.get()).isPositive();
      assertThat(redisConnectionsReceived() - connectionsBefore).isEqualTo(1);
    } else {
      org.assertj.core.api.Assertions.assertThatCode(check).doesNotThrowAnyException();
      // The proof uses one connection; the bridge's closing owner check opens the other.
      assertThat(redisConnectionsReceived() - connectionsBefore).isEqualTo(2);
    }
    assertThat(placementReads.get()).isEqualTo(2);
  }

  private long redisConnectionsReceived() {
    return admin
        .info("stats")
        .lines()
        .filter(line -> line.startsWith("total_connections_received:"))
        .mapToLong(line -> Long.parseLong(line.substring(line.indexOf(':') + 1).strip()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void finalRegionProofUsesForegroundCapacityWhileBackgroundQuotaIsFull()
      throws InterruptedException {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var background =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    var shared =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    // Model both live background admissions holding their dedicated and shared permits.
    assertThat(background.tryAcquire(slots, 2, TimeUnit.SECONDS)).isTrue();
    try {
      assertThat(shared.tryAcquire(slots, 2, TimeUnit.SECONDS)).isTrue();
      try {
        var currentness =
            regionBinding
                .owner()
                .revalidateOriginalNewFinalBinding(
                    regionBinding.installation(),
                    source,
                    OperationDeadline.start(CLOCK, deadline()),
                    CLOCK);
        assertThat(currentness.proof()).isNotNull();
        assertThat(currentness.grantDeadline().isExpired()).isFalse();
        assertThat(background.availablePermits()).isZero();
      } finally {
        shared.release(slots);
      }
    } finally {
      background.release(slots);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value =
          CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources.WorldRead
              .class,
      names = {"PLACEMENT", "LIFECYCLE"})
  void finalRegionProofUsesTheOriginalWorldDeadline(
      CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources.WorldRead
          worldRead)
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    String beforeSql = sqlImage();
    var beforeRedis = physicalImage();
    sources.withholdWorldRead = worldRead;
    var cutoff = io.grpc.Deadline.after(3_000, TimeUnit.MILLISECONDS);
    long wallCutoff = CLOCK.millis() + 4_000;
    var remainingAtReturn = new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    var worldRemainingAtReturn = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);

    var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    try (var context = io.grpc.Context.ROOT.withCancellation()) {
      var read =
          worker.submit(
              context.wrap(() -> {
                try {
                  regionBinding
                      .owner()
                      .revalidateOriginalNewFinalBinding(
                          regionBinding.installation(),
                          source,
                          OperationDeadline.start(CLOCK, wallCutoff).withLimit(cutoff),
                          CLOCK);
                } finally {
                  remainingAtReturn.set(cutoff.timeRemaining(TimeUnit.MILLISECONDS));
                  var worldDeadline = sources.dispatchedWorldReadDeadline;
                  if (worldDeadline != null) {
                    worldRemainingAtReturn.set(worldDeadline.timeRemaining(TimeUnit.NANOSECONDS));
                  }
                }
              }));
      assertThatThrownBy(() -> read.get(5, TimeUnit.SECONDS))
          .isInstanceOf(java.util.concurrent.ExecutionException.class)
          .cause()
          .satisfiesAnyOf(
              failure ->
                  assertThat(failure)
                      .isInstanceOf(
                          CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable
                              .class),
              failure ->
                  assertThat(failure)
                      .isInstanceOfSatisfying(
                          io.grpc.StatusRuntimeException.class,
                          status ->
                              assertThat(status.getStatus().getCode())
                                  .isEqualTo(io.grpc.Status.Code.DEADLINE_EXCEEDED)));
    } finally {
      worker.shutdownNow();
      assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(sources.withheldReadEntered.getCount()).isZero();
    assertThat(sources.dispatchedWorldReadDeadline).isNotNull();
    assertThat(
            sources.dispatchedWorldReadDeadline.compareTo(cutoff.offset(-5, TimeUnit.MILLISECONDS)))
        .as(
            "the dispatched World deadline is no earlier than five milliseconds before the original cutoff")
        .isGreaterThanOrEqualTo(0);
    assertThat(sources.dispatchedWorldReadDeadline.compareTo(cutoff))
        .as("the dispatched World deadline does not exceed the original cutoff")
        .isLessThanOrEqualTo(0);
    assertThat(worldRemainingAtReturn.get())
        .as(
            "the withheld World read exhausted its dispatched deadline, allowing conversion rounding")
        .isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(5));
    assertThat(remainingAtReturn.get())
        .as("FINAL returns within 400 ms of its native cutoff")
        .isGreaterThanOrEqualTo(-400L);
    assertThat(sqlImage()).isEqualTo(beforeSql);
    assertThat(physicalImage()).isEqualTo(beforeRedis);
  }

  @Test
  void predecessorDenialStrictInventoryReadEndsWhileTheInventoryClockIsLocked() throws Exception {
    repairAccountMember();
    bridge();
    var capacityClient = mock(AccountTenantCapacityClient.class);
    var capacity = mock(CanonicalGameplayOriginalNewCapacityExecutionOwner.class);
    var request = controlledCapacity.request();
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    Throwable primaryFailure = null;
    try (var pool = new HikariDataSource();
        var blocker =
            java.sql.DriverManager.getConnection(
                databaseSettings().url(),
                databaseSettings().username(),
                databaseSettings().password());
        var caller = io.grpc.Context.current().withCancellation()) {
      // A non-pooled fixture would close its connection on ordinary release, masking
      // a missing retirement. Pin one driver loan from a real single-entry Hikari pool.
      pool.setPoolName("predecessor-denial-" + UUID.randomUUID());
      pool.setJdbcUrl(databaseSettings().url());
      pool.setUsername(databaseSettings().username());
      pool.setPassword(databaseSettings().password());
      pool.setSchema(schema);
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(1);
      PgConnection borrowedDriver;
      try (var loan = pool.getConnection()) {
        borrowedDriver = loan.unwrap(PgConnection.class);
      }
      int borrowedPid = borrowedDriver.getBackendPID();
      assertThat(borrowedDriver.isClosed()).isFalse();
      var pooledInventory =
          new CanonicalGameplayBindingInventoryRepository(
              DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES));
      var coordinator =
          new CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
              pooledInventory,
              mock(),
              mock(),
              mock(),
              regionBinding.owner(),
              mock(),
              mock(),
              CLOCK,
              capacityClient,
              capacity);
      blocker.setSchema(schema);
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement
            .executeQuery(
                "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                    + " WHERE singleton_id=1 FOR UPDATE")
            .close();
        int blockerPid;
        try (var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
          assertThat(rows.next()).isTrue();
          blockerPid = rows.getInt(1);
        }
        try {
          var attempt =
              worker.submit(
                  caller.wrap(() ->
                      coordinator.settlePredecessorDenial(
                          decision, request, CLOCK.millis() + 5_000L)));
          int heldPid = blockerPid;
          org.awaitility.Awaitility.await()
              .atMost(3, TimeUnit.SECONDS)
              .untilAsserted(() -> {
                var row =
                    fixture
                        .dsl()
                        .fetchOne(
                            "SELECT pid FROM pg_stat_activity"
                                + " WHERE pid = ? AND ? = ANY(pg_blocking_pids(pid))"
                                + " AND wait_event_type = 'Lock'"
                                + " AND query ILIKE '%game_session_canonical_binding_inventory_clock%'"
                                + " AND query ILIKE '%FOR UPDATE%'",
                            borrowedPid, heldPid);
                assertThat(row).as("the exact backend has reached the inventory lock").isNotNull();
              });
          caller.cancel(
              new java.util.concurrent.TimeoutException("Controlled inventory-read cutoff"));
          assertThatThrownBy(() -> attempt.get(3, TimeUnit.SECONDS))
              .hasCauseInstanceOf(
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
          // A server-side timeout can stop the query but cannot retire the pooled driver.
          // Keep the lock held and observe physical closure before the test closes the pool.
          org.awaitility.Awaitility.await()
              .atMost(6, TimeUnit.SECONDS)
              .untilAsserted(() -> {
                assertThat(borrowedDriver.isClosed())
                    .as("the exact blocked PostgreSQL driver was retired")
                    .isTrue();
                long remainingBackends =
                    fixture
                        .dsl()
                        .fetchSingle(
                            "SELECT count(*) FROM pg_stat_activity WHERE pid = ?", borrowedPid)
                        .get(0, Long.class);
                assertThat(remainingBackends)
                    .as("the retired PostgreSQL backend exited before lock release")
                    .isZero();
              });
          verifyNoInteractions(capacity, capacityClient);
        } finally {
          blocker.rollback();
        }
      }
    } catch (Exception | Error failure) {
      primaryFailure = failure;
      throw failure;
    } finally {
      worker.shutdownNow();
      if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
        var teardownFailure =
            new AssertionError("predecessor denial worker did not exit before fixture teardown");
        if (primaryFailure != null) primaryFailure.addSuppressed(teardownFailure);
        else throw teardownFailure;
      }
    }
  }

  @Test
  void finalDeadlineIncludesPhysicalTagConnectionAcquisition() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    var initialSql = sqlImage();
    var initialRedis = physicalImage();
    var acquiring = new java.util.concurrent.CountDownLatch(1);
    var allowAcquisition = new java.util.concurrent.CountDownLatch(1);
    var returnedConnection = new java.util.concurrent.CountDownLatch(1);
    var provider =
        (org.jooq.impl.DataSourceConnectionProvider)
            fixture.dsl().configuration().connectionProvider();
    var delayedDataSource =
        new org.springframework.jdbc.datasource.DelegatingDataSource(provider.dataSource()) {
          @Override
          public java.sql.Connection getConnection() throws java.sql.SQLException {
            acquiring.countDown();
            try {
              if (!allowAcquisition.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new java.sql.SQLException("Controlled acquisition latch did not open");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new java.sql.SQLException(interrupted);
            }
            return super.getConnection();
          }
        };
    // Retain the production DataSource provider and Hikari retirement chain while delaying borrow.
    var delayedProvider =
        new org.jooq.impl.DataSourceConnectionProvider(delayedDataSource) {
          @Override
          public void release(java.sql.Connection connection) {
            super.release(connection);
            returnedConnection.countDown();
          }
        };
    var scopedTags =
        new CanonicalGameplayTenantGameplayTagRepository(
            org.jooq.impl.DSL.using(fixture.dsl().configuration().derive(delayedProvider)),
            "test",
            1);
    var owner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
            ownerClient, catalog, CLOCK, scopedTags);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity);
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      long invocationStartedAt = CLOCK.millis();
      long acquisitionDeadline = invocationStartedAt + 1500;
      var invocationCompletedAt = new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
      var response =
          executor.submit(() -> {
            try {
              try (var ignored =
                  owner.finalizeOriginalNewOnce(
                      source, bound, account, issuer, controlledCapacity, acquisitionDeadline)) {
                throw new AssertionError("Expired acquisition must not return FINAL authority");
              }
            } finally {
              invocationCompletedAt.set(CLOCK.millis());
            }
          });
      try {
        assertThat(acquiring.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(
                allowAcquisition.await(
                    Math.max(1, acquisitionDeadline - CLOCK.millis()),
                    java.util.concurrent.TimeUnit.MILLISECONDS))
            .as("acquisition remains blocked through the supplied operation deadline")
            .isFalse();
        assertThat(CLOCK.millis()).isGreaterThanOrEqualTo(acquisitionDeadline);
        assertThat(allowAcquisition.getCount()).isEqualTo(1);
        assertThatThrownBy(() -> response.get(3, java.util.concurrent.TimeUnit.SECONDS))
            .hasCauseInstanceOf(
                CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable.class);
        assertThat(invocationCompletedAt.get())
            .as("the time captured when the submitted FINAL invocation completed")
            .isGreaterThanOrEqualTo(acquisitionDeadline - 25L)
            .as("the supplied 1.5 second deadline, not a fixed 3 or 5 second timeout, ended it")
            .isLessThan(invocationStartedAt + 3_000L);
      } finally {
        allowAcquisition.countDown();
      }
      assertThat(returnedConnection.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }
    // The worker returns its operation permit after the caller fails; wait so the next test
    // starts with every permit free.
    var operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    org.awaitility.Awaitility.await()
        .atMost(3, java.util.concurrent.TimeUnit.SECONDS)
        .until(() ->
            operations.availablePermits()
                == CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS);
    assertThat(sqlImage()).isEqualTo(initialSql);
    assertThat(physicalImage()).isEqualTo(initialRedis);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(longs = {0L, -4L})
  void redisFinalRejectsExpiredSuppliedFreshnessWithoutMutation(long applicationOffsetSeconds)
      throws Exception {
    repairAccountMember();
    bridge();
    var applicationClock = Clock.offset(CLOCK, Duration.ofSeconds(applicationOffsetSeconds));
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var issuerOpen = issuerOpen();
    var accountOpen = controlledAccountOpen(applicationClock);
    var owner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
            ownerClient, catalog, applicationClock, tags);
    var beforeSql = sqlImage();
    var beforeRedis = physicalImage();

    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity)) {
      long wallCutoff = applicationClock.millis() + 5_000L;
      OperationDeadline operation = OperationDeadline.start(applicationClock, wallCutoff);
      OperationDeadline expired = operation.withLimit(Deadline.after(-1, TimeUnit.NANOSECONDS));
      var staleRegion =
          new CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness(null, expired);
      assertThatThrownBy(() ->
              owner.finalizeOriginalNewOnce(
                  source,
                  bound,
                  accountOpen,
                  issuerOpen,
                  controlledCapacity,
                  operation,
                  staleRegion))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() ->
              owner.finalizeOriginalNewOnce(
                  source, bound, accountOpen, issuerOpen, controlledCapacity, expired, null))
          .isInstanceOf(IllegalStateException.class);
      assertThat(sqlImage()).isEqualTo(beforeSql);
      assertThat(physicalImage()).isEqualTo(beforeRedis);

      var remainingAtRedisSampleNanos = new AtomicLong();
      var wallRemainingAtRedisSample = new AtomicLong();
      var remainingAtDispatchNanos = new AtomicLong();
      var forwardedFinalCutoff = new AtomicLong();
      var redisTime = new AtomicReference<RedisFuture<List<byte[]>>>();
      var redisTimeRequestNanos = new AtomicLong();
      var redisTimeResponseNanos = new AtomicLong();
      var remainingAtRedisReplyNanos = new AtomicLong();
      var sampledObservation = new AtomicReference<OperationDeadline>();
      var sampledWallCutoff = new AtomicLong();
      // Stage the recording proxy before the timed attempt so its first-use setup is not
      // charged against the short window being tested. Readback opens a separate connection.
      var pendingDispatch =
          new AtomicReference<>(
              recordFinalCutoff(
                  forwardedFinalCutoff,
                  redisTime,
                  () -> {
                    redisTimeRequestNanos.set(System.nanoTime());
                    remainingAtRedisSampleNanos.set(sampledObservation.get().remainingNanos());
                    wallRemainingAtRedisSample.set(
                        sampledWallCutoff.get() - applicationClock.millis());
                  },
                  () -> {
                    redisTimeResponseNanos.set(System.nanoTime());
                    remainingAtRedisReplyNanos.set(sampledObservation.get().remainingNanos());
                  },
                  () -> remainingAtDispatchNanos.set(sampledObservation.get().remainingNanos())));
      try (AutoCloseable closeUnusedDispatch =
          () -> {
            var unused = pendingDispatch.getAndSet(null);
            if (unused != null) unused.close();
          }) {
        var recordingOwner =
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                ownerClient,
                catalog,
                applicationClock,
                tags,
                () -> {
                  var dispatch = pendingDispatch.getAndSet(null);
                  return dispatch != null ? dispatch : ownerClient.connect(ByteArrayCodec.INSTANCE);
                },
                () -> OperationDeadline.MAX_MILLIS,
                java.util.concurrent.CompletableFuture::join);
        var freshAccountOpen = controlledAccountOpen(applicationClock);
        // The negative offset puts this application cutoff behind Redis TIME while remaining
        // within the authenticated postimage's five-second clock-skew allowance.
        long retryDeadline = applicationClock.millis() + 3_000L;
        OperationDeadline retry = OperationDeadline.start(applicationClock, retryDeadline);
        long remainingNativeWindowMillis = 2_000L;
        var freshObservation =
            retry.withLimit(Deadline.after(remainingNativeWindowMillis, TimeUnit.MILLISECONDS));
        sampledObservation.set(freshObservation);
        sampledWallCutoff.set(retryDeadline);
        var region =
            new CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness(
                null, freshObservation);
        try (var readback =
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () ->
                    recordingOwner.finalizeOriginalNewOnce(
                        source,
                        bound,
                        freshAccountOpen,
                        issuerOpen,
                        controlledCapacity,
                        retry,
                        region),
                () ->
                    "Redis clock sampled: "
                        + (redisTime.get() != null)
                        + ", forwarded FINAL cutoff: "
                        + forwardedFinalCutoff.get())) {
          assertThat(readback.finalSessionSha256()).isNotBlank();
        }
        var sample = redisTime.get().get();
        long sampledMillis =
            Long.parseLong(new String(sample.get(0), StandardCharsets.US_ASCII)) * 1_000
                + Long.parseLong(new String(sample.get(1), StandardCharsets.US_ASCII)) / 1_000;
        if (applicationOffsetSeconds < 0) {
          assertThat(retryDeadline).isLessThan(sampledMillis);
        }
        long remainingAtRedisSampleMillis =
            TimeUnit.NANOSECONDS.toMillis(remainingAtRedisSampleNanos.get());
        long sampleRoundTripNanos = redisTimeResponseNanos.get() - redisTimeRequestNanos.get();
        long conservativeSampleLatencyMillis =
            TimeUnit.NANOSECONDS.toMillis(Math.addExact(sampleRoundTripNanos, 999_999L));
        assertThat(remainingAtRedisSampleNanos.get())
            .isPositive()
            .isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(remainingNativeWindowMillis));
        assertThat(sampleRoundTripNanos).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(100));
        assertThat(remainingAtRedisSampleMillis)
            .isGreaterThan(conservativeSampleLatencyMillis + 1L);
        assertThat(wallRemainingAtRedisSample.get())
            .isGreaterThan(remainingAtRedisSampleMillis + 500L);
        assertThat(remainingAtDispatchNanos.get()).isPositive();
        assertThat(forwardedFinalCutoff.get())
            .isGreaterThanOrEqualTo(
                sampledMillis + TimeUnit.NANOSECONDS.toMillis(remainingAtDispatchNanos.get()))
            .isLessThanOrEqualTo(
                sampledMillis
                    + TimeUnit.NANOSECONDS.toMillis(remainingAtRedisReplyNanos.get())
                    + 1L);
      }
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void redisFinalRefusesExpiredOpenObservationWithCurrentWallTime(boolean translateCutoff)
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var issuerOpen = issuerOpen();
    var accountOpen = controlledAccountOpen(CLOCK, Deadline.after(-1, TimeUnit.NANOSECONDS));
    var owner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(ownerClient, catalog, CLOCK, tags);
    var beforeSql = sqlImage();
    var beforeRedis = physicalImage();

    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity)) {
      OperationDeadline operation = OperationDeadline.start(CLOCK, deadline());
      var region =
          translateCutoff
              ? new CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness(
                  null, operation)
              : null;
      assertThat(CLOCK.millis()).isLessThan(accountOpen.expiresAtEpochMillis());
      assertThat(accountOpen.observationDeadline().isExpired()).isTrue();
      assertThatThrownBy(() ->
              owner.finalizeOriginalNewOnce(
                  source, bound, accountOpen, issuerOpen, controlledCapacity, operation, region))
          .isInstanceOf(IllegalStateException.class);
      assertThat(sqlImage()).isEqualTo(beforeSql);
      assertThat(physicalImage()).isEqualTo(beforeRedis);
    }
  }

  @SuppressWarnings("unchecked")
  private StatefulRedisConnection<byte[], byte[]> recordFinalCutoff(
      AtomicLong forwardedFinalCutoff,
      AtomicReference<RedisFuture<List<byte[]>>> redisTime,
      Runnable beforeRedisTime,
      Runnable afterRedisTimeReply,
      Runnable beforeFinalDispatch) {
    var connection = ownerClient.connect(ByteArrayCodec.INSTANCE);
    var commands = AdditionalAnswers.delegatesTo(connection.async());
    var recordingCommands =
        (RedisAsyncCommands<byte[], byte[]>)
            mock(
                RedisAsyncCommands.class,
                invocation -> {
                  if ("evalsha".equals(invocation.getMethod().getName())) {
                    byte[][] arguments = (byte[][]) invocation.getRawArguments()[3];
                    if ("FINAL".equals(new String(arguments[17], StandardCharsets.US_ASCII))) {
                      beforeFinalDispatch.run();
                      forwardedFinalCutoff.set(
                          Long.parseLong(new String(arguments[14], StandardCharsets.US_ASCII)));
                    }
                  }
                  if ("time".equals(invocation.getMethod().getName())) {
                    beforeRedisTime.run();
                    var result = (RedisFuture<List<byte[]>>) commands.answer(invocation);
                    redisTime.set(result);
                    var futureDelegate = AdditionalAnswers.delegatesTo(result);
                    return mock(
                        RedisFuture.class,
                        futureCall -> {
                          Object response = futureDelegate.answer(futureCall);
                          if ("get".equals(futureCall.getMethod().getName())) {
                            TimeUnit.MILLISECONDS.sleep(100);
                            afterRedisTimeReply.run();
                          }
                          return response;
                        });
                  }
                  return commands.answer(invocation);
                });
    var connectionDelegate = AdditionalAnswers.delegatesTo(connection);
    return (StatefulRedisConnection<byte[], byte[]>)
        mock(
            StatefulRedisConnection.class,
            invocation ->
                "async".equals(invocation.getMethod().getName())
                    ? recordingCommands
                    : connectionDelegate.answer(invocation));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void retainsVerifiedFinalPostimageWhenOpenClosesWithoutNewAdmission(
      boolean issuerClosesAfterFinal) throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var issuerOpen = issuerOpen();

    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var boundTemplate = template.bindCapacityExecution(controlledCapacity)) {
      var originalOpen = controlledAccountOpen();
      // Redis also receives this real cutoff, so keep it well beyond a slow first FINAL; the
      // owner clock still jumps to it exactly at the readback close.
      long openExpiry = Math.addExact(CLOCK.millis(), 30_000L);
      var accountOpen =
          new CanonicalGameplayAccountInitialOpenProof.CurrentOpen(
              originalOpen.initializerId(),
              originalOpen.originalRequestId(),
              originalOpen.originalCallerContextId(),
              originalOpen.originalAttemptFence(),
              originalOpen.accountId(),
              originalOpen.tenantId(),
              originalOpen.playableStateNamespaceId(),
              originalOpen.key(),
              originalOpen.sourceControlEpoch(),
              originalOpen.inventorySnapshotRevision(),
              originalOpen.accountLoginEvidenceDigest(),
              originalOpen.sourceControlDigest(),
              originalOpen.incarnationDigest(),
              originalOpen.issuedAtEpochMillis(),
              openExpiry,
              Deadline.after(30, TimeUnit.SECONDS),
              originalOpen.exactFields());
      var ownerClock = new ExpireAtReadbackCloseClock(openExpiry);
      var closedConnections = new java.util.concurrent.atomic.AtomicInteger();
      long overallDeadline = Math.addExact(openExpiry, 5_000L);
      var owner =
          new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
              ownerClient,
              catalog,
              ownerClock,
              tags,
              () -> ownerClient.connect(io.lettuce.core.codec.ByteArrayCodec.INSTANCE),
              () -> 5_000L,
              close -> {
                close.join();
                int completedReads = closedConnections.incrementAndGet();
                if (issuerClosesAfterFinal && completedReads == 1) {
                  admin.hset(ascii(issuerKey(issuerOpen)), ascii("state"), ascii("CLOSED"));
                }
                if (completedReads == 2) {
                  ownerClock.expireAfterVerifiedReadback();
                }
              });

      try (var actual =
          owner.finalizeOriginalNewOnce(
              source,
              boundTemplate,
              accountOpen,
              issuerOpen,
              controlledCapacity,
              overallDeadline)) {
        assertThat(closedConnections.get())
            .as("FINAL command and exact postimage connections")
            .isEqualTo(2);
        assertThat(ownerClock.millis())
            .as("the OPEN cutoff expires only after the complete physical readback")
            .isEqualTo(accountOpen.expiresAtEpochMillis());
        assertThat(ownerClock.millis()).isLessThan(overallDeadline);
        assertThat(inventory.commitOriginalNewFinalAdmission(actual).status())
            .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
        var committed = inventory.readOriginalNewFinalAdmissionSource(decision);
        var receipt = committed.finalReceipt().orElseThrow();
        assertThat(receipt.finalSessionSha256()).isEqualTo(actual.finalSessionSha256());
        assertThat(receipt.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());

        var replayOwner =
            new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                ownerClient, catalog, CLOCK, tags);
        if (issuerClosesAfterFinal) {
          assertThat(admin.hget(ascii(issuerKey(issuerOpen)), ascii("state")))
              .containsExactly(ascii("CLOSED"));
          var closedSql = sqlImage();
          var closedRedis = physicalImage();
          assertThatThrownBy(() ->
                  replayOwner.finalizeOriginalNewOnce(
                      committed,
                      boundTemplate,
                      originalOpen,
                      issuerOpen,
                      controlledCapacity,
                      CLOCK.millis() + 5_000L))
              .isInstanceOf(IllegalStateException.class);
          assertThat(sqlImage()).isEqualTo(closedSql);
          assertThat(physicalImage()).isEqualTo(closedRedis);
        } else {
          // With both barriers current, the exact committed replay remains available.
          try (var replay =
              replayOwner.finalizeOriginalNewOnce(
                  committed,
                  boundTemplate,
                  originalOpen,
                  issuerOpen,
                  controlledCapacity,
                  CLOCK.millis() + 5_000L)) {
            assertThat(replay.finalSessionSha256()).isEqualTo(actual.finalSessionSha256());
          }
        }
        assertThatThrownBy(() ->
                owner.finalizeOriginalNewOnce(
                    committed,
                    boundTemplate,
                    accountOpen,
                    issuerOpen,
                    controlledCapacity,
                    overallDeadline))
            .isInstanceOf(IllegalStateException.class);
        assertThat(inventory.readOriginalNewFinalAdmissionSource(decision).finalReceipt())
            .contains(receipt);
      }
    }
  }

  @Test
  void recreatedCapacityOwnerRecoversCommittedRedisWithoutOriginalCredentialOrGrant()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var account = controlledAccountOpen();
    var issuer = issuerOpen();
    String finalDigest;
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, account, issuer, controlledCapacity, deadline())) {
      finalDigest = actual.finalSessionSha256();
    }
    // Stop before the final SQL receipt. The original private credential is disposed, the grant
    // expires, and fresh OPEN barriers are unavailable. None may erase the actual positive effect.
    var assignment = tags.assignmentForTransition(fixture.transitionId());
    admin.pexpire(ascii(regionBinding.installation().grant.key()), 0);
    admin.del(
        ascii(account.key()),
        ascii(
            CanonicalGameplayIssuerAdmissionBarrierKey.forTarget(
                source.candidate().bindingIdentity().issuerId(), assignment)));
    var statusRepository = new CanonicalGameplayRegionRuntimeStatusRepository(fixture.dsl());
    var originalOwner = regionBinding.installation().status;
    UUID attemptId = controlledCapacity.request().admissionAttemptId();
    String executionState =
        "SELECT status FROM game_session_original_new_capacity_execution WHERE"
            + " admission_attempt_id=?";
    assertThat(fixture.dsl().fetchSingle(executionState, attemptId).get("status", String.class))
        .isEqualTo("AUTHORIZED");
    assertThatThrownBy(() -> replaceRegionOwner("successor-before-reconciliation"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Canonical Game Session region ownership is unavailable");
    assertThatThrownBy(() -> probeGuardedReplacement("sql-custody-successor-before-reconciliation"))
        .rootCause()
        .isInstanceOfSatisfying(
            org.postgresql.util.PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getMessage())
                  .contains("Region owner replacement lacks exact transfer custody");
            });
    assertThat(statusRepository.find(regionBinding.installation().source)).contains(originalOwner);
    assertThatThrownBy(() ->
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            capacityOwner()
                .closeOriginalAttempt(
                    controlledCapacity.request(), controlledCapacity.reservation()))
        .isInstanceOf(IllegalStateException.class);
    // CLOSE refuses the negative result after it observes COMMITTED and retains the positive
    // evidence. The following exact read proves that reconciliation preserved the Redis result.
    var retained =
        capacityOwner().readExact(controlledCapacity.request(), controlledCapacity.reservation());
    assertThat(retained.disposition()).isEqualTo("COMMITTED");
    assertThat(retained.physicalDigest()).isEqualTo("sha256:" + finalDigest);
    assertThat(inventory.readOriginalNewFinalAdmissionSource(decision).transitionStatus())
        .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
    assertThat(fixture.dsl().fetchSingle(executionState, attemptId).get("status", String.class))
        .isEqualTo("COMMITTED");
    var successor = actualTransferHandoff().status;
    assertThat(successor.ownerInstanceId()).isEqualTo("final-owner-handoff");
    assertThat(statusRepository.find(regionBinding.installation().source)).contains(successor);
    assertThat(successor.executorFence().longValueExact())
        .isGreaterThan(controlledCapacity.selectedOwnerFence());
    controlledRemoveServingKeys(source, assignment);
    assertThat(
            capacityOwner()
                .readExact(controlledCapacity.request(), controlledCapacity.reservation())
                .canonicalReadback())
        .containsExactly(retained.canonicalReadback());
  }

  @Test
  void sameNativeCandidateFinalizesCommitsReadsAndRecoversExactTimesAndRows() throws Exception {
    repairAccountMember();
    assertSameNativeCandidateFinalizesCommitsReadsAndRecoversExactTimesAndRows();
  }

  @Test
  void requiredIssuerObligationDeleteRefusesExplicitlyAndRetainedCandidateStillFinalizes()
      throws Exception {
    String retainedObligationQuery =
        "SELECT xmin::text || '/' || to_jsonb(obligation)::text"
            + " FROM game_session_canonical_binding_issuer_index_obligation obligation"
            + " WHERE transition_id = ? AND status = 'REQUIRED'";
    String retainedObligation =
        fixture
            .dsl()
            .fetchSingle(retainedObligationQuery, fixture.transitionId())
            .get(0, String.class);
    String retainedRows = sqlImage();
    Map<String, String> retainedPhysical = physicalImage();

    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "DELETE FROM game_session_canonical_binding_issuer_index_obligation"
                        + " WHERE transition_id = ?",
                    fixture.transitionId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .rootCause()
        .isInstanceOfSatisfying(
            org.postgresql.util.PSQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("23514");
              assertThat(failure.getServerErrorMessage()).isNotNull();
              assertThat(failure.getServerErrorMessage().getConstraint())
                  .isEqualTo("gs_first_new_issuer_release_obligation_retained");
            });
    // A separate SQL read proves the row and its physical version survived, along with
    // retained source/proof rows, allocation counters and the actual Redis bytes.
    assertThat(
            fixture
                .dsl()
                .fetchSingle(retainedObligationQuery, fixture.transitionId())
                .get(0, String.class))
        .isEqualTo(retainedObligation);
    assertThat(sqlImage()).isEqualTo(retainedRows);
    assertThat(physicalImage()).isEqualTo(retainedPhysical);

    repairAccountMember();
    assertSameNativeCandidateFinalizesCommitsReadsAndRecoversExactTimesAndRows();
  }

  @Test
  void successfulFinalReadbackReleasesItsSlotBeforeTheBudgetedSqlReceipt() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    var owner = finalOwner();
    var operations =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class, "OPERATIONS"));
    int occupied = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_IN_FLIGHT_OPERATIONS - 1;
    // Leave one resource slot for FINAL and then for the SQL commit, using the existing owner path
    // for both. No setup or final receipt recovery starts while the other slots are held.
    assertThat(operations.tryAcquire(occupied, 2L, TimeUnit.SECONDS)).isTrue();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template()) {
      long absoluteDeadline = deadline();
      try (var actual =
          owner.finalizeOriginalNewOnce(
              source, template, accountOpen, issuerOpen, controlledCapacity, absoluteDeadline)) {
        assertThat(operations.availablePermits()).isEqualTo(1);
        inventory.commitOriginalNewFinalAdmission(actual, CLOCK, absoluteDeadline);
        var current = inventory.readOriginalNewFinalAdmissionSource(decision);
        assertThat(current.transitionStatus())
            .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
        var receipt = current.finalReceipt().orElseThrow();
        assertThat(receipt.finalSessionSha256()).isEqualTo(actual.finalSessionSha256());
        assertThat(receipt.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
        assertThat(receipt.continuityExpiresAtMillis())
            .isEqualTo(actual.continuityExpiresAtMillis());
      }
    } finally {
      operations.release(occupied);
    }
  }

  @Test
  void committedReceiptSurvivesDeleteRefusalAndClockUnavailabilityUntilCatchup() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      inventory.commitOriginalNewFinalAdmission(actual);
      String retainedReceiptQuery =
          "SELECT xmin::text || '/' || to_jsonb(transition)::text FROM"
              + " game_session_canonical_binding_transition transition WHERE transition_id = ?";
      String retainedReceipt =
          fixture
              .dsl()
              .fetchSingle(retainedReceiptQuery, fixture.transitionId())
              .get(0, String.class);
      String retainedRows = sqlImage();
      Map<String, String> retainedPhysical = physicalImage();

      // The candidate BEFORE DELETE guard is the first refusal, before retained-child FKs.
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "DELETE FROM game_session_canonical_binding_transition WHERE"
                          + " transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_candidate_retained",
                  "Original NEW candidate transition retention is held"));
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(retainedReceiptQuery, fixture.transitionId())
                  .get(0, String.class))
          .isEqualTo(retainedReceipt);
      assertThat(sqlImage()).isEqualTo(retainedRows);
      assertThat(physicalImage()).isEqualTo(retainedPhysical);

      for (long unobservableNow :
          List.of(actual.admissionAtMillis() - 1L, actual.admissionAtMillis() - 5_001L, 0L)) {
        var unavailableReader =
            reader(Clock.fixed(Instant.ofEpochMilli(unobservableNow), ZoneOffset.UTC));
        assertThatThrownBy(() ->
                unavailableReader.readActualOriginalFinalAdmission(credential.selector(), "test"))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Current clock cannot observe the finalized original admission instant");
        assertThat(sqlImage()).isEqualTo(retainedRows);
        assertThat(physicalImage()).isEqualTo(retainedPhysical);
      }
      var activeReader =
          reader(Clock.fixed(Instant.ofEpochMilli(actual.admissionAtMillis()), ZoneOffset.UTC));
      var observed = activeReader.readActualOriginalFinalAdmission(credential.selector(), "test");
      assertThat(observed.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
      assertThat(observed.continuityExpiresAtMillis())
          .isEqualTo(actual.continuityExpiresAtMillis());
      assertThat(observed.canonicalSessionSha256()).isEqualTo(actual.finalSessionSha256());
      var transitionId = credential.selector().bindingDecisionId();
      var movementBinding =
          activeReader.readMovementBinding(transitionId, "test", actual.finalSessionSha256());
      assertThat(movementBinding.identity()).isEqualTo(source.candidate().bindingIdentity());
      assertThat(movementBinding.requirePlacementRequest())
          .isEqualTo(regionBinding.installation().worldRequest);
      Clock operationClock = Clock.systemUTC();
      var boundedMovementBinding =
          CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
              operationClock,
              OperationDeadline.start(operationClock, Long.MAX_VALUE),
              budget ->
                  activeReader.readMovementBinding(
                      transitionId, "test", actual.finalSessionSha256(), budget),
              null);
      assertThat(boundedMovementBinding.identity()).isEqualTo(movementBinding.identity());
      assertThat(boundedMovementBinding.requirePlacementRequest())
          .isEqualTo(movementBinding.requirePlacementRequest());
      assertThatThrownBy(
              () -> activeReader.readMovementBinding(transitionId, "test", "0".repeat(64)))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessageContaining("same confirmed admission");
      assertThatThrownBy(() ->
              activeReader.readMovementBinding(
                  UUID.randomUUID(), "test", actual.finalSessionSha256()))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Original NEW transition is unavailable");
      var expiredReader =
          reader(
              Clock.fixed(
                  Instant.ofEpochMilli(actual.continuityExpiresAtMillis()), ZoneOffset.UTC));
      assertThatThrownBy(
              () -> expiredReader.readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Finalized original admission is outside its retained current time bounds");
      assertThatThrownBy(() ->
              expiredReader.readMovementBinding(transitionId, "test", actual.finalSessionSha256()))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Finalized original admission is outside its retained current time bounds");
      assertThatThrownBy(() -> expiredReader.readOrdinaryAdmission(credential.selector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Finalized original admission is outside its retained current time bounds");
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(retainedReceiptQuery, fixture.transitionId())
                  .get(0, String.class))
          .isEqualTo(retainedReceipt);
      assertThat(sqlImage()).isEqualTo(retainedRows);
      assertThat(physicalImage()).isEqualTo(retainedPhysical);
      assertDurableMoveRetainsOriginalAdmission(
          source.candidate(),
          transitionId,
          actual.finalSessionSha256(),
          actual.admissionAtMillis());
    }
  }

  private void assertDurableMoveRetainsOriginalAdmission(
      CanonicalGameplayOriginalNewCandidate candidate,
      UUID transitionId,
      String sessionSha256,
      long admittedAtMillis)
      throws Exception {
    var commands = new GameplayCommandRepository(fixture.dsl());
    var identity = candidate.bindingIdentity();
    var target = candidate.targetEvidence();
    var command = new GameplayCommand();
    command.setCommandId("move-" + UUID.randomUUID());
    command.setCommandName("MOVE");
    command.setCommandText("move north");
    command.setSanitizedCommandText("move north");
    command.setTenantId(target.gameSessionTenantId());
    command.setGameInstanceId(identity.runtimeGameInstanceId());
    command.setSessionId(0L);
    command.setAccountUuid(identity.accountId());
    command.setRegionId(identity.regionId().toString());
    command.setRegionEpoch(identity.regionEpoch().longValueExact());
    command.setPlayableStateScope(identity.playableStateScope());
    command.setWorldSlug(target.worldSlug());
    command.setRealmSlug(target.realmSlug());
    command.setPointerVersion(target.pointerVersion());
    command.setExecutionOutcome("ACCEPTED");
    command.setGameplayResult("PENDING");
    command.setAcceptedAt(Instant.ofEpochMilli(admittedAtMillis));
    command.setOriginalMoveTransitionId(transitionId);
    command.setOriginalMoveFinalSessionSha256(sessionSha256);
    var stored = commands.save(command);
    assertThat(stored.getOriginalMoveTransitionId()).isEqualTo(transitionId);
    assertThat(stored.getOriginalMoveFinalSessionSha256()).isEqualTo(sessionSha256);

    Instant stagedAt = stored.getAcceptedAt().plusMillis(1);
    assertThat(
            commands.markAcceptedCommandStaged(
                stored.getTenantId(),
                stored.getGameInstanceId(),
                "missing-" + stored.getCommandId(),
                stagedAt))
        .isFalse();
    assertThat(
            commands.markAcceptedCommandStaged(
                stored.getTenantId(), stored.getGameInstanceId(), stored.getCommandId(), stagedAt))
        .isFalse();
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE gameplay_command SET execution_outcome = 'STAGED', staged_at = ?"
                        + " WHERE id = ?",
                    LocalDateTime.ofInstant(stagedAt, ZoneOffset.UTC),
                    stored.getId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE gameplay_command SET execution_outcome = 'APPLIED', gameplay_result = 'SUCCESS'"
                        + " WHERE id = ?",
                    stored.getId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    assertCanonicalBatchCustody(identity, stored, transitionId, sessionSha256);
    var completed =
        commands
            .findByTenantIdAndGameInstanceIdAndCommandId(
                stored.getTenantId(), stored.getGameInstanceId(), stored.getCommandId())
            .orElseThrow();
    assertThat(completed.getExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(completed.getGameplayResult()).isEqualTo("SUCCESS");
    assertThat(completed.getStagedAt()).isNotNull();
    assertThat(completed.getCompletedAt()).isNotNull();
    assertThat(completed.getOriginalMoveTransitionId()).isEqualTo(transitionId);
    assertThat(completed.getOriginalMoveFinalSessionSha256()).isEqualTo(sessionSha256);
    Instant recordedStagedAt = completed.getStagedAt();
    Instant recordedCompletedAt = completed.getCompletedAt();

    completed.setOriginalMoveFinalSessionSha256("0".repeat(64));
    assertThatThrownBy(() -> commands.save(completed))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining("Original MOVE admission and its command identity are immutable");
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE gameplay_command SET original_move_transition_id = NULL,"
                        + " original_move_final_session_sha256 = NULL WHERE id = ?",
                    stored.getId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE gameplay_command SET region_id = ? WHERE id = ?",
                    UUID.randomUUID().toString(),
                    stored.getId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    var retained =
        commands
            .findByTenantIdAndGameInstanceIdAndCommandId(
                stored.getTenantId(), stored.getGameInstanceId(), stored.getCommandId())
            .orElseThrow();
    assertThat(retained.getExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(retained.getGameplayResult()).isEqualTo("SUCCESS");
    assertThat(retained.getStagedAt()).isEqualTo(recordedStagedAt);
    assertThat(retained.getCompletedAt()).isEqualTo(recordedCompletedAt);
    assertThat(retained.getRegionId()).isEqualTo(identity.regionId().toString());
    assertThat(retained.getOriginalMoveTransitionId()).isEqualTo(transitionId);
    assertThat(retained.getOriginalMoveFinalSessionSha256()).isEqualTo(sessionSha256);

    command.setCommandId("move-" + UUID.randomUUID());
    command.setAccountUuid(UUID.randomUUID());
    assertThatThrownBy(() -> commands.save(command))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining("requires the exact active original NEW final receipt");

    command.setAccountUuid(identity.accountId());
    command.setRegionId(UUID.randomUUID().toString());
    assertThatThrownBy(() -> commands.save(command))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining("requires the exact active original NEW final receipt");

    command.setRegionId(identity.regionId().toString());
    command.setOriginalMoveTransitionId(null);
    command.setOriginalMoveFinalSessionSha256(null);
    assertThatThrownBy(() -> commands.save(command))
        .isInstanceOf(org.jooq.exception.DataAccessException.class)
        .hasMessageContaining("Numeric-only tenant scope cannot use a fresh source-bound key");
  }

  /** Database-only crash cuts; typed receipt values are inert fixtures, not native World proof. */
  private void assertCanonicalBatchCustody(
      CanonicalGameplayBindingIdentity identity,
      GameplayCommand command,
      UUID transitionId,
      String sessionSha256)
      throws Exception {
    var dsl = fixture.dsl();
    var region =
        dsl.fetchSingle(
            """
            SELECT executor_fence, lease_token_correlation, owner_service, owner_instance_id
            FROM game_session_region_runtime_status
            WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?
            """,
            identity.tenantId(),
            identity.gameInstanceId(),
            identity.regionId());
    var owner =
        new CanonicalMovementBatchRepository.Owner(
            identity.tenantId(),
            identity.gameInstanceId(),
            identity.regionId(),
            identity.regionEpoch().longValueExact(),
            region.get("executor_fence", Long.class),
            region.get("lease_token_correlation", String.class),
            region.get("owner_service", String.class),
            region.get("owner_instance_id", String.class));
    var ref =
        new CanonicalMovementBatchRepository.CommandRef(
            command.getId(), transitionId, sessionSha256);
    var plan =
        new CanonicalMovementPlan(
            owner.tenantId(),
            owner.gameInstanceId(),
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            command.getCommandId(),
            101,
            4,
            102);
    var batches = new CanonicalMovementBatchRepository(dsl);
    var roots = new CanonicalMovementRootRepository(dsl);
    var planningSnapshot = batches.read(owner);
    assertThat(planningSnapshot.lastCommittedTickId()).isEqualTo(-1L);
    assertThat(planningSnapshot.active()).isNull();
    var wrongRef =
        new CanonicalMovementBatchRepository.CommandRef(
            command.getId(), transitionId, "0".repeat(64));
    assertThatThrownBy(() ->
            batches.prepare(owner, planningSnapshot, plan, wrongRef, command.getCommandText()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(roots.readRetained(plan)).isEmpty();
    assertThatThrownBy(() -> batches.prepare(owner, planningSnapshot, plan, ref, "move south"))
        .isInstanceOf(IllegalStateException.class);
    var prepared = batches.prepare(owner, planningSnapshot, plan, ref, command.getCommandText());
    assertThat(prepared.state()).isEqualTo(CanonicalMovementBatchRepository.State.PREPARED);
    assertThat(prepared.tickId()).isZero();
    assertThat(roots.readRetained(plan).orElseThrow().effectId()).isEqualTo(prepared.effectId());
    assertThat(batches.read(owner).active()).isEqualTo(prepared);
    assertThat(batches.prepare(owner, planningSnapshot, plan, ref, command.getCommandText()))
        .isEqualTo(prepared);
    var commands = new GameplayCommandRepository(dsl);
    var legacy = new GameplayCommand();
    legacy.setCommandId("legacy-move-" + UUID.randomUUID());
    legacy.setTenantId(command.getTenantId() == 1L ? 2L : 1L);
    legacy.setGameInstanceId(7L);
    legacy.setSessionId(11L);
    legacy.setCommandName("MOVE");
    legacy.setCommandText("move north");
    legacy.setSanitizedCommandText("move north");
    legacy.setExecutionOutcome("ACCEPTED");
    legacy.setGameplayResult("PENDING");
    legacy.setAcceptedAt(command.getAcceptedAt().plusMillis(1));
    legacy.setPlayableStateScope("");
    legacy.setWorldSlug("");
    legacy.setRealmSlug("");
    var storedLegacy = commands.save(legacy);
    assertThat(
            commands.findAcceptedButUnstagedPage(
                command.getAcceptedAt().plusSeconds(1), null, 0L, 100))
        .extracting(GameplayCommand::getId)
        .contains(storedLegacy.getId())
        .doesNotContain(command.getId());
    assertThat(
            commands.lockAcceptedCommandForStaging(
                command.getTenantId(),
                command.getGameInstanceId(),
                command.getCommandId(),
                command.getCommandText(),
                command.isRequiresSoloTick()))
        .isFalse();
    assertThat(
            commands.lockAcceptedCommandForStaging(
                storedLegacy.getTenantId(),
                storedLegacy.getGameInstanceId(),
                storedLegacy.getCommandId(),
                storedLegacy.getCommandText(),
                storedLegacy.isRequiresSoloTick()))
        .isTrue();
    assertThat(
            commands.markAcceptedCommandStaged(
                storedLegacy.getTenantId(),
                storedLegacy.getGameInstanceId(),
                storedLegacy.getCommandId(),
                storedLegacy.getAcceptedAt().plusMillis(1)))
        .isTrue();
    assertThat(batches.read(owner).active()).isEqualTo(prepared);

    assertThatThrownBy(
            () -> dsl.execute("DELETE FROM gameplay_command WHERE id = ?", command.getId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    var receipt =
        new CanonicalMovementRootRepository.WorldReceipt(
            prepared.effectId(), prepared.requestDigest(), 102, 5);
    assertThatThrownBy(() -> batches.commit(owner, prepared, plan, receipt))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> batches.markCleared(owner, prepared))
        .isInstanceOf(IllegalStateException.class);
    var wrongOwner =
        new CanonicalMovementBatchRepository.Owner(
            owner.tenantId(),
            owner.gameInstanceId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            "0".repeat(64),
            owner.ownerService(),
            owner.ownerInstanceId());
    assertThatThrownBy(() -> batches.read(wrongOwner)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            dsl.execute(
                "UPDATE game_session_canonical_movement_batch SET state='STAGED' WHERE batch_id=?",
                prepared.batchId()))
        .isInstanceOf(org.jooq.exception.DataAccessException.class);
    var stage = batches.markStaged(owner, prepared);
    assertThat(stage.advanced()).isTrue();
    var staged = stage.batch();
    assertThat(batches.markStaged(owner, prepared).advanced()).isFalse();
    assertThat(staged.state()).isEqualTo(CanonicalMovementBatchRepository.State.STAGED);
    assertThat(
            dsl.fetchSingle(
                    "SELECT execution_outcome FROM gameplay_command WHERE id = ?", command.getId())
                .get(0, String.class))
        .isEqualTo("STAGED");
    var wrongReceipt =
        new CanonicalMovementRootRepository.WorldReceipt(
            prepared.effectId(), prepared.requestDigest(), 103, 5);
    assertThatThrownBy(() -> batches.commit(owner, staged, plan, wrongReceipt))
        .isInstanceOf(IllegalStateException.class);
    assertThat(roots.readRetained(plan).orElseThrow().applied()).isFalse();
    assertThat(batches.read(owner).lastCommittedTickId()).isEqualTo(-1L);
    var committed = batches.commit(owner, staged, plan, receipt);
    assertThat(committed.state()).isEqualTo(CanonicalMovementBatchRepository.State.COMMITTED);
    assertThat(
            dsl.fetchSingle(
                    "SELECT execution_outcome FROM gameplay_command WHERE id = ?", command.getId())
                .get(0, String.class))
        .isEqualTo("APPLIED");
    assertThat(roots.readRetained(plan).orElseThrow().applied()).isTrue();
    var snapshot = batches.read(owner);
    assertThat(snapshot.lastCommittedTickId()).isZero();
    assertThat(snapshot.lastCommittedBatchId()).isEqualTo(prepared.batchId());
    assertThat(snapshot.active()).isEqualTo(committed);
    assertThat(snapshot.owner()).isEqualTo(owner);
    assertThat(snapshot.lastCommitted()).isEqualTo(committed);
    assertThatThrownBy(
            () -> batches.prepare(owner, planningSnapshot, plan, ref, command.getCommandText()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(batches.commit(owner, staged, plan, receipt)).isEqualTo(committed);
    // The actual Redis owner must prove this cleanup outside this isolated database test.
    batches.markCleared(owner, committed);
    batches.markCleared(owner, committed);
    var cleared = batches.read(owner);
    assertThat(cleared.active()).isNull();
    assertThat(cleared.lastCommitted().cleared()).isTrue();
    assertThat(cleared.lastCommitted().requestDigest()).isEqualTo(plan.digest());
    assertThat(batches.readRetained(owner, plan, ref)).isEqualTo(cleared.lastCommitted());
    assertThatThrownBy(
            () -> batches.prepare(owner, planningSnapshot, plan, ref, command.getCommandText()))
        .isInstanceOf(IllegalStateException.class);

    // A second independently accepted command could have planned before the
    // first command committed and cleared. Its old watermark cannot reserve
    // a fresh effect even though the active slot is now empty.
    var next = new GameplayCommand();
    next.setCommandId("move-" + UUID.randomUUID());
    next.setCommandName(command.getCommandName());
    next.setCommandText(command.getCommandText());
    next.setSanitizedCommandText(command.getSanitizedCommandText());
    next.setTenantId(command.getTenantId());
    next.setGameInstanceId(command.getGameInstanceId());
    next.setSessionId(command.getSessionId());
    next.setAccountUuid(command.getAccountUuid());
    next.setRegionId(command.getRegionId());
    next.setRegionEpoch(command.getRegionEpoch());
    next.setPlayableStateScope(command.getPlayableStateScope());
    next.setWorldSlug(command.getWorldSlug());
    next.setRealmSlug(command.getRealmSlug());
    next.setPointerVersion(command.getPointerVersion());
    next.setExecutionOutcome("ACCEPTED");
    next.setGameplayResult("PENDING");
    next.setAcceptedAt(command.getAcceptedAt().plusMillis(1));
    next.setOriginalMoveTransitionId(transitionId);
    next.setOriginalMoveFinalSessionSha256(sessionSha256);
    var nextCommand = commands.save(next);
    var nextRef =
        new CanonicalMovementBatchRepository.CommandRef(
            nextCommand.getId(), transitionId, sessionSha256);
    var stalePlan =
        new CanonicalMovementPlan(
            owner.tenantId(),
            owner.gameInstanceId(),
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            nextCommand.getCommandId(),
            101,
            4,
            102);
    assertThatThrownBy(() ->
            batches.prepare(
                owner, planningSnapshot, stalePlan, nextRef, nextCommand.getCommandText()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(roots.readRetained(stalePlan)).isEmpty();
    assertThat(batches.read(owner)).isEqualTo(cleared);
    assertThat(
            commands
                .findByTenantIdAndGameInstanceIdAndCommandId(
                    nextCommand.getTenantId(),
                    nextCommand.getGameInstanceId(),
                    nextCommand.getCommandId())
                .orElseThrow()
                .getExecutionOutcome())
        .isEqualTo("ACCEPTED");

    var replanned =
        new CanonicalMovementPlan(
            owner.tenantId(),
            owner.gameInstanceId(),
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            nextCommand.getCommandId(),
            102,
            5,
            103);
    var nextPrepared =
        batches.prepare(owner, cleared, replanned, nextRef, nextCommand.getCommandText());
    assertThat(nextPrepared.tickId()).isEqualTo(1L);
    var nextStaged = batches.markStaged(owner, nextPrepared).batch();
    var nextReceipt =
        new CanonicalMovementRootRepository.WorldReceipt(
            nextPrepared.effectId(), nextPrepared.requestDigest(), 103, 6);
    var nextCommitted = batches.commit(owner, nextStaged, replanned, nextReceipt);
    batches.markCleared(owner, nextCommitted);
    assertThat(batches.read(owner).active()).isNull();
    assertLogoutCommittedDuringSelectionRefusesTheBatch(identity, owner, next, ref);
  }

  private void assertLogoutCommittedDuringSelectionRefusesTheBatch(
      CanonicalGameplayBindingIdentity identity,
      CanonicalMovementBatchRepository.Owner owner,
      GameplayCommand template,
      CanonicalMovementBatchRepository.CommandRef original)
      throws Exception {
    var dsl = fixture.dsl();
    var batches = new CanonicalMovementBatchRepository(dsl);
    template.setCommandId("move-" + UUID.randomUUID());
    template.setAcceptedAt(template.getAcceptedAt().plusMillis(1));
    var command = new GameplayCommandRepository(dsl).save(template);
    var ref =
        new CanonicalMovementBatchRepository.CommandRef(
            command.getId(), original.transitionId(), original.finalSessionSha256());
    var plan =
        new CanonicalMovementPlan(
            owner.tenantId(),
            owner.gameInstanceId(),
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId(),
            owner.regionId(),
            owner.regionEpoch(),
            owner.executorFence(),
            command.getCommandId(),
            103,
            6,
            104);
    var planningSnapshot = batches.read(owner);
    String schema = dsl.fetchSingle("SELECT current_schema()").get(0, String.class);
    try (var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        var blocker =
            java.sql.DriverManager.getConnection(
                databaseSettings().url(),
                databaseSettings().username(),
                databaseSettings().password())) {
      blocker.setSchema(schema);
      blocker.setAutoCommit(false);
      var held = DSL.using(blocker, SQLDialect.POSTGRES);
      int blockerPid = held.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      held.fetchSingle("SELECT id FROM gameplay_command WHERE id = ? FOR UPDATE", command.getId());
      var selection =
          worker.submit(
              () -> batches.prepare(owner, planningSnapshot, plan, ref, command.getCommandText()));
      long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (dsl.fetchOne(
              "SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))", blockerPid)
          == null) {
        assertThat(selection.isDone()).isFalse();
        assertThat(System.nanoTime()).isLessThan(waitUntil);
        Thread.sleep(10);
      }
      // The selection statement took its snapshot before this logout committed.
      assertThat(
              dsl.execute(
                  """
                  INSERT INTO game_session_original_new_admitted_logout_intent
                      (logout_id, execution_digest, transition_id, binding_generation,
                       original_final_session_sha256, original_session_sha1)
                  SELECT ?, original_new_capacity_execution_digest, transition_id,
                         candidate_binding_generation, original_new_final_session_sha256, ?
                  FROM game_session_canonical_binding_transition WHERE transition_id = ?
                  """,
                  UUID.randomUUID(),
                  "0".repeat(40),
                  ref.transitionId()))
          .isEqualTo(1);
      blocker.rollback();
      assertThatThrownBy(() -> selection.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
    }
    assertThat(new CanonicalMovementRootRepository(dsl).readRetained(plan)).isEmpty();
    assertThat(batches.read(owner)).isEqualTo(planningSnapshot);
  }

  @Test
  void alreadyPresentAccountProjectionFinalizesAndReadsWithItsOriginalRevision() throws Exception {
    var prepared = inventory.readProvisionalCasEvidence(fixture.transitionId());
    String member = CanonicalGameplayAccountIndexMember.of(prepared.candidate()).value();
    byte[] key = ascii("session:game:index:account:" + decision.candidate().accountId());
    assertThat(admin.sadd(key, ascii(member))).isEqualTo(1L);
    assertThat(admin.sismember(key, ascii(member))).isTrue();
    var projection = inventory.markCandidateAccountIndexPresent(prepared, member);
    repairAccountMember();
    var repair =
        fixture
            .dsl()
            .fetchSingle(
                "SELECT original_projection_state, original_projection_member,"
                    + " original_projection_inventory_revision FROM"
                    + " game_session_canonical_account_member_repair_operation WHERE transition_id"
                    + " = ?",
                fixture.transitionId());
    assertThat(repair.get("original_projection_state", String.class))
        .isEqualTo("PRESENT_AWAITING_COVERAGE");
    assertThat(repair.get("original_projection_member", String.class)).isEqualTo(member);
    assertThat(
            repair
                .get("original_projection_inventory_revision", java.math.BigDecimal.class)
                .toBigIntegerExact())
        .isEqualTo(projection.projectionInventoryRevision());
    assertSameNativeCandidateFinalizesCommitsReadsAndRecoversExactTimesAndRows();
  }

  @Test
  void accountProjectionObservedAfterRepairFreezeFinalizesAndReads() throws Exception {
    var prepared = inventory.readProvisionalCasEvidence(fixture.transitionId());
    String member = CanonicalGameplayAccountIndexMember.of(prepared.candidate()).value();
    var frozen = inventory.beginAccountMemberRepair(fixture.transitionId());
    assertThat(frozen.originalObligation().projectionInventoryRevision()).isNull();
    byte[] key = ascii("session:game:index:account:" + decision.candidate().accountId());
    assertThat(admin.sadd(key, ascii(member))).isEqualTo(1L);
    var projection = inventory.markCandidateAccountIndexPresent(prepared, member);
    assertThat(projection.projectionInventoryRevision())
        .isGreaterThan(frozen.inventorySnapshotRevision());
    assertThat(inventory.beginAccountMemberRepair(fixture.transitionId())).isEqualTo(frozen);

    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      assertThat(inventory.commitOriginalNewFinalAdmission(actual).status())
          .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
      var readback = reader().readActualOriginalFinalAdmission(credential.selector(), "test");
      assertThat(readback.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
      assertThat(readback.canonicalSessionSha256()).isEqualTo(actual.finalSessionSha256());
    }
  }

  private void assertSameNativeCandidateFinalizesCommitsReadsAndRecoversExactTimesAndRows()
      throws Exception {
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    // World canonical region identity and its operational runtime projection are distinct.
    assertThat(source.regionAcknowledgement().canonicalRegionId())
        .isNotEqualTo(source.candidate().bindingIdentity().regionId());
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      assertThat(credential.boundJti().toString()).isNotEqualTo(credential.initialLoginJti());
      assertThat(new String(template.finalCasTemplateBytes(), StandardCharsets.UTF_8))
          .doesNotContain(credential.jwt())
          .contains("__ORIGINAL_NEW_ADMISSION_AT_MS__");
      assertThat(admin.get(ascii(installation.sessionKey())))
          .containsExactly(actual.exactCanonicalBytes());
      try (var provisionalReplay =
          finalOwner()
              .finalizeOriginalNewOnce(
                  inventory.readOriginalNewFinalAdmissionSource(decision),
                  template,
                  accountOpen,
                  issuerOpen,
                  controlledCapacity,
                  deadline())) {
        assertThat(provisionalReplay.exactCanonicalBytes())
            .containsExactly(actual.exactCanonicalBytes());
        assertThat(provisionalReplay.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
        assertThat(provisionalReplay.continuityExpiresAtMillis())
            .isEqualTo(actual.continuityExpiresAtMillis());
      }
      String beforeCommitRows = sqlImage();
      assertThatThrownBy(
              () -> reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Original NEW transition is not final-readable");
      assertThat(sqlImage()).isEqualTo(beforeCommitRows);
      // The native issuer receipt already exists, but provisional physical final readback is
      // insufficient to settle the issuer obligation before its matching SQL final commit.
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_issuer_index_obligation SET status"
                          + " = 'ACKNOWLEDGED', inventory_revision = inventory_revision + 1"
                          + " WHERE transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_issuer_obligation_source",
                  "Final issuer obligation requires matching committed original NEW and native"
                      + " acknowledgement"));
      assertThat(sqlImage()).isEqualTo(beforeCommitRows);
      // SQL cannot terminalize the genuine provisional source without its complete receipt.
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_transition SET status ="
                          + " 'COMMITTED', inventory_revision = inventory_revision + 1 WHERE"
                          + " transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_binding_runtime_fence_terminal_owner_required",
                  "A lease-bound runtime fence cannot be released without definitive first-NEW"
                      + " Account abort evidence"));
      assertThat(sqlImage()).isEqualTo(beforeCommitRows);
      // Even genuine final readback values cannot authorize changing the original source.
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_transition SET status ="
                          + " 'COMMITTED', inventory_revision = inventory_revision + 1,"
                          + " original_new_final_session_sha256 = ?,"
                          + " original_new_admission_at_ms = ?,"
                          + " original_new_continuity_expires_at_ms = ?,"
                          + " original_new_session_duration_ms = ?,"
                          + " candidate_account_index_fence = ? WHERE transition_id = ?",
                      actual.finalSessionSha256(),
                      actual.admissionAtMillis(),
                      actual.continuityExpiresAtMillis(),
                      actual.canonicalSessionDurationMillis(),
                      UUID.randomUUID(),
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_final_transition_source_immutable",
                  "Original NEW final commit cannot change its original transition source"));
      assertThat(sqlImage()).isEqualTo(beforeCommitRows);
      // The pending source fences the actual runtime writer, so a stopped precommit row cannot
      // be produced through this fixture without bypassing the existing owner guard.
      String runningRuntime =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT to_jsonb(runtime)::text FROM game_instances runtime WHERE"
                      + " game_instance_uuid = ?",
                  decision.candidate().gameInstanceId())
              .get(0, String.class);
      assertThatThrownBy(fixture::stopRuntime)
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_binding_runtime_row_mutation_fenced",
                  "Game Instance runtime row is fenced by an unresolved lease-bound binding"
                      + " decision"));
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT to_jsonb(runtime)::text FROM game_instances runtime WHERE"
                          + " game_instance_uuid = ?",
                      decision.candidate().gameInstanceId())
                  .get(0, String.class))
          .isEqualTo(runningRuntime);
      assertThat(sqlImage()).isEqualTo(beforeCommitRows);
      assertThat(admin.get(ascii(installation.sessionKey())))
          .containsExactly(actual.exactCanonicalBytes());
      // Advance the global clock through a separate actual SQL owner, not a fabricated revision.
      fixture.prepareOtherControllerNew("unrelated-before-final-commit");
      assertThat(inventory.commitOriginalNewFinalAdmission(actual).status())
          .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
      assertCommittedTopologyReadsWithoutWaitingOnTheInventoryClock(source);
      var committedInventory = inventory.readSnapshot();
      var committedIssuerObligation =
          committedInventory.issuerIndexObligations().stream()
              .filter(obligation -> obligation.transitionId().equals(fixture.transitionId()))
              .findFirst()
              .orElseThrow();
      var committedReservation =
          committedInventory.reservations().stream()
              .filter(reservation -> reservation.transitionId().equals(fixture.transitionId()))
              .findFirst()
              .orElseThrow();
      assertThat(committedIssuerObligation.transitionId()).isEqualTo(fixture.transitionId());
      assertThat(committedIssuerObligation.bindingRef())
          .isEqualTo(decision.candidate().bindingRef());
      assertThat(committedIssuerObligation.bindingGeneration())
          .isEqualTo(source.candidate().transition().bindingGeneration());
      assertThat(committedIssuerObligation.reservationId())
          .isEqualTo(committedReservation.reservationId());
      assertThat(committedIssuerObligation.status())
          .isEqualTo(CanonicalGameplayBindingIssuerIndexObligation.Status.ACKNOWLEDGED);
      assertThat(committedIssuerObligation.localReleaseOperationId()).isNull();
      assertThat(committedIssuerObligation.inventoryRevision())
          .isEqualTo(committedInventory.inventoryRevision());
      assertThatThrownBy(() ->
              new CanonicalGameplayBindingIssuerIndexObligation(
                  committedIssuerObligation.transitionId(),
                  committedIssuerObligation.bindingRef(),
                  committedIssuerObligation.bindingGeneration(),
                  committedIssuerObligation.reservationId(),
                  CanonicalGameplayBindingIssuerIndexObligation.Status.ACKNOWLEDGED,
                  committedIssuerObligation.inventoryRevision(),
                  UUID.randomUUID()))
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage("Issuer release linkage must match its obligation status");
      assertThatThrownBy(() ->
              new CanonicalGameplayBindingIssuerIndexObligation(
                  committedIssuerObligation.transitionId(),
                  committedIssuerObligation.bindingRef(),
                  committedIssuerObligation.bindingGeneration(),
                  committedIssuerObligation.reservationId(),
                  CanonicalGameplayBindingIssuerIndexObligation.Status.RELEASED,
                  committedIssuerObligation.inventoryRevision(),
                  null))
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage("Issuer release linkage must match its obligation status");
      var committedSource = inventory.readOriginalNewFinalAdmissionSource(decision);
      var committedTransition =
          committedInventory.transitions().stream()
              .filter(transition -> transition.transitionId().equals(fixture.transitionId()))
              .findFirst()
              .orElseThrow();
      assertThat(committedTransition.status())
          .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
      assertThat(committedSource.finalReceipt()).isPresent();
      var committedReceipt = committedSource.finalReceipt().orElseThrow();
      assertThat(committedReceipt.finalSessionSha256()).isEqualTo(actual.finalSessionSha256());
      assertThat(committedReceipt.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
      assertThat(committedReceipt.continuityExpiresAtMillis())
          .isEqualTo(actual.continuityExpiresAtMillis());
      assertThat(committedReceipt.sessionDurationMillis())
          .isEqualTo(actual.canonicalSessionDurationMillis());
      assertThat(committedSource.regionAcknowledgement().inventoryRevision())
          .isGreaterThan(
              source.regionAcknowledgement().inventoryRevision().add(java.math.BigInteger.ONE));
      assertThat(
              CanonicalGameplayOriginalNewFinalAdmissionCoordinator.sameRegionAcknowledgement(
                  source.regionAcknowledgement(), committedSource.regionAcknowledgement(), true))
          .isTrue();
      assertThat(
              CanonicalGameplayOriginalNewFinalAdmissionCoordinator.sameRegionAcknowledgement(
                  source.regionAcknowledgement(), committedSource.regionAcknowledgement(), false))
          .isFalse();
      // Inspect the production cohort query independently of the migration-test projections.
      // The real committed receipt must remain material in the captured transition source.
      var persistedReceipt =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT original_new_final_session_sha256, original_new_admission_at_ms,"
                      + " original_new_continuity_expires_at_ms, original_new_session_duration_ms,"
                      + " original_new_capacity_execution_digest"
                      + " FROM game_session_canonical_binding_transition WHERE transition_id = ?",
                  fixture.transitionId());
      assertThat(persistedReceipt.get("original_new_capacity_execution_digest", String.class))
          .isEqualTo(controlledCapacity.digest());
      assertThat(persistedReceipt.get("original_new_final_session_sha256", String.class))
          .isEqualTo(actual.finalSessionSha256());
      assertThat(persistedReceipt.get("original_new_admission_at_ms", Long.class))
          .isEqualTo(actual.admissionAtMillis());
      assertThat(persistedReceipt.get("original_new_continuity_expires_at_ms", Long.class))
          .isEqualTo(actual.continuityExpiresAtMillis());
      assertThat(persistedReceipt.get("original_new_session_duration_ms", Long.class))
          .isEqualTo(actual.canonicalSessionDurationMillis());
      var revision =
          fixture
              .dsl()
              .fetchSingle(
                  "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                      + " WHERE singleton_id = 1")
              .get(0, java.math.BigDecimal.class);
      var cohortTransition =
          fixture
              .dsl()
              .fetch(
                  CanonicalGameplayIssuerCohortSql.cohortSql(),
                  CanonicalGameplayIssuerCohortSql.cohortBindings(
                      decision.candidate().issuerId(), revision))
              .stream()
              .filter(row ->
                  "TRANSITION".equals(row.get("source_kind", String.class))
                      && fixture
                          .transitionId()
                          .toString()
                          .equals(row.get("source_key", String.class)))
              .findFirst()
              .orElseThrow();
      var capturedTransition =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .readTree(cohortTransition.get("source_row_json", String.class));
      for (String field :
          List.of(
              "original_new_final_session_sha256",
              "original_new_admission_at_ms",
              "original_new_continuity_expires_at_ms",
              "original_new_session_duration_ms",
              "original_new_capacity_execution_digest")) {
        assertThat(capturedTransition.hasNonNull(field))
            .as("material final receipt field %s", field)
            .isTrue();
        assertThat(capturedTransition.get(field).asText())
            .isEqualTo(
                java.util.Objects.requireNonNull(
                        persistedReceipt.get(field), "Persisted final receipt field " + field)
                    .toString());
      }
      var first = reader().readActualOriginalFinalAdmission(credential.selector(), "test");
      assertThat(first.admissionAtMillis()).isEqualTo(actual.admissionAtMillis());
      assertThat(first.continuityExpiresAtMillis()).isEqualTo(actual.continuityExpiresAtMillis());
      assertThat(first.canonicalSessionSha256()).isEqualTo(actual.finalSessionSha256());
      assertThat(first.actualAnchors().rebindHandleSha256())
          .isEqualTo(credential.selector().rebindHandleSha256());
      String rows = sqlImage();
      Map<String, String> physicalBeforeOrdinaryRead = physicalImage();
      var ordinary = reader().readOrdinaryAdmission(credential.selector(), "test");
      assertThat(ordinary.result()).isEqualTo(first);
      assertThat(ordinary.identity()).isEqualTo(source.candidate().bindingIdentity());
      assertThat(ordinary.identity().sessionId())
          .isEqualTo(first.actualAnchors().sessionId().toString());
      assertThat(sqlImage()).isEqualTo(rows);
      assertThat(physicalImage()).isEqualTo(physicalBeforeOrdinaryRead);
      assertThat(
              fixture
                  .dsl()
                  .fetchSingle(
                      "SELECT status FROM game_session_canonical_binding_issuer_index_obligation"
                          + " WHERE transition_id = ?",
                      fixture.transitionId())
                  .get(0, String.class))
          .isEqualTo("ACKNOWLEDGED");
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_issuer_index_obligation SET status"
                          + " = 'REQUIRED' WHERE transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_issuer_obligation_retained",
                  "Final original NEW issuer acknowledgement is retained and immutable"));
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_issuer_binding_local_acknowledgement"
                          + " SET acknowledgement_generation = acknowledgement_generation + 1"
                          + " WHERE transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure, "23514", null, "issuer binding-local acknowledgements are immutable"));
      assertThat(sqlImage()).isEqualTo(rows);
      // Once committed, the actual receipt and every original transition field remain immutable.
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_transition SET"
                          + " candidate_account_index_fence = ? WHERE transition_id = ?",
                      UUID.randomUUID(),
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_final_terminal_source_immutable",
                  "Committed original NEW final source is immutable"));
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_transition SET"
                          + " original_new_final_session_sha256 = NULL,"
                          + " original_new_admission_at_ms = NULL,"
                          + " original_new_continuity_expires_at_ms = NULL,"
                          + " original_new_session_duration_ms = NULL WHERE transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_final_terminal_source_immutable",
                  "Committed original NEW final source is immutable"));
      assertThatThrownBy(() ->
              fixture
                  .dsl()
                  .execute(
                      "UPDATE game_session_canonical_binding_transition SET inventory_revision"
                          + " = inventory_revision - 1 WHERE transition_id = ?",
                      fixture.transitionId()))
          .isInstanceOf(org.jooq.exception.DataAccessException.class)
          .satisfies(failure ->
              assertGuardRefusal(
                  failure,
                  "23514",
                  "gs_original_new_final_terminal_source_immutable",
                  "Committed original NEW final source is immutable"));
      assertThat(sqlImage()).isEqualTo(rows);
      Map<String, String> physical = physicalImage();
      assertThatThrownBy(() ->
              reader().readActualOriginalFinalAdmission(credential.wrongTokenSelector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage(
              "Finalized session authentication values differ from Account's original anchors");
      assertThatThrownBy(
              () -> reader().readOrdinaryAdmission(credential.wrongTokenSelector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage(
              "Finalized session authentication values differ from Account's original anchors");
      assertThat(sqlImage()).isEqualTo(rows);
      assertThat(physicalImage()).isEqualTo(physical);
      var recoveredInventory = new CanonicalGameplayBindingInventoryRepository(fixture.dsl());
      var recoveredSnapshot = recoveredInventory.readSnapshot();
      assertThat(recoveredSnapshot.issuerIndexObligations()).contains(committedIssuerObligation);
      var recoveredSource = recoveredInventory.readOriginalNewFinalAdmissionSource(decision);
      assertThat(recoveredSource.transitionStatus())
          .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
      assertThat(recoveredSource.finalReceipt()).isPresent();
      try (var replay =
          finalOwner()
              .finalizeOriginalNewOnce(
                  recoveredSource,
                  template,
                  accountOpen,
                  issuerOpen,
                  controlledCapacity,
                  deadline())) {
        assertThat(replay.exactCanonicalBytes()).containsExactly(actual.exactCanonicalBytes());
        assertThat(recoveredInventory.commitOriginalNewFinalAdmission(replay).status())
            .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
      }
      assertThat(reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isEqualTo(first);
      assertThat(reader().readOrdinaryAdmission(credential.selector(), "test")).isEqualTo(ordinary);
      assertThat(sqlImage()).isEqualTo(rows);
      assertThat(physicalImage()).isEqualTo(physical);
    }
  }

  private void assertCommittedTopologyReadsWithoutWaitingOnTheInventoryClock(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource original)
      throws Exception {
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    try (var blocker =
        java.sql.DriverManager.getConnection(
            databaseSettings().url(),
            databaseSettings().username(),
            databaseSettings().password())) {
      blocker.setSchema(schema);
      blocker.setAutoCommit(false);
      var worker = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
      var physicalRelease = new AtomicReference<java.util.concurrent.CompletableFuture<?>>();
      try (AutoCloseable drainTopologyRead =
              () -> {
                try {
                  blocker.rollback();
                } finally {
                  worker.shutdownNow();
                  try {
                    assertThat(worker.awaitTermination(5, TimeUnit.SECONDS))
                        .as("committed topology reader exits before fixture teardown")
                        .isTrue();
                  } finally {
                    var released = physicalRelease.get();
                    if (released != null) released.get(5, TimeUnit.SECONDS);
                  }
                }
              };
          var statement = blocker.createStatement()) {
        statement
            .executeQuery(
                "SELECT inventory_revision FROM game_session_canonical_binding_inventory_clock"
                    + " WHERE singleton_id=1 FOR UPDATE")
            .close();
        var pending =
            worker.submit(() ->
                inventory.withinTransferRead(
                    CLOCK,
                    deadline(),
                    repository -> {
                      var budget = ReflectionTestUtils.getField(repository, "budget");
                      physicalRelease.set(
                          (java.util.concurrent.CompletableFuture<?>)
                              ReflectionTestUtils.getField(budget, "physicallyReleased"));
                      return repository.readRegionTransferOriginalSource(
                          fixture.transitionId(), original);
                    }));
        var observed = pending.get(6, TimeUnit.SECONDS);
        assertThat(observed.transitionStatus())
            .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
        assertThat(observed.finalReceipt()).isPresent();
        assertThat(physicalRelease.get()).isNotNull();
        physicalRelease.get().get(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  void genuineAccountAndIssuerAcknowledgementsCannotSubstituteForMissingRegionAcknowledgement()
      throws Exception {
    repairAccountMember();
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    // Reach the specific missing-region guard after another real inventory mutation.
    fixture.prepareOtherControllerNew("unrelated-before-missing-region-read");
    String rows = sqlImage();
    Map<String, String> physical = physicalImage();
    assertThatThrownBy(() -> inventory.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage("Original NEW region acknowledgement differs from its controller");
    var recovered = new CanonicalGameplayBindingInventoryRepository(fixture.dsl());
    assertThatThrownBy(() -> recovered.readOriginalNewFinalAdmissionSource(decision))
        .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
        .hasMessage("Original NEW region acknowledgement differs from its controller");
    assertThat(sqlImage()).isEqualTo(rows);
    assertThat(physicalImage()).isEqualTo(physical);
    bridge();
    assertThat(recovered.readOriginalNewFinalAdmissionSource(decision).transitionStatus())
        .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL);
  }

  @Test
  void missingOrChangedIndexesAndBarriersNeverRecreateCommittedPostimagesOrExtendTimes()
      throws Exception {
    repairAccountMember();
    bridge();
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      inventory.commitOriginalNewFinalAdmission(actual);
      var committed = inventory.readOriginalNewFinalAdmissionSource(decision);
      byte[] finalBytes = actual.exactCanonicalBytes();
      String rows = sqlImage();
      for (String key :
          List.of(
              installation.characterIndexKey(),
              installation.accountTenantIndexKey(),
              installation.tenantIndexKey(),
              accountOpen.key(),
              issuerKey(issuerOpen))) {
        byte[] retained = admin.dump(ascii(key));
        admin.del(ascii(key));
        assertThatThrownBy(() ->
                finalOwner()
                    .finalizeOriginalNewOnce(
                        committed,
                        template,
                        accountOpen,
                        issuerOpen,
                        controlledCapacity,
                        deadline()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW final admission Redis readback is unavailable");
        assertThat(admin.exists(ascii(key))).isZero();
        assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(finalBytes);
        assertThat(sqlImage()).isEqualTo(rows);
        admin.restore(ascii(key), 0L, retained);
      }
      admin.hset(ascii(accountOpen.key()), ascii("state"), ascii("CLOSED"));
      assertThatThrownBy(() ->
              finalOwner()
                  .finalizeOriginalNewOnce(
                      committed, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW final admission Redis readback is unavailable");
      assertThat(admin.hget(ascii(accountOpen.key()), ascii("state")))
          .containsExactly(ascii("CLOSED"));
      assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(finalBytes);
      assertThat(sqlImage()).isEqualTo(rows);
      admin.flushdb();
      assertThatThrownBy(() ->
              finalOwner()
                  .finalizeOriginalNewOnce(
                      committed, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW final admission Redis readback is unavailable");
      assertThatThrownBy(
              () -> reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Finalized canonical session is absent, non-string, or expiring");
      assertThat(admin.dbsize()).isZero();
      assertThat(sqlImage()).isEqualTo(rows);
    }
  }

  @Test
  void provisionalFinalCasRefusesMissingIndexesAndChangedBarriersWithoutAdmission()
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template()) {
      String rows = sqlImage();
      byte[] candidateBytes = installation.exactCandidateBytes();
      for (String key :
          List.of(
              installation.characterIndexKey(),
              installation.accountTenantIndexKey(),
              installation.tenantIndexKey(),
              accountOpen.key(),
              issuerKey(issuerOpen))) {
        byte[] retained = admin.dump(ascii(key));
        admin.del(ascii(key));
        assertThatThrownBy(() ->
                finalOwner()
                    .finalizeOriginalNewOnce(
                        source, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Original NEW final admission Redis readback is unavailable");
        assertThat(admin.exists(ascii(key))).isZero();
        assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(candidateBytes);
        assertThat(sqlImage()).isEqualTo(rows);
        admin.restore(ascii(key), 0L, retained);
      }
      admin.hset(ascii(issuerKey(issuerOpen)), ascii("state"), ascii("CLOSED"));
      assertThatThrownBy(() ->
              finalOwner()
                  .finalizeOriginalNewOnce(
                      source, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW final admission Redis readback is unavailable");
      assertThat(admin.hget(ascii(issuerKey(issuerOpen)), ascii("state")))
          .containsExactly(ascii("CLOSED"));
      assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(candidateBytes);
      assertThat(sqlImage()).isEqualTo(rows);
      fixture.moveIssuerSourceCheckpoint();
      assertThatThrownBy(this::issuerOpen)
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Issuer tenant admission barrier is unavailable");
      assertThat(sqlImage()).isEqualTo(rows);
      assertThatThrownBy(
              () -> reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Original NEW transition is not final-readable");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void boundedMovementAdmissionEndsWhileTableOrConnectionPoolRemainsBlocked(boolean exhaustPool)
      throws Exception {
    String schema = fixture.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    var released = new java.util.concurrent.CountDownLatch(1);
    try (var pool = new HikariDataSource();
        var blocker =
            java.sql.DriverManager.getConnection(
                databaseSettings().url(),
                databaseSettings().username(),
                databaseSettings().password())) {
      pool.setPoolName("movement-admission-" + UUID.randomUUID());
      pool.setJdbcUrl(databaseSettings().url());
      pool.setUsername(databaseSettings().username());
      pool.setPassword(databaseSettings().password());
      pool.setSchema(schema);
      pool.setMaximumPoolSize(1);
      pool.setMinimumIdle(1);
      // Warm the actual pool before the caller starts its operation deadline.
      try (var warm = pool.getConnection()) {
        assertThat(warm.isClosed()).isFalse();
      }
      var sql = DSL.using(new TransactionAwareDataSourceProxy(pool), SQLDialect.POSTGRES);
      var boundedReader =
          new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
              sql,
              ownerClient,
              new CanonicalGameplayTenantGameplayTagRepository(sql, "test", 1),
              "test",
              CLOCK);
      blocker.setSchema(schema);
      blocker.setAutoCommit(false);
      try (var pinned = exhaustPool ? pool.getConnection() : null) {
        if (!exhaustPool) {
          try (var statement = blocker.createStatement()) {
            statement.execute(
                "LOCK TABLE game_session_canonical_binding_transition IN ACCESS EXCLUSIVE MODE");
          }
        }
        Clock operationClock = Clock.systemUTC();
        long started = System.nanoTime();
        var movementDeadline =
            OperationDeadline.start(operationClock, operationClock.millis() + 1000L);
        assertThatThrownBy(() ->
                CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
                    operationClock,
                    movementDeadline,
                    budget ->
                        boundedReader.readMovementBinding(
                            fixture.transitionId(), "test", "a".repeat(64), budget),
                    released::countDown))
            .isInstanceOf(RuntimeException.class);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isBetween(500L, 2500L);
        // The caller returned before releasing either actual blocker. Late resources remain
        // owned by the existing budget until the capped worker has physically finished.
      } finally {
        blocker.rollback();
      }
      assertThat(released.await(10, TimeUnit.SECONDS)).isTrue();
      try (var loan = pool.getConnection()) {
        assertThat(loan.isClosed()).isFalse();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retainedRevisionAdvanceAcrossPhysicalReadIsUnavailableAndRetryCanRead(boolean ordinaryRead)
      throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      inventory.commitOriginalNewFinalAdmission(actual);
      var assignment = tags.assignmentForTransition(fixture.transitionId());
      CanonicalGameplayTenantGameplayTagRepository racingTags = mock();
      // Controlled race injection after the first SQL snapshot and before the actual Redis read.
      // Advance retained accounting only, through the installed PostgreSQL guards. The immutable
      // original candidate, receipt and persisted tag assignment retain their exact values.
      when(racingTags.assignmentForTransition(fixture.transitionId()))
          .thenAnswer(ignored -> {
            fixture
                .dsl()
                .transaction(configuration -> {
                  var tx = org.jooq.impl.DSL.using(configuration);
                  var revision =
                      tx.fetchSingle(
                              "UPDATE game_session_canonical_binding_inventory_clock"
                                  + " SET inventory_revision = inventory_revision + 1"
                                  + " WHERE singleton_id = 1 RETURNING inventory_revision")
                          .get(0, java.math.BigDecimal.class);
                  for (String table :
                      List.of(
                          "game_session_canonical_binding_transition",
                          "game_session_canonical_gameplay_binding_inventory",
                          "game_session_canonical_issuer_partition_reservation")) {
                    assertThat(
                            tx.execute(
                                "UPDATE "
                                    + table
                                    + " SET inventory_revision = ? WHERE transition_id = ?",
                                revision,
                                fixture.transitionId()))
                        .isEqualTo(1);
                  }
                });
            return assignment;
          });
      var racingReader =
          new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
              fixture.dsl(), ownerClient, racingTags, "test", CLOCK);
      Map<String, String> physical = physicalImage();
      assertThatThrownBy(
              () -> {
                if (ordinaryRead) {
                  racingReader.readOrdinaryAdmission(credential.selector(), "test");
                } else {
                  racingReader.readActualOriginalFinalAdmission(credential.selector(), "test");
                }
              })
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW retained SQL source changed during Redis readback");
      String retainedRows = sqlImage();
      assertThat(
              reader()
                  .readActualOriginalFinalAdmission(credential.selector(), "test")
                  .canonicalSessionSha256())
          .isEqualTo(actual.finalSessionSha256());
      var ordinary = reader().readOrdinaryAdmission(credential.selector(), "test");
      assertThat(ordinary.result().canonicalSessionSha256()).isEqualTo(actual.finalSessionSha256());
      assertThat(ordinary.identity()).isEqualTo(source.candidate().bindingIdentity());
      assertThat(sqlImage()).isEqualTo(retainedRows);
      assertThat(physicalImage()).isEqualTo(physical);
    }
  }

  @Test
  void expiredAdmissionRefusesLiveFinalWorkButExactReceiptCanStillBeRetained() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    var expired = Deadline.after(-1, TimeUnit.NANOSECONDS);
    var owner =
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(ownerClient, catalog, CLOCK, tags);
    var finalCommands = new AtomicInteger();
    var recorder =
        new io.lettuce.core.event.command.CommandListener() {
          @Override
          public void commandStarted(io.lettuce.core.event.command.CommandStartedEvent event) {
            if (event.getCommand().getType() == io.lettuce.core.protocol.CommandType.EVALSHA
                && event.getCommand().getArgs().toCommandString().contains("value<FINAL>")) {
              finalCommands.incrementAndGet();
            }
          }
        };
    ownerClient.addListener(recorder);

    try (AutoCloseable removeRecorder = () -> ownerClient.removeListener(recorder);
        var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var bound = template.bindCapacityExecution(controlledCapacity)) {
      var beforeSql = sqlImage();
      var beforeRedis = physicalImage();
      assertThatThrownBy(() ->
              owner.finalizeOriginalNewOnce(
                  source,
                  bound,
                  accountOpen,
                  issuerOpen,
                  controlledCapacity,
                  OperationDeadline.start(CLOCK, deadline()).withLimit(expired),
                  null))
          .isInstanceOf(IllegalStateException.class);
      assertThat(finalCommands).hasValue(0);
      assertThat(sqlImage()).isEqualTo(beforeSql);
      assertThat(physicalImage()).isEqualTo(beforeRedis);

      try (var actual =
          owner.finalizeOriginalNewOnce(
              source, bound, accountOpen, issuerOpen, controlledCapacity, deadline())) {
        assertThat(finalCommands).hasValue(1);
        assertThatThrownBy(() ->
                inventory.commitOriginalNewFinalAdmission(
                    actual, CLOCK, OperationDeadline.start(CLOCK, deadline()).withLimit(expired)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(sqlImage()).isEqualTo(beforeSql);
        assertThat(inventory.commitOriginalNewFinalAdmission(actual).status())
            .isEqualTo(CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);

        var committed = inventory.readOriginalNewFinalAdmissionSource(decision);
        var staleOpen = controlledAccountOpen(CLOCK, expired);
        var retainedSql = sqlImage();
        var retainedRedis = physicalImage();
        assertThat(CLOCK.millis()).isLessThan(staleOpen.expiresAtEpochMillis());
        assertThatThrownBy(() ->
                owner.finalizeOriginalNewOnce(
                    committed, bound, staleOpen, issuerOpen, controlledCapacity, deadline()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(sqlImage()).isEqualTo(retainedSql);
        assertThat(physicalImage()).isEqualTo(retainedRedis);
      }
    }
  }

  @Test
  void changedPersistedSessionCannotRecoverAgainstTheActualCommittedReceipt() throws Exception {
    repairAccountMember();
    bridge();
    var source = inventory.readOriginalNewFinalAdmissionSource(decision);
    var accountOpen = controlledAccountOpen();
    var issuerOpen = issuerOpen();
    try (var credential =
            new CanonicalGameplayOriginalNewFinalAdmissionTestFixture(source.candidate(), CLOCK);
        var template = credential.template();
        var actual =
            finalOwner()
                .finalizeOriginalNewOnce(
                    source, template, accountOpen, issuerOpen, controlledCapacity, deadline())) {
      inventory.commitOriginalNewFinalAdmission(actual);
      var committed =
          new CanonicalGameplayBindingInventoryRepository(fixture.dsl())
              .readOriginalNewFinalAdmissionSource(decision);
      String rows = sqlImage();
      var json = new com.fasterxml.jackson.databind.ObjectMapper();
      var changed =
          (com.fasterxml.jackson.databind.node.ObjectNode)
              json.readTree(actual.exactCanonicalBytes());
      changed.put("admissionAt", Long.toString(actual.admissionAtMillis() + 1L));
      changed.put(
          "continuityBindingExpiresAt", Long.toString(actual.continuityExpiresAtMillis() + 1L));
      byte[] changedBytes =
          net.firedevops.firemud.common.json.Rfc8785CanonicalJson.canonicalizeUtf8(
              json.writeValueAsString(changed));
      admin.set(ascii(installation.sessionKey()), changedBytes);
      assertThatThrownBy(() ->
              finalOwner()
                  .finalizeOriginalNewOnce(
                      committed, template, accountOpen, issuerOpen, controlledCapacity, deadline()))
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Original NEW final admission Redis readback is unavailable");
      assertThatThrownBy(
              () -> reader().readActualOriginalFinalAdmission(credential.selector(), "test"))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Finalized session differs from the committed original controller receipt");
      assertThat(admin.get(ascii(installation.sessionKey()))).containsExactly(changedBytes);
      assertThat(sqlImage()).isEqualTo(rows);
      admin.set(ascii(installation.sessionKey()), actual.exactCanonicalBytes());
      assertThat(
              reader()
                  .readActualOriginalFinalAdmission(credential.selector(), "test")
                  .admissionAtMillis())
          .isEqualTo(actual.admissionAtMillis());
      fixture.stopRuntime();
      String stoppedRows = sqlImage();
      Map<String, String> stoppedPhysical = physicalImage();
      // Reuse the genuine final readback after COMMITTED: this retry has no physical SQL update
      // for the V1050 trigger to reject, so the Java runtime guard must refuse it explicitly.
      assertThatThrownBy(() ->
              new CanonicalGameplayBindingInventoryRepository(fixture.dsl())
                  .commitOriginalNewFinalAdmission(actual))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Original NEW final admission commit requires its current RUNNING runtime");
      assertThatThrownBy(() ->
              new CanonicalGameplayBindingInventoryRepository(fixture.dsl())
                  .readOriginalNewFinalAdmissionSource(decision))
          .isExactlyInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessage("Original NEW final admission source requires its current RUNNING runtime");
      assertThat(sqlImage()).isEqualTo(stoppedRows);
      assertThat(physicalImage()).isEqualTo(stoppedPhysical);
      assertThat(admin.get(ascii(installation.sessionKey())))
          .containsExactly(actual.exactCanonicalBytes());
    }
  }

  private static final class ExpireAtReadbackCloseClock extends Clock {
    private final long openExpiryMillis;
    private volatile boolean expired;

    private ExpireAtReadbackCloseClock(long openExpiryMillis) {
      this.openExpiryMillis = openExpiryMillis;
    }

    void expireAfterVerifiedReadback() {
      expired = true;
    }

    @Override
    public long millis() {
      // Stay before the cutoff until the readback close, however slow the run is.
      return expired ? openExpiryMillis : Math.min(CLOCK.millis(), openExpiryMillis - 1);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis());
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }
  }
}
