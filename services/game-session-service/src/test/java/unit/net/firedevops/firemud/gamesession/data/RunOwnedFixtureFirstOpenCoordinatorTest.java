package net.firedevops.firemud.gamesession.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.CurrentGameInstanceStatus;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamedesign.v1.LaunchDescriptor;
import net.firedevops.firemud.gamesession.client.WorldCanonicalInitialAdmissionHoldClient;
import net.firedevops.firemud.gamesession.client.WorldManagementClient;
import net.firedevops.firemud.gamesession.data.RunOwnedCanonicalLaunchPreparationOwner.CommittedFixtureLaunchOwnerEvidence;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionIntentSnapshot;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionIntentSnapshot.IntentState;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionLaunchTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof.Outcome;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest.OriginKind;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionWorldProof;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionIntentRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalInstanceLaunchRepository.FixtureCanonicalInstanceLaunch;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository.FixtureCanonicalRealmCatalog;
import net.firedevops.firemud.gamesession.repository.InstalledIssuerCoordinationPublisher.CompletionAcknowledgementUnavailable;
import net.firedevops.firemud.gamesession.repository.RunOwnedFixtureRuntimeCompletionRepository;
import net.firedevops.firemud.gamesession.repository.RunOwnedFixtureRuntimeCompletionRepository.Completion;
import net.firedevops.firemud.gamesession.repository.RunOwnedIssuerBootstrap;
import net.firedevops.firemud.gamesession.service.CanonicalInitialAdmissionWorldVerifier;
import net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleSnapshot;
import net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RunOwnedFixtureFirstOpenCoordinatorTest {
  private static final String NS = "dev";
  private static final String WORLD = "fixture-world";
  private static final String SCOPE = "SHARED";
  private static final String SEAL = "sha256:" + "a".repeat(64);
  private static final UUID TENANT = new UUID(1, 1);
  private static final UUID REALM = new UUID(1, 2);
  private static final UUID STATE = new UUID(1, 3);
  private static final UUID INSTANCE = new UUID(1, 4);
  private static final UUID VERSION = new UUID(1, 5);
  private static final String OPERATION = new UUID(1, 6).toString();
  private static final String REQUEST_ID = "run-owned-fixture-" + OPERATION;
  private static final long EPOCH = 2L;
  private static final long REVISION = 3L;
  private static final long TENANT_ROW = 4L;
  private static final long INSTANCE_ROW = 5L;
  private static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");

  @Test
  void firstOpenDriverRetriesIssuerUntilTheOwnerCompletionWitnessSucceeds() {
    var coordinator = mock(RunOwnedFixtureFirstOpenCoordinator.class);
    var bootstrap = mock(RunOwnedIssuerBootstrap.class);
    var first = mock(RunOwnedIssuerBootstrap.QualifiedOpen.class);
    var second = mock(RunOwnedIssuerBootstrap.QualifiedOpen.class);
    when(coordinator.openFirstRealm()).thenReturn(mock(CanonicalInitialAdmissionOwnerProof.class));
    when(bootstrap.ensureOpen()).thenReturn(first, second);
    doThrow(new IllegalStateException("Completion unavailable")).when(first).witness();
    var driver = new RunOwnedFixtureFirstOpenDriver(coordinator, () -> bootstrap);

    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();

    var order = inOrder(coordinator, bootstrap, first, second);
    order.verify(coordinator).openFirstRealm();
    order.verify(bootstrap).ensureOpen();
    order.verify(first).witness();
    order.verify(bootstrap).ensureOpen();
    order.verify(second).witness();
    order.verifyNoMoreInteractions();
  }

  @Test
  void lostIssuerAcknowledgementRetriesTheSameCompletionWithoutRequalifyingTheBaseline() {
    var coordinator = mock(RunOwnedFixtureFirstOpenCoordinator.class);
    var bootstrap = mock(RunOwnedIssuerBootstrap.class);
    var qualified = mock(RunOwnedIssuerBootstrap.QualifiedOpen.class);
    when(coordinator.openFirstRealm()).thenReturn(mock(CanonicalInitialAdmissionOwnerProof.class));
    when(bootstrap.ensureOpen()).thenReturn(qualified);
    doThrow(new CompletionAcknowledgementUnavailable()).doNothing().when(qualified).witness();
    var driver = new RunOwnedFixtureFirstOpenDriver(coordinator, () -> bootstrap);

    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();

    verify(coordinator).openFirstRealm();
    verify(bootstrap).ensureOpen();
    verify(qualified, times(2)).witness();
  }

  @Test
  void lostIssuerAcknowledgementThenExplicitRefusalRequalifiesTheRetainedOpen() {
    var coordinator = mock(RunOwnedFixtureFirstOpenCoordinator.class);
    var bootstrap = mock(RunOwnedIssuerBootstrap.class);
    var first = mock(RunOwnedIssuerBootstrap.QualifiedOpen.class);
    var second = mock(RunOwnedIssuerBootstrap.QualifiedOpen.class);
    when(coordinator.openFirstRealm()).thenReturn(mock(CanonicalInitialAdmissionOwnerProof.class));
    when(bootstrap.ensureOpen()).thenReturn(first, second);
    doThrow(new CompletionAcknowledgementUnavailable())
        .doThrow(new IllegalStateException("Completion unavailable"))
        .when(first)
        .witness();
    var driver = new RunOwnedFixtureFirstOpenDriver(coordinator, () -> bootstrap);

    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();
    driver.openWhenReady();

    var order = inOrder(coordinator, bootstrap, first, second);
    order.verify(coordinator).openFirstRealm();
    order.verify(bootstrap).ensureOpen();
    order.verify(first, times(2)).witness();
    order.verify(bootstrap).ensureOpen();
    order.verify(second).witness();
    order.verifyNoMoreInteractions();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void reusesCommittedLifecycleBytesWhileTheLaunchIsStillStarting(boolean requiresActivation) {
    var f =
        startingFixture(
            requiresActivation
                ? WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING
                : WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE,
            requiresActivation ? EPOCH - 1 : EPOCH);
    if (requiresActivation) {
      when(f.world.activatePreparedWorldInstance(TENANT_ROW, INSTANCE_ROW, EPOCH - 1))
          .thenReturn(
              ActivatePreparedWorldInstanceResponse.newBuilder()
                  .setWorldInstance(
                      WorldInstanceLifecycleSnapshot.newBuilder()
                          .setStatus(
                              WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE)
                          .setLifecycleEpoch(EPOCH))
                  .build());
    }
    var launchTarget = mock(CanonicalInitialAdmissionLaunchTarget.class, RETURNS_DEEP_STUBS);
    when(launchTarget.association().isRunOwnedFixture()).thenReturn(true);
    when(launchTarget.association().canonicalVersionId()).thenReturn(VERSION);
    when(f.launches.readForInitialAdmission(NS, TENANT, REALM, INSTANCE))
        .thenReturn(Optional.of(launchTarget));
    var committedIntent = mock(CanonicalInitialAdmissionIntentSnapshot.class);
    var lifecycle = mock(WorldCanonicalInstanceLifecycleEvidence.Request.class);
    when(committedIntent.lifecycleRequest()).thenReturn(lifecycle);
    when(f.intents.read(NS, REQUEST_ID)).thenReturn(Optional.of(committedIntent));
    when(f.holds.acquire(f.hold, lifecycle)).thenReturn(f.identity);
    when(f.admissions.read(NS, REQUEST_ID))
        .thenReturn(Optional.empty(), Optional.of(f.proof(Outcome.COMMITTED)));

    assertThat(f.coordinator.openFirstRealm().provesCommit()).isTrue();
    if (requiresActivation) {
      verify(f.world).activatePreparedWorldInstance(TENANT_ROW, INSTANCE_ROW, EPOCH - 1);
    } else {
      verify(f.world, never()).activatePreparedWorldInstance(anyLong(), anyLong(), anyLong());
    }

    var calls = inOrder(f.intents, f.holds, f.admissions, f.verifier, f.completions);
    calls.verify(f.intents).reserveFixtureStarting(f.hold, lifecycle);
    calls.verify(f.holds).acquire(f.hold, lifecycle);
    calls.verify(f.intents).attachFixtureStarting(f.hold, f.identity);
    calls.verify(f.admissions).reserveFixtureStarting(f.request);
    calls.verify(f.verifier).verify(f.request);
    calls.verify(f.completions).complete(f.request, f.worldProof);
    calls.verify(f.admissions).commitFixture(f.request, f.worldProof);
  }

  @Test
  void activationWithoutWorldSnapshotDoesNotReserveAdmissionOrAcquireHold() {
    var f =
        startingFixture(
            WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_PREPARING, EPOCH - 1);
    when(f.admissions.read(NS, REQUEST_ID)).thenReturn(Optional.empty());
    when(f.world.activatePreparedWorldInstance(TENANT_ROW, INSTANCE_ROW, EPOCH - 1))
        .thenReturn(ActivatePreparedWorldInstanceResponse.getDefaultInstance());

    assertThatThrownBy(() -> f.coordinator.openFirstRealm())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Fixture World activation failed");

    verify(f.world).activatePreparedWorldInstance(TENANT_ROW, INSTANCE_ROW, EPOCH - 1);
    verify(f.admissions).read(NS, REQUEST_ID);
    verifyNoMoreInteractions(f.admissions);
    verifyNoInteractions(f.launches, f.intents, f.holds, f.verifier, f.completions);
  }

  private static Fixture startingFixture(WorldInstanceLifecycleStatus status, long epoch) {
    var f = new Fixture();
    var starting =
        new FixtureCanonicalInstanceLaunch(
            INSTANCE_ROW, INSTANCE, f.catalog, CurrentGameInstanceStatus.STARTING, 0);
    when(f.launchOwner.prepareFixedVerifiedFixtureLaunch())
        .thenReturn(new CommittedFixtureLaunchOwnerEvidence(f.evidence, starting));
    when(f.evidence.gameTemplateId()).thenReturn(6L);
    when(f.evidence.launchDescriptor()).thenReturn(LaunchDescriptor.getDefaultInstance());
    when(f.world.prepareWorldInstance(
            anyLong(),
            anyLong(),
            anyLong(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            anyLong(),
            anyString()))
        .thenReturn(
            PrepareWorldInstanceResponse.newBuilder()
                .setWorldInstance(
                    WorldInstanceLifecycleSnapshot.newBuilder()
                        .setStatus(status)
                        .setLifecycleEpoch(epoch))
                .build());
    return f;
  }

  @Test
  void resumesRetainedRunningCompletionWithFreshWorldVerificationAndNoPreparation() {
    var f = retainedRunningFixture();
    when(f.admissions.read(NS, REQUEST_ID))
        .thenReturn(Optional.of(f.proof(Outcome.PENDING)), Optional.of(f.proof(Outcome.COMMITTED)));

    assertThat(f.coordinator.openFirstRealm().provesCommit()).isTrue();

    verify(f.launchOwner, never()).prepareFixedVerifiedFixtureLaunch();
    verifyNoInteractions(f.world, f.launches, f.holds);
    verify(f.intents, never()).reserveFixtureStarting(any(), any());
    verify(f.intents, never()).attachFixtureStarting(any(), any());
    verify(f.admissions, never()).reserveFixtureStarting(any());
    verify(f.completions, never()).complete(any(), any());
    var calls = inOrder(f.launchOwner, f.intents, f.verifier, f.admissions);
    calls.verify(f.launchOwner).loadFixedVerifiedEvidence();
    calls.verify(f.launchOwner).readFixedFixtureLaunch(f.evidence);
    calls.verify(f.intents).read(NS, REQUEST_ID);
    calls.verify(f.verifier).verify(f.request);
    calls.verify(f.admissions).commitFixture(f.request, f.worldProof);
  }

  @Test
  void doesNotCommitRetainedRunningCompletionWithoutFreshWorldVerification() {
    var f = retainedRunningFixture();
    var failure = new IllegalStateException("World verification failed");
    when(f.admissions.read(NS, REQUEST_ID)).thenReturn(Optional.of(f.proof(Outcome.PENDING)));
    when(f.verifier.verify(f.request)).thenThrow(failure);

    assertThatThrownBy(() -> f.coordinator.openFirstRealm()).isSameAs(failure);

    verify(f.verifier).verify(f.request);
    verify(f.admissions, never()).commitFixture(any(), any());
    verify(f.completions, never()).complete(any(), any());
  }

  private static Fixture retainedRunningFixture() {
    var f = new Fixture();
    var running =
        new FixtureCanonicalInstanceLaunch(
            INSTANCE_ROW, INSTANCE, f.catalog, CurrentGameInstanceStatus.RUNNING, 1);
    when(f.launchOwner.readFixedFixtureLaunch(f.evidence)).thenReturn(running);
    when(f.evidence.fixturePolicySeal().evidenceDigest()).thenReturn(SEAL);
    var intent = mock(CanonicalInitialAdmissionIntentSnapshot.class);
    when(intent.state()).thenReturn(IntentState.HOLD_ATTACHED);
    when(intent.holdRequest()).thenReturn(f.hold);
    when(intent.holdIdentity()).thenReturn(f.identity);
    when(f.intents.read(NS, REQUEST_ID)).thenReturn(Optional.of(intent));
    when(f.completions.read(NS, REQUEST_ID))
        .thenReturn(
            Optional.of(new Completion(f.request, TENANT_ROW, INSTANCE_ROW, 0, 1, SEAL, NOW)));
    return f;
  }

  private static final class Fixture {
    final RunOwnedCanonicalLaunchPreparationOwner launchOwner =
        mock(RunOwnedCanonicalLaunchPreparationOwner.class);
    final RunOwnedInitialAdmissionLaunchEvidence evidence =
        mock(RunOwnedInitialAdmissionLaunchEvidence.class, RETURNS_DEEP_STUBS);
    final WorldManagementClient world = mock(WorldManagementClient.class);
    final CanonicalGameInstanceLaunchAssociationRepository launches =
        mock(CanonicalGameInstanceLaunchAssociationRepository.class);
    final CanonicalInitialAdmissionIntentRepository intents =
        mock(CanonicalInitialAdmissionIntentRepository.class);
    final WorldCanonicalInitialAdmissionHoldClient holds =
        mock(WorldCanonicalInitialAdmissionHoldClient.class);
    final CanonicalInitialAdmissionRepository admissions =
        mock(CanonicalInitialAdmissionRepository.class);
    final RunOwnedFixtureRuntimeCompletionRepository completions =
        mock(RunOwnedFixtureRuntimeCompletionRepository.class);
    final CanonicalInitialAdmissionWorldVerifier verifier =
        mock(CanonicalInitialAdmissionWorldVerifier.class);
    final CanonicalInitialAdmissionWorldProof worldProof =
        mock(CanonicalInitialAdmissionWorldProof.class);
    final FixtureCanonicalRealmCatalog catalog =
        mock(FixtureCanonicalRealmCatalog.class, RETURNS_DEEP_STUBS);
    final String digest =
        CanonicalInitialAdmissionRequest.computeRequestDigest(
            NS,
            TENANT,
            WORLD,
            REALM,
            STATE,
            SCOPE,
            INSTANCE,
            VERSION,
            EPOCH,
            REVISION,
            OriginKind.NO_PRIOR_POINTER,
            null,
            REQUEST_ID);
    final WorldCanonicalInitialAdmissionHold.Request hold =
        new WorldCanonicalInitialAdmissionHold.Request(
            NS,
            TENANT,
            WORLD,
            REALM,
            STATE,
            SCOPE,
            INSTANCE,
            VERSION,
            EPOCH,
            REQUEST_ID,
            digest,
            WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
            REVISION,
            null);
    final WorldCanonicalInitialAdmissionHold.HoldIdentity identity =
        new WorldCanonicalInitialAdmissionHold.HoldIdentity(hold, new UUID(1, 7), new UUID(1, 8));
    final CanonicalInitialAdmissionRequest request =
        new CanonicalInitialAdmissionRequest(
            NS,
            TENANT,
            WORLD,
            REALM,
            STATE,
            SCOPE,
            INSTANCE,
            VERSION,
            EPOCH,
            REVISION,
            OriginKind.NO_PRIOR_POINTER,
            null,
            REQUEST_ID,
            digest,
            identity.holdId(),
            identity.holdFence(),
            identity.holdBindingDigest());
    final RunOwnedFixtureFirstOpenCoordinator coordinator;

    Fixture() {
      var transactions = mock(PlatformTransactionManager.class);
      when(transactions.getTransaction(any()))
          .thenAnswer(invocation -> new SimpleTransactionStatus());
      when(launchOwner.loadFixedVerifiedEvidence()).thenReturn(evidence);
      when(evidence.fixtureCapability().operationId()).thenReturn(OPERATION);
      when(catalog.snapshot().tenantId()).thenReturn(TENANT);
      when(catalog.snapshot().realmId()).thenReturn(REALM);
      when(catalog.snapshot().worldSlug()).thenReturn(WORLD);
      when(catalog.snapshot().playableStateNamespaceId()).thenReturn(STATE);
      when(catalog.snapshot().stateScope()).thenReturn(SCOPE);
      when(catalog.snapshot().catalogRevision()).thenReturn(REVISION);
      when(catalog.association().gameSessionTenantId()).thenReturn(TENANT_ROW);
      when(verifier.verify(request)).thenReturn(worldProof);
      coordinator =
          new RunOwnedFixtureFirstOpenCoordinator(
              launchOwner,
              world,
              launches,
              intents,
              holds,
              admissions,
              completions,
              verifier,
              transactions,
              NS);
    }

    CanonicalInitialAdmissionOwnerProof proof(Outcome outcome) {
      boolean committed = outcome == Outcome.COMMITTED;
      return new CanonicalInitialAdmissionOwnerProof(
          outcome,
          REQUEST_ID,
          digest,
          NS,
          TENANT,
          WORLD,
          REALM,
          STATE,
          SCOPE,
          INSTANCE,
          VERSION,
          EPOCH,
          REVISION,
          OriginKind.NO_PRIOR_POINTER,
          null,
          identity.holdId(),
          identity.holdFence(),
          identity.holdBindingDigest(),
          committed ? 1L : null,
          committed ? 2L : null,
          committed ? SEAL : null,
          false,
          committed ? NOW : null);
    }
  }
}
