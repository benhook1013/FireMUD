package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient.VerifiedTerminal;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartySource;
import net.firedevops.firemud.accountservice.dto.AccountAuditEnvelope;
import net.firedevops.firemud.accountservice.dto.AccountTenantCreationBootstrapResult;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementSnapshot;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountInitialTenantBillingOwnerRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapService;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationAdmissionRepository.Admitted;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.OriginalIntent;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence;
import org.jooq.ConnectionRunnable;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Controlled owner composition, not physical SQL rollback, source authority, or mTLS proof. */
class AccountTenantCreationCompletionOwnerTest {
  @AfterEach
  void clearTransaction() {
    TransactionSynchronizationManager.clear();
  }

  @Test
  void exactCompletionUsesActualRetainedConsentAndReplaysWithoutNewWritesOrConsumption()
      throws Exception {
    var f = new Fixture();
    var result = f.complete();
    assertThat(result.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    assertThat(result.digest()).startsWith("sha256:");
    InOrder order =
        Mockito.inOrder(
            f.identities,
            f.generations,
            f.bootstraps,
            f.parties,
            f.owners,
            f.reauth,
            f.audits,
            f.orders);
    order.verify(f.identities).importVerified(f.receipt);
    order.verify(f.identities).read(f.tenant);
    order.verify(f.generations).initializeTenantIfAbsent(f.tenant);
    order.verify(f.bootstraps).bootstrapForCompletion(any(), any());
    order.verify(f.parties).readIndividualSource(f.partyId, f.account);
    order.verify(f.parties).associateFresh(any(), any(), any());
    order.verify(f.parties).readInitialAssociation(any(), any(), any());
    order
        .verify(f.owners)
        .establishInitial(
            Mockito.argThat(request ->
                request.requestId().equals(f.request)
                    && request.consentOperationId().equals(f.consent)
                    && request.consentStatementVersion() == 7
                    && request.affirmativeConsent()));
    order
        .verify(f.reauth)
        .validateAndConsumeLocked(
            f.recent, f.account, AccountRecentReauthenticationPolicy.PURPOSE, f.operation);
    order.verify(f.audits).appendCanonicalTenant(any(), anyString(), anyString(), anyString());
    order.verify(f.orders).settleLocked(f.holder, f.terminal);
    clearInvocations(
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.actors);
    var replay = f.complete();
    assertThat(replay.payload()).isEqualTo(result.payload());
    verifyNoInteractions(
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.actors);
    byte[] exposed = replay.payload();
    exposed[0] ^= 1;
    assertThat(replay.payload()).isEqualTo(result.payload());
  }

  @Test
  void currentOwnerRefusalIncludingExpiredReauthCannotPerformAnyCreatorWrites() throws Exception {
    var f = new Fixture();
    when(f.recent.issuedAt()).thenReturn(Instant.EPOCH);
    when(f.capture.captureLocked(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("Current bounds expired"));
    assertThatThrownBy(f::complete)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Current bounds expired");
    verifyNoInteractions(
        f.identities, f.generations, f.bootstraps, f.parties, f.owners, f.reauth, f.audits);
    assertThat(f.resultRow).isNull();
    verify(f.orders, never()).settleLocked(any(), any());
  }

  @Test
  void consumedMarkerWithoutDurableFinalResultCannotAuthorizeFreshCompletion() throws Exception {
    var f = new Fixture();
    when(f.consumption.disposition())
        .thenReturn(AccountRecentReauthenticationService.Disposition.EXACT_REPLAY);
    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.audits);
    verify(f.orders, never()).settleLocked(any(), any());
    assertThat(f.resultRow).isNull();
  }

  @Test
  void notCreatedAndMismatchedOriginalCannotReachCurrentCaptureOrWrites() throws Exception {
    var f = new Fixture();
    var absent =
        new GameTenantCreationOriginalOutcomeEvidence(
            1,
            f.evidence.binding(),
            GameTenantCreationOriginalOutcomeEvidence.Outcome.NOT_CREATED,
            Optional.empty());
    when(f.terminal.evidence()).thenReturn(absent);
    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.capture, f.actors, f.identities, f.owners);
  }

  @Test
  void liveOriginalCompletesButExactOrExpiredOperationCutoffOnlyRetainsCreatedHistory()
      throws Exception {
    var live = new Fixture();
    live.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE).minusNanos(1);
    assertThat(live.complete().state())
        .isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    for (Instant now :
        new Instant[] {
          Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE),
          Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE).plusNanos(1)
        }) {
      var f = new Fixture();
      f.databaseNow = now;
      var result = f.complete();
      assertThat(result.state())
          .isEqualTo(AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION);
      assertThat(result.payload()).isEqualTo(f.evidence.canonicalBytes());
      assertThat(result.digest()).isEqualTo(f.evidence.evidenceDigest());
      assertThat(f.resultRow).isNull();
      assertThat(f.settled).isTrue();
      verify(f.orders).settleLocked(f.holder, f.terminal);
      verify(f.orders, Mockito.times(2)).readSettlement(f.operation);
      assertNoFreshAuthorityOrCreatorEffects(f);
    }
  }

  @Test
  void historicalSettlementBetweenSqlPhasesReturnsExactIndependentReadback() throws Exception {
    var f = new Fixture();
    f.beforeSignerRead = () -> f.settled = true;

    var result = f.complete();

    assertThat(result.state())
        .isEqualTo(AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION);
    assertThat(result.payload()).containsExactly(f.evidence.canonicalBytes());
    assertThat(result.digest()).isEqualTo(f.evidence.evidenceDigest());
    verify(f.actors).readAcceptedSignerKey("kid");
    verify(f.orders, Mockito.times(3)).readSettlement(f.operation);
    verify(f.orders, never()).settleLocked(any(), any());
    verify(f.manager, Mockito.times(3)).commit(any());
    assertNoCreatorEffects(f);
  }

  @Test
  void originalCutoffExpiringBetweenSqlPhasesSettlesWithoutCurrentAuthorityOrCreatorWrites()
      throws Exception {
    var f = new Fixture();
    f.beforeSignerRead = () -> f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);

    var result = f.complete();

    assertThat(result.state())
        .isEqualTo(AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION);
    assertThat(result.payload()).containsExactly(f.evidence.canonicalBytes());
    assertThat(result.digest()).isEqualTo(f.evidence.evidenceDigest());
    verify(f.actors).readAcceptedSignerKey("kid");
    verify(f.orders).settleLocked(f.holder, f.terminal);
    verify(f.manager, Mockito.times(3)).commit(any());
    assertNoCreatorEffects(f);
  }

  @Test
  void successfulCompletionVisibleAfterFreshPhaseSettlementLockKeepsPrecedence() throws Exception {
    var f = new Fixture();
    var completed = f.complete();
    Record success = f.resultRow;
    f.resultRow = null;
    f.settled = false;
    f.beforeSignerRead = () -> f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);
    doAnswer(
            invocation -> {
              f.resultRow = success;
              f.settled = true;
              return f.evidence;
            })
        .when(f.orders)
        .settleLocked(f.holder, f.terminal);
    clearInvocations(
        f.capture,
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.recent);

    var replay = f.complete();

    assertThat(replay.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    assertThat(replay.payload()).containsExactly(completed.payload());
    assertThat(replay.digest()).isEqualTo(completed.digest());
    assertNoCreatorEffects(f);
  }

  @Test
  void historicalResultObservedInFreshPhaseStillRequiresCommittedReadback() throws Exception {
    var f = new Fixture();
    when(f.orders.readSettlement(f.operation))
        .thenReturn(Optional.empty(), Optional.of(f.evidence), Optional.empty());

    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);

    verify(f.orders, Mockito.times(3)).readSettlement(f.operation);
    verify(f.manager, Mockito.times(2)).commit(any());
    verify(f.manager).rollback(any());
    assertNoCreatorEffects(f);
  }

  @Test
  void retainedOriginalReauthenticationCutoffCanCloseBeforeOperationDeadline() throws Exception {
    for (boolean exactCutoff : new boolean[] {false, true}) {
      var f = new Fixture();
      Instant issued = Instant.ofEpochMilli(Fixture.PREPARED_AT).minusSeconds(240);
      when(f.retainedRecent.issuedAt()).thenReturn(issued);
      Instant cutoff = issued.plusSeconds(270);
      f.databaseNow = exactCutoff ? cutoff : cutoff.minusNanos(1);
      // Caller handles cannot supply the permanent-cutoff proof or extend its retained bound.
      when(f.recent.issuedAt()).thenReturn(Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE));
      var result = f.complete();
      assertThat(result.state())
          .isEqualTo(
              exactCutoff
                  ? AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION
                  : AccountTenantCreationCompletionOwner.State.COMPLETED);
      if (exactCutoff) assertNoFreshAuthorityOrCreatorEffects(f);
    }
  }

  @Test
  void successfulExactCompletionReplayWinsAfterExpiryWithoutClockOrCurrentAuthority()
      throws Exception {
    var f = new Fixture();
    var completed = f.complete();
    f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE).plusSeconds(1);
    when(f.recentEvidence.findByCreationOperation(f.operation)).thenReturn(Optional.empty());
    clearInvocations(
        f.dsl,
        f.capture,
        f.actors,
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.recent);
    var replay = f.complete();
    assertThat(replay.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    assertThat(replay.payload()).isEqualTo(completed.payload());
    assertThat(replay.digest()).isEqualTo(completed.digest());
    verify(f.dsl, never()).fetchOne("SELECT clock_timestamp() AS observed_at");
    assertNoFreshAuthorityOrCreatorEffects(f);
  }

  @Test
  void successVisibleAfterSettlementSourceLockWinsOverHistoricalOnlyResult() throws Exception {
    var f = new Fixture();
    var completed = f.complete();
    Record success = f.resultRow;
    f.resultRow = null;
    f.settled = false;
    f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);
    Mockito.doAnswer(
            invocation -> {
              f.resultRow = success;
              f.settled = true;
              return f.evidence;
            })
        .when(f.orders)
        .settleLocked(f.holder, f.terminal);
    var replay = f.complete();
    assertThat(replay.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    assertThat(replay.payload()).isEqualTo(completed.payload());
  }

  @Test
  void terminalOnlyReplayRetainsSameEvidenceWithoutAnyAccountCompletion() throws Exception {
    var f = new Fixture();
    f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);
    var first = f.complete();
    when(f.recentEvidence.findByCreationOperation(f.operation)).thenReturn(Optional.empty());
    Mockito.doReturn(null).when(f.dsl).fetchOne("SELECT clock_timestamp() AS observed_at");
    var replay = f.complete();
    assertThat(replay.state())
        .isEqualTo(AccountTenantCreationCompletionOwner.State.CREATED_WITHOUT_ACCOUNT_COMPLETION);
    assertThat(replay.payload()).isEqualTo(first.payload());
    assertThat(replay.digest()).isEqualTo(first.digest());
    byte[] exposed = replay.payload();
    exposed[0] ^= 1;
    assertThat(replay.payload()).isEqualTo(first.payload());
    assertThat(f.resultRow).isNull();
    verify(f.orders).settleLocked(f.holder, f.terminal);
    assertNoFreshAuthorityOrCreatorEffects(f);
  }

  @Test
  void missingContradictoryOrUnavailableExpiryEvidenceCannotSettle() throws Exception {
    var missing = new Fixture();
    when(missing.recentEvidence.findByCreationOperation(missing.operation))
        .thenReturn(Optional.empty());
    assertThatThrownBy(missing::complete).isInstanceOf(IllegalStateException.class);
    verify(missing.orders, never()).settleLocked(any(), any());
    assertNoFreshAuthorityOrCreatorEffects(missing);

    var unreadable = new Fixture();
    when(unreadable.recentEvidence.findByCreationOperation(unreadable.operation))
        .thenThrow(new IllegalStateException("Retained reauthentication unavailable"));
    assertThatThrownBy(unreadable::complete).isInstanceOf(IllegalStateException.class);
    verify(unreadable.orders, never()).settleLocked(any(), any());
    assertNoFreshAuthorityOrCreatorEffects(unreadable);

    var mismatched = new Fixture();
    when(mismatched.retainedRecent.evidenceId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(mismatched::complete).isInstanceOf(IllegalStateException.class);
    verify(mismatched.orders, never()).settleLocked(any(), any());
    assertNoFreshAuthorityOrCreatorEffects(mismatched);

    var unavailable = new Fixture();
    Mockito.doReturn(null)
        .when(unavailable.dsl)
        .fetchOne("SELECT clock_timestamp() AS observed_at");
    assertThatThrownBy(unavailable::complete).isInstanceOf(IllegalStateException.class);
    verify(unavailable.orders, never()).settleLocked(any(), any());
    assertNoFreshAuthorityOrCreatorEffects(unavailable);
  }

  @Test
  void terminalOnlyResultRequiresIndependentCommittedSettlementReadback() throws Exception {
    var f = new Fixture();
    f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);
    when(f.orders.readSettlement(f.operation)).thenReturn(Optional.empty());
    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);
    verify(f.orders).settleLocked(f.holder, f.terminal);
    verify(f.manager).commit(any());
    assertNoFreshAuthorityOrCreatorEffects(f);
  }

  @Test
  void unavailableSettlementSourceLocksCannotExposeHistoricalOnlyResult() throws Exception {
    var f = new Fixture();
    f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);
    Mockito.doThrow(new IllegalStateException("Original source locks unavailable"))
        .when(f.orders)
        .settleLocked(f.holder, f.terminal);
    assertThatThrownBy(f::complete)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Original source locks unavailable");
    assertThat(f.settled).isFalse();
    assertThat(f.resultRow).isNull();
    verify(f.manager, never()).commit(any());
    assertNoFreshAuthorityOrCreatorEffects(f);
  }

  @Test
  void mismatchedOriginalBindingCannotAcquireTerminalSettlement() throws Exception {
    var f = new Fixture();
    f.databaseNow = Instant.ofEpochMilli(Fixture.OPERATION_DEADLINE);
    when(f.intent.recentReauthenticationEvidenceId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);
    verify(f.orders, never()).settleLocked(any(), any());
    assertNoFreshAuthorityOrCreatorEffects(f);

    var changed = new Fixture();
    var binding = changed.evidence.binding();
    when(changed.terminal.binding())
        .thenReturn(
            new GameTenantCreationOriginalOutcomeEvidence.Binding(
                binding.targetNamespace(),
                UUID.randomUUID(),
                binding.accountAuthorizationOperationId(),
                binding.initiatingAccountId(),
                binding.creationRequestDigest(),
                binding.accountAuthorizationDigest()));
    assertThatThrownBy(changed::complete).isInstanceOf(IllegalStateException.class);
    verify(changed.orders, never()).settleLocked(any(), any());
    assertNoFreshAuthorityOrCreatorEffects(changed);
  }

  @Test
  void explicitDevNonpaidCompletionUsesSameOriginalAuthorityButNeverPaidBillingOwner()
      throws Exception {
    var f = new Fixture("playable-dev");
    var demos = mock(AccountDemoTenantEntitlementRepository.class);
    var refusals = mock(AccountCapacityRefusalBudgetRepository.class);
    var quotas = new DemoTenantEntitlementRequest.Quotas(4, 1, 8192);
    var policy =
        new AccountDevNonpaidCompletionPolicy(true, "playable-dev", quotas, 16, demos, refusals)
            .operation(UUID.randomUUID(), f.operation);
    Record mode = mock(Record.class);
    f.policyRow = mode;
    when(mode.get("policy_operation_id", UUID.class)).thenReturn(policy.requestId());
    when(mode.get("initiating_account_uuid", UUID.class)).thenReturn(f.account);
    when(mode.get("policy_version", String.class))
        .thenReturn(AccountDevNonpaidCompletionPolicy.VERSION);
    when(mode.get("max_active_sessions", Long.class)).thenReturn(4L);
    when(mode.get("max_concurrent_game_instances", Long.class)).thenReturn(1L);
    when(mode.get("max_storage_bytes", Long.class)).thenReturn(8192L);
    when(mode.get("maximum_refusals", Integer.class)).thenReturn(16);
    var demo = mock(DemoTenantEntitlementSnapshot.class);
    when(demo.sourceEvidence()).thenReturn(f.receipt);
    when(demo.entitlementVersion()).thenReturn(1L);
    when(demo.entitlementKind()).thenReturn("NON_PAID_DEMO");
    when(demo.gameplayAvailable()).thenReturn(true);
    when(demo.allowPublicJoin()).thenReturn(true);
    when(demo.allowNewGameplayBindings()).thenReturn(true);
    when(demo.allowNewInstanceStarts()).thenReturn(true);
    when(demo.quotas()).thenReturn(quotas);
    when(demo.eventId()).thenReturn(UUID.randomUUID());
    when(demo.eventDigest()).thenReturn("sha256:" + "a".repeat(64));
    when(demo.snapshotIdentity()).thenReturn("sha256:" + "b".repeat(64));
    when(demos.provision(any(), any())).thenReturn(demo);
    when(demos.readCurrent(f.tenant)).thenReturn(demo);
    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.owners, demos, refusals);
    var result = f.completeDev(policy);
    assertThat(result.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    verify(f.identities).importVerified(f.receipt);
    verify(f.identities).read(f.tenant);
    verify(f.generations).initializeTenantIfAbsent(f.tenant);
    verify(f.bootstraps).bootstrapForCompletion(any(), any());
    var creator = ArgumentCaptor.forClass(FreshTenantCreatorEvidence.class);
    var party = ArgumentCaptor.forClass(IndividualCreatorPartySource.class);
    InOrder partyOrder = Mockito.inOrder(f.parties);
    partyOrder.verify(f.parties).readIndividualSource(f.partyId, f.account);
    partyOrder
        .verify(f.parties)
        .associateFresh(Mockito.eq(f.operation), creator.capture(), party.capture());
    assertThat(creator.getValue().creationEvidence()).isEqualTo(f.receipt);
    assertThat(creator.getValue().initiatingAccountId()).isEqualTo(f.account);
    assertThat(creator.getValue().accountAuthorizationOperationId()).isEqualTo(f.operation);
    assertThat(creator.getValue().accountAuthorizationDigest())
        .isEqualTo(f.evidence.binding().accountAuthorizationDigest());
    partyOrder
        .verify(f.parties)
        .readInitialAssociation(f.operation, creator.getValue(), party.getValue());
    verify(demos)
        .provision(
            Mockito.argThat(request ->
                request.requestId().equals(policy.requestId())
                    && request.canonicalTenantId().equals(f.tenant)
                    && request.quotas().equals(quotas)),
            Mockito.eq(f.receipt));
    verify(refusals).provision(f.tenant, 16);
    verify(f.reauth)
        .validateAndConsumeLocked(
            f.recent, f.account, AccountRecentReauthenticationPolicy.PURPOSE, f.operation);
    verify(f.audits)
        .appendCanonicalTenant(
            any(),
            Mockito.eq(f.tenant.toString()),
            Mockito.eq("ACCOUNT_DEV_NONPAID_TENANT_CREATION_COMPLETED"),
            anyString());
    verify(f.orders).settleLocked(f.holder, f.terminal);
    verifyNoInteractions(f.owners);
    clearInvocations(
        demos,
        refusals,
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.actors);
    var replay = f.completeDev(policy);
    assertThat(replay.state()).isEqualTo(AccountTenantCreationCompletionOwner.State.COMPLETED);
    assertThat(replay.payload()).isEqualTo(result.payload());
    assertThat(replay.digest()).isEqualTo(result.digest());
    verifyNoInteractions(
        demos,
        refusals,
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.actors);
    var changed =
        new AccountDevNonpaidCompletionPolicy(true, "playable-dev", quotas, 16, demos, refusals)
            .operation(UUID.randomUUID(), f.operation);
    assertThatThrownBy(() -> f.completeDev(changed)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(f::complete).isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(
        demos,
        refusals,
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.actors);
  }

  @Test
  void policyDisabledOtherNamespacesAndUnboundedQuotasRefuseBeforeOwnerEffects() {
    var demos = mock(AccountDemoTenantEntitlementRepository.class);
    var refusals = mock(AccountCapacityRefusalBudgetRepository.class);
    var quota = new DemoTenantEntitlementRequest.Quotas(4, 1, 8192);
    assertThatThrownBy(() ->
            new AccountDevNonpaidCompletionPolicy(
                false, "playable-dev", quota, 16, demos, refusals))
        .isInstanceOf(IllegalStateException.class);
    for (String namespace : List.of("dev", "production", "prod")) {
      assertThatThrownBy(() ->
              new AccountDevNonpaidCompletionPolicy(true, namespace, quota, 16, demos, refusals))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThatThrownBy(() ->
            new AccountDevNonpaidCompletionPolicy(
                true,
                "playable-dev",
                new DemoTenantEntitlementRequest.Quotas(17, 1, 8192),
                16,
                demos,
                refusals))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(demos, refusals);
  }

  private static void assertNoFreshAuthorityOrCreatorEffects(Fixture f) {
    verifyNoInteractions(f.actors);
    assertNoCreatorEffects(f);
  }

  private static void assertNoCreatorEffects(Fixture f) {
    verifyNoInteractions(
        f.capture,
        f.identities,
        f.generations,
        f.bootstraps,
        f.parties,
        f.owners,
        f.reauth,
        f.audits,
        f.recent);
  }

  private static final class Fixture {
    static final long PREPARED_AT = 1899999900000L;
    static final long OPERATION_DEADLINE = 1899999990000L;
    final UUID operation = UUID.randomUUID(),
        request = UUID.randomUUID(),
        account = UUID.randomUUID();
    final UUID gdRequest = UUID.randomUUID(),
        gdOperation = UUID.randomUUID(),
        tenant = UUID.randomUUID();
    final UUID partyId = UUID.randomUUID(),
        consent = UUID.randomUUID(),
        recentId = UUID.randomUUID();
    final UUID issuanceId = UUID.randomUUID(), jti = UUID.randomUUID();
    final DSLContext dsl = mock(DSLContext.class);
    final AccountTenantCreationIntentRepository intents =
        mock(AccountTenantCreationIntentRepository.class);
    final AccountTenantCreationAdmissionRepository admissions =
        mock(AccountTenantCreationAdmissionRepository.class);
    final AccountTenantCreationSourceOrderRepository orders =
        mock(AccountTenantCreationSourceOrderRepository.class);
    final AccountControlUiIssuanceRepository issuances =
        mock(AccountControlUiIssuanceRepository.class);
    final AccountControlUiActorService actors = mock(AccountControlUiActorService.class);
    final AccountTenantCreationOwnerSourceCapture capture =
        mock(AccountTenantCreationOwnerSourceCapture.class);
    final FreshTenantIdentityAssociationRepository identities =
        mock(FreshTenantIdentityAssociationRepository.class);
    final AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    final AccountTenantCreationBootstrapService bootstraps =
        mock(AccountTenantCreationBootstrapService.class);
    final IndividualCreatorPartyRepository parties = mock(IndividualCreatorPartyRepository.class);
    final AccountInitialTenantBillingOwnerRepository owners =
        mock(AccountInitialTenantBillingOwnerRepository.class);
    final AccountRecentReauthenticationService reauth =
        mock(AccountRecentReauthenticationService.class);
    final AccountRecentReauthenticationRepository recentEvidence =
        mock(AccountRecentReauthenticationRepository.class);
    final AccountRecentReauthenticationEvidence retainedRecent =
        mock(AccountRecentReauthenticationEvidence.class);
    final AccountAuditOutboxRepository audits = mock(AccountAuditOutboxRepository.class);
    final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    final CapturedEnvironmentBoundary environment = mock(CapturedEnvironmentBoundary.class);
    final AccountRecentReauthenticationEvidence recent =
        mock(AccountRecentReauthenticationEvidence.class);
    final AccountRecentReauthenticationService.Validation consumption =
        mock(AccountRecentReauthenticationService.Validation.class);
    final AccountTenantCreationSourceOrderBinding holder =
        mock(AccountTenantCreationSourceOrderBinding.class);
    final OriginalIntent intent = mock(OriginalIntent.class);
    final VerifiedTerminal terminal = mock(VerifiedTerminal.class);
    final GameTenantCreationOriginalOutcomeEvidence evidence;
    final FreshTenantCreationEvidence receipt;
    Record resultRow;
    Record devResultRow;
    Record policyRow;
    Instant databaseNow = Instant.ofEpochMilli(PREPARED_AT);
    boolean settled;
    Runnable beforeSignerRead = () -> {};

    Fixture() throws Exception {
      this("dev");
    }

    Fixture(String namespace) throws Exception {
      when(manager.getTransaction(any()))
          .thenAnswer(invocation -> {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            return mock(TransactionStatus.class);
          });
      doAnswer(
              invocation -> {
                TransactionSynchronizationManager.setActualTransactionActive(false);
                return null;
              })
          .when(manager)
          .commit(any());
      doAnswer(
              invocation -> {
                TransactionSynchronizationManager.setActualTransactionActive(false);
                return null;
              })
          .when(manager)
          .rollback(any());
      var connection = mock(Connection.class);
      when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
      doAnswer(
              invocation -> {
                invocation.<ConnectionRunnable>getArgument(0).run(connection);
                return null;
              })
          .when(dsl)
          .connection(any(ConnectionRunnable.class));
      String gdDigest =
          GameTenantCreationDigest.requestDigest(namespace, gdRequest, "new", "name", null);
      receipt =
          new FreshTenantCreationEvidence(
              1,
              namespace,
              gdRequest,
              gdOperation,
              gdDigest,
              tenant,
              1L,
              "new",
              "NEW_GAME_ROW",
              GameTenantCreationDigest.evidenceDigest(
                  namespace, gdRequest, gdOperation, gdDigest, tenant, 1L, "new", "NEW_GAME_ROW"));
      String authorization = "sha256:" + "a".repeat(64);
      var outcomeBinding =
          new GameTenantCreationOriginalOutcomeEvidence.Binding(
              namespace, gdRequest, operation, account, gdDigest, authorization);
      evidence =
          new GameTenantCreationOriginalOutcomeEvidence(
              1,
              outcomeBinding,
              GameTenantCreationOriginalOutcomeEvidence.Outcome.CREATED,
              Optional.of(receipt));
      when(terminal.binding()).thenReturn(outcomeBinding);
      when(terminal.evidence()).thenReturn(evidence);
      when(intent.creationOperationId()).thenReturn(operation);
      when(intent.targetNamespace()).thenReturn(namespace);
      when(intent.gameDesignCreationRequestId()).thenReturn(gdRequest);
      when(intent.gameDesignRequestDigest()).thenReturn(gdDigest);
      when(intent.requestId()).thenReturn(request);
      when(intent.recentReauthenticationEvidenceId()).thenReturn(recentId);
      when(intent.initiatingAccountId()).thenReturn(account);
      when(intent.creatorPartyId()).thenReturn(partyId);
      when(intent.consentOperationId()).thenReturn(consent);
      when(intent.consentStatementVersion()).thenReturn(7);
      when(intent.affirmativeConsent()).thenReturn(true);
      when(intent.requestPayload()).thenReturn(new byte[] {1});
      when(intent.requestDigest()).thenReturn("sha256:" + "b".repeat(64));
      when(intent.sourceGameTenantKey()).thenReturn("new");
      when(intents.readOriginal(operation)).thenReturn(Optional.of(intent));
      var admitted = mock(Admitted.class);
      var admission =
          new AccountTenantCreationAdmissionBinding(
              request,
              operation,
              issuanceId,
              account,
              namespace,
              gdRequest,
              gdDigest,
              "sha256:" + "b".repeat(64),
              "c".repeat(64),
              recentId,
              "d".repeat(64),
              2000000000000L,
              1900000000000L,
              PREPARED_AT,
              OPERATION_DEADLINE,
              1900086390000L);
      when(admitted.binding()).thenReturn(admission);
      byte[] admissionPayload = admission.canonicalReceipt();
      when(admitted.receiptPayload()).thenReturn(admissionPayload);
      when(admitted.receiptDigest()).thenReturn("admission");
      when(admissions.readAdmitted(operation)).thenReturn(Optional.of(admitted));
      when(retainedRecent.evidenceId()).thenReturn(recentId);
      when(retainedRecent.accountId()).thenReturn(account);
      when(retainedRecent.purpose()).thenReturn(AccountRecentReauthenticationPolicy.PURPOSE);
      when(retainedRecent.creationOperationId()).thenReturn(operation);
      when(retainedRecent.issuedAt()).thenReturn(Instant.ofEpochMilli(PREPARED_AT));
      when(retainedRecent.recentAgeSeconds()).thenReturn(300L);
      when(retainedRecent.maxClockSkewSeconds()).thenReturn(30L);
      when(recentEvidence.findByCreationOperation(operation))
          .thenReturn(Optional.of(retainedRecent));
      Record clock = mock(Record.class);
      when(clock.get("observed_at", java.time.OffsetDateTime.class))
          .thenAnswer(invocation -> databaseNow.atOffset(ZoneOffset.UTC));
      when(dsl.fetchOne("SELECT clock_timestamp() AS observed_at"))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return clock;
          });
      when(holder.intentPayload()).thenReturn(new byte[] {1});
      when(holder.intentDigest()).thenReturn("sha256:" + "b".repeat(64));
      when(holder.admissionPayload()).thenReturn(admissionPayload);
      when(holder.admissionDigest()).thenReturn("admission");
      when(holder.outcomeBinding()).thenReturn(outcomeBinding);
      when(holder.creationOperationId()).thenReturn(operation);
      when(holder.authorizationDigest()).thenReturn(authorization);
      when(holder.canonicalBytes()).thenReturn(new byte[] {2});
      when(orders.readOriginal(operation)).thenReturn(Optional.of(holder));
      when(orders.lockOriginalForCompletionLocked(any(), any(), any())).thenReturn(holder);
      when(orders.readSettlement(operation))
          .thenAnswer(invocation -> settled ? Optional.of(evidence) : Optional.empty());
      when(orders.settleLocked(holder, terminal))
          .thenAnswer(invocation -> {
            settled = true;
            return evidence;
          });
      Record row = mock(Record.class);
      when(row.get("authorization_scope", String.class)).thenReturn("ACCOUNT");
      when(row.get("operation_id", UUID.class)).thenReturn(issuanceId);
      when(row.get("account_uuid", UUID.class)).thenReturn(account);
      when(row.get("token_jti", UUID.class)).thenReturn(jti);
      when(row.get("token_hash", String.class)).thenReturn("d".repeat(64));
      when(row.get("issued_at_epoch_second", Long.class)).thenReturn(1L);
      when(row.get("expires_at_epoch_second", Long.class)).thenReturn(1900000000L);
      when(row.get("recovery_expires_at", java.time.OffsetDateTime.class))
          .thenReturn(Instant.EPOCH.atOffset(ZoneOffset.UTC));
      byte[] signer =
          AccountControlUiAuthority.canonical(
              Map.of("kid", "kid", "publicKeyFingerprint", "fingerprint"));
      when(row.get("signer_receipt", byte[].class)).thenReturn(signer);
      when(row.get("claims_payload", byte[].class)).thenReturn(new byte[] {3});
      var issuance = new AccountControlUiIssuanceRepository.Stored(row);
      when(issuances.decodeStored(row)).thenReturn(issuance);
      when(dsl.fetchOne(
              "SELECT * FROM account_control_ui_issuance_operations WHERE operation_id = ?",
              issuanceId))
          .thenReturn(row);
      when(actors.readAcceptedSignerKey("kid"))
          .thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            beforeSignerRead.run();
            return new AccountControlUiActorService.AcceptedSignerKey("kid", "fingerprint");
          });
      var captured = mock(AccountTenantCreationOwnerSourceCapture.Captured.class);
      when(captured.originalClaims()).thenReturn(issuance.claims);
      when(captured.originalSignerReceipt()).thenReturn(signer);
      when(captured.issuanceOperationId()).thenReturn(issuanceId);
      when(captured.tokenJti()).thenReturn(jti);
      when(captured.tokenHash()).thenReturn("d".repeat(64));
      when(captured.sources()).thenReturn(List.of());
      when(captured.reauthentication()).thenReturn(recent);
      when(recent.issuedAt()).thenReturn(Instant.ofEpochMilli(PREPARED_AT));
      when(recent.recentAgeSeconds()).thenReturn(300L);
      when(recent.maxClockSkewSeconds()).thenReturn(30L);
      when(recent.evidenceId()).thenReturn(recentId);
      var currentness = mock(AccountHostedTermsService.EnvironmentBoundCurrentness.class);
      var terms = mock(AccountHostedTermsService.CurrentnessEvidence.class);
      when(currentness.terms()).thenReturn(terms);
      when(captured.currentness()).thenReturn(currentness);
      when(capture.captureLocked(any(), any(), any(), any())).thenReturn(captured);
      var generation = mock(AccountAuthorityGenerationRepository.ScopeState.class);
      when(generation.generation()).thenReturn(1L);
      when(generation.sourceVersion()).thenReturn(1L);
      when(generations.initializeTenantIfAbsent(tenant)).thenReturn(generation);
      when(identities.importVerified(receipt)).thenReturn(receipt);
      when(identities.read(tenant)).thenReturn(Optional.of(receipt));
      var bootstrap = mock(AccountTenantCreationBootstrapResult.class);
      when(bootstrap.resultDigest()).thenReturn("bootstrap");
      when(bootstraps.bootstrapForCompletion(any(), any()))
          .thenAnswer(invocation -> {
            var creator =
                invocation
                    .<net.firedevops.firemud.common.tenant.FreshTenantCreatorEvidence>getArgument(
                        0);
            var source =
                invocation.<AccountTenantCreationCompletionOwner.CurrentSource>getArgument(1);
            return source.withCurrentAuthorizationAndSourceParticipation(creator, () -> bootstrap);
          });
      var transaction = mock(Record.class);
      when(transaction.get("owner_transaction", String.class)).thenReturn("transaction");
      when(dsl.fetchOne("SELECT txid_current()::text AS owner_transaction"))
          .thenReturn(transaction);
      var party = mock(IndividualCreatorPartySource.class);
      var association = mock(IndividualCreatorPartyRepository.AssociationReceipt.class);
      when(parties.readIndividualSource(partyId, account)).thenReturn(party);
      when(parties.associateFresh(any(), any(), any())).thenReturn(association);
      when(parties.readInitialAssociation(any(), any(), any())).thenReturn(association);
      var owner = mock(AccountInitialTenantBillingOwnerRepository.InitialBindingResult.class);
      when(owner.ownerGeneration()).thenReturn(UUID.randomUUID());
      when(owner.ownerVersion()).thenReturn(1L);
      when(owner.resultDigest()).thenReturn("owner");
      when(owners.establishInitial(any())).thenReturn(owner);
      when(consumption.disposition())
          .thenReturn(AccountRecentReauthenticationService.Disposition.CONSUMED);
      when(reauth.validateAndConsumeLocked(any(), any(), anyString(), any()))
          .thenReturn(consumption);
      when(audits.appendCanonicalTenant(any(), anyString(), anyString(), anyString()))
          .thenAnswer(invocation -> {
            var audit = mock(AccountAuditEnvelope.class);
            String payload = invocation.getArgument(3);
            String digest =
                "sha256:"
                    + AccountControlUiIssuanceRepository.hash(
                        payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            when(audit.payloadDigest()).thenReturn(digest);
            return audit;
          });
      when(dsl.fetchOne(
              "SELECT * FROM account_tenant_creation_completions WHERE creation_operation_id = ?",
              operation))
          .thenAnswer(invocation -> resultRow);
      when(dsl.fetchOne(
              "SELECT * FROM account_dev_nonpaid_tenant_creation_completions WHERE creation_operation_id = ?",
              operation))
          .thenAnswer(invocation -> devResultRow);
      when(dsl.fetchOne(
              """
              SELECT * FROM account_dev_nonpaid_tenant_creation_policies WHERE creation_operation_id = ?
              """,
              operation))
          .thenAnswer(invocation -> policyRow);
      when(dsl.execute(anyString(), any(Object[].class)))
          .thenAnswer(invocation -> {
            Object[] values = (Object[]) invocation.getRawArguments()[1];
            Map<String, Object> stored = new HashMap<>();
            if (((String) invocation.getArgument(0))
                .contains("INSERT INTO account_dev_nonpaid_tenant_creation_completions")) {
              stored.put("intent_request_id", values[1]);
              stored.put("tenant_uuid", values[2]);
              stored.put("policy_operation_id", values[3]);
              stored.put("policy_version", values[4]);
              stored.put("max_active_sessions", values[5]);
              stored.put("max_concurrent_game_instances", values[6]);
              stored.put("max_storage_bytes", values[7]);
              stored.put("maximum_refusals", values[8]);
              stored.put("terminal_payload", values[9]);
              stored.put("terminal_digest", values[10]);
              stored.put("result_payload", values[11]);
              stored.put("result_digest", values[12]);
              devResultRow = mock(Record.class);
              when(devResultRow.get(anyString(), any(Class.class)))
                  .thenAnswer(read -> stored.get(read.getArgument(0)));
              return 1;
            }
            stored.put("intent_request_id", values[1]);
            stored.put("tenant_uuid", values[2]);
            stored.put("terminal_payload", values[3]);
            stored.put("terminal_digest", values[4]);
            stored.put("result_payload", values[5]);
            stored.put("result_digest", values[6]);
            resultRow = mock(Record.class);
            when(resultRow.get(anyString(), any(Class.class)))
                .thenAnswer(read -> stored.get(read.getArgument(0)));
            return 1;
          });
    }

    AccountTenantCreationCompletionOwner.Result complete() {
      return owner().complete(operation, terminal, environment, recent);
    }

    AccountTenantCreationCompletionOwner.Result completeDev(
        AccountDevNonpaidCompletionPolicy.Operation policy) {
      return owner().completeDevNonpaid(operation, terminal, environment, recent, policy);
    }

    AccountTenantCreationCompletionOwner owner() {
      return new AccountTenantCreationCompletionOwner(
          dsl,
          intents,
          admissions,
          orders,
          issuances,
          actors,
          capture,
          identities,
          generations,
          bootstraps,
          parties,
          owners,
          reauth,
          recentEvidence,
          audits,
          manager);
    }
  }
}
