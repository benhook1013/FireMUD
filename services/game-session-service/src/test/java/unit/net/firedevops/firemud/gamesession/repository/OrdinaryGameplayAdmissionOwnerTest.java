package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.account.v1.IssueDirectTextConnectScopeResponse;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence.LeaseKind;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OperationEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorOrigin;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import net.firedevops.firemud.gamesession.client.DirectTextConnectScopeTarget;
import net.firedevops.firemud.gamesession.client.DirectTextIssuedConnectScope;
import net.firedevops.firemud.gamesession.command.text.ObservedDirectTextTransport;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof.Outcome;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest.OriginKind;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginContextState;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Controlled owner-boundary cases, not positive runtime or owner-custody proof. */
class OrdinaryGameplayAdmissionOwnerTest {
  private static final class Fixture {
    final CurrentJoin join = mock(CurrentJoin.class);
    final DirectTextAuthenticatedLobbyScope scope = mock(DirectTextAuthenticatedLobbyScope.class);
    final CanonicalGameplayLoginResult login = mock(CanonicalGameplayLoginResult.class);
    final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
    final CanonicalGameplayRegionBindingBridgeOwner bridge =
        mock(CanonicalGameplayRegionBindingBridgeOwner.class);
    final AccountGameplayAdmissionLeaseClient leases =
        mock(AccountGameplayAdmissionLeaseClient.class);
    final CanonicalGameplayOriginalNewFinalAdmissionCoordinator coordinator =
        mock(CanonicalGameplayOriginalNewFinalAdmissionCoordinator.class);
    final CanonicalGameplayOriginalNewFinalAdmissionReadRepository reader =
        mock(CanonicalGameplayOriginalNewFinalAdmissionReadRepository.class);
    final UUID account = UUID.randomUUID();

    Fixture() {
      var evidence = mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
      when(evidence.accountId()).thenReturn(account);
      when(login.evidence()).thenReturn(evidence);
      when(join.scope()).thenReturn(scope);
      when(join.requestId()).thenReturn(UUID.randomUUID());
      when(scope.recordId()).thenReturn(UUID.randomUUID());
      when(scope.encode()).thenReturn(account.toString().getBytes(StandardCharsets.US_ASCII));
      when(scope.evidence()).thenReturn(evidence);
      when(scope.publicTarget()).thenReturn(target);
      when(target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
      when(target.playableStateScope()).thenReturn("SHARED");
    }

    OrdinaryGameplayAdmissionOwner owner(OrdinaryGameplayAdmissionOwner.PreparationOwner prepare) {
      return new OrdinaryGameplayAdmissionOwner(
          prepare, bridge, leases, coordinator, reader, Clock.systemUTC(), 60_000);
    }
  }

  private static void retainedScopeExpiry(Fixture f) {
    var issued =
        DirectTextIssuedConnectScope.fromAccountResponse(
            f.account.toString(),
            mock(DirectTextConnectScopeTarget.class),
            IssueDirectTextConnectScopeResponse.newBuilder()
                .setConnectScopeId("controlled-scope")
                .setEvaluatedAt("2026-01-01T00:00:00Z")
                .setConnectScopeExpiresAt("2026-01-01T00:00:30Z")
                .build(),
            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    when(f.scope.issued()).thenReturn(issued);
  }

  @Test
  void onlyExactExpiredBeforePreparationCanCancelTheLocalAttempt() {
    var f = new Fixture();
    retainedScopeExpiry(f);
    var clock = mock(Clock.class);
    var calls = new AtomicInteger();
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            (attempt, join, login, current) -> {
              calls.incrementAndGet();
              throw new AssertionError("Expired scope must not dispatch preparation");
            },
            f.bridge,
            f.leases,
            f.coordinator,
            f.reader,
            clock,
            60_000);
    var attempt = owner.begin(f.join);
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:29.999999999Z"));
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isFalse();

    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:30Z"));
    when(f.scope.original()).thenThrow(new IllegalStateException("Original scope expired"));
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            owner.cancelExpiredUnstartedAttempt(
                attempt, mock(DirectTextAuthenticatedLobbyScope.class), f.join.requestId()))
        .isFalse();
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, UUID.randomUUID())).isFalse();
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isTrue();

    // The canceled local attempt cannot authorize any subsequent re-entry.
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:01Z"));
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    assertThat(calls.get()).isZero();
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void actualSeparatelyDecodedScopeCanCancelOnlyTheExpiredUnstartedAttempt() throws Exception {
    var f = new Fixture();
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    var original =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 7);
    var evidence =
        new CanonicalGameplayLoginResult.NonSecretEvidence(
            f.account,
            original.requestId(),
            original.callerContextId(),
            UUID.randomUUID(),
            "a".repeat(64),
            GameSessionAccountDelegationProfile.PROFILE,
            now.minusSeconds(2).getEpochSecond(),
            now.minusSeconds(2).getEpochSecond(),
            now.plusSeconds(120).getEpochSecond(),
            "1",
            "5",
            canonical(GameSessionAccountDelegationProfile.authorityTuple(1, 1)),
            canonical(
                List.of(
                    Map.of(
                        "outboxStreamKey",
                        "account:auth-authority:v1:account/" + f.account,
                        "outboxSequence",
                        "0"),
                    Map.of(
                        "outboxStreamKey",
                        "account:auth-authority:v1:issuer/firemud-account-service",
                        "outboxSequence",
                        "0"))),
            canonical(List.of()));
    when(f.login.evidence()).thenReturn(evidence);
    when(f.login.compactJwtBytes())
        .thenAnswer(call -> "fixture-private-token".getBytes(StandardCharsets.US_ASCII));
    var target =
        new CanonicalPlayableTarget(
            "gameplay",
            "studio",
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
            "forest",
            "Forest",
            UUID.randomUUID(),
            "public",
            "Live",
            101,
            202,
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            UUID.randomUUID(),
            303,
            1,
            7,
            "d".repeat(64),
            82,
            "original-open",
            "a".repeat(64),
            OriginKind.NO_PRIOR_POINTER,
            null,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "sha256:" + "c".repeat(64),
            27,
            "sha256:" + "f".repeat(64),
            Outcome.COMMITTED,
            false,
            now.minusSeconds(1),
            "PRESEEDED_ONLY");
    var login = InitialGameplayLoginContextState.installed(original, f.login);
    var transport = new ObservedDirectTextTransport("00042", UUID.randomUUID());
    var response =
        IssueDirectTextConnectScopeResponse.newBuilder()
            .setConnectScopeId("original-account-scope")
            .setEvaluatedAt(now.toString())
            .setConnectScopeExpiresAt(now.plusSeconds(30).toString())
            .build();
    var selected =
        new DirectTextAuthenticatedLobbyScope(
            UUID.randomUUID(),
            login,
            transport,
            target,
            DirectTextIssuedConnectScope.fromAccountResponse(
                f.account.toString(),
                DirectTextAuthenticatedLobbyScope.targetFor(target),
                response,
                Clock.fixed(now, ZoneOffset.UTC)));
    var decoded = DirectTextAuthenticatedLobbyScope.decode(selected.encode());
    assertThat(decoded).isNotSameAs(selected);
    assertThat(decoded.encode()).containsExactly(selected.encode());
    var changed =
        new DirectTextAuthenticatedLobbyScope(
            selected.recordId(),
            login,
            transport,
            target,
            DirectTextIssuedConnectScope.fromAccountResponse(
                f.account.toString(),
                DirectTextAuthenticatedLobbyScope.targetFor(target),
                response.toBuilder().setConnectScopeId("different-account-scope").build(),
                Clock.fixed(now, ZoneOffset.UTC)));
    assertThat(changed.recordId()).isEqualTo(selected.recordId());
    assertThat(changed.encode()).isNotEqualTo(selected.encode());
    when(f.join.scope()).thenReturn(decoded);
    var clock = mock(Clock.class);
    var calls = new AtomicInteger();
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            (attempt, join, credential, current) -> {
              calls.incrementAndGet();
              throw new IllegalStateException("Preparation reply lost");
            },
            f.bridge,
            f.leases,
            f.coordinator,
            f.reader,
            clock,
            60_000);
    var unstarted = owner.begin(f.join);
    when(clock.instant()).thenReturn(now.plusSeconds(29));
    assertThat(owner.cancelExpiredUnstartedAttempt(unstarted, selected, f.join.requestId()))
        .isFalse();
    when(clock.instant()).thenReturn(now.plusSeconds(30));
    assertThatThrownBy(() -> owner.admit(unstarted, f.join, f.login, () -> true))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(calls.get()).isZero();
    assertThat(owner.cancelExpiredUnstartedAttempt(unstarted, changed, f.join.requestId()))
        .isFalse();
    assertThat(owner.cancelExpiredUnstartedAttempt(unstarted, selected, UUID.randomUUID()))
        .isFalse();
    assertThat(owner.cancelExpiredUnstartedAttempt(unstarted, null, f.join.requestId())).isFalse();
    assertThat(owner.cancelExpiredUnstartedAttempt(unstarted, selected, f.join.requestId()))
        .isTrue();
    assertThat(owner.cancelExpiredUnstartedAttempt(unstarted, selected, f.join.requestId()))
        .isFalse();

    when(clock.instant()).thenReturn(now.plusSeconds(1));
    assertThatThrownBy(() -> owner.admit(unstarted, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    var dispatched = owner.begin(f.join);
    assertThatThrownBy(() -> owner.admit(dispatched, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Preparation reply lost");
    when(clock.instant()).thenReturn(now.plusSeconds(30));
    assertThat(owner.cancelExpiredUnstartedAttempt(dispatched, selected, f.join.requestId()))
        .isFalse();
    assertThat(calls.get()).isOne();
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  private static ByteString canonical(Object value) throws Exception {
    return ByteString.copyFrom(
        Rfc8785CanonicalJson.canonicalizeUtf8(
            JsonMapper.builder().build().writeValueAsString(value)));
  }

  @Test
  void thrownPreparationCannotBecomeAnExpiredNoEffectsAttempt() {
    var f = new Fixture();
    retainedScopeExpiry(f);
    var clock = mock(Clock.class);
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            (attempt, join, login, current) -> {
              throw new IllegalStateException("Preparation reply lost");
            },
            f.bridge,
            f.leases,
            f.coordinator,
            f.reader,
            clock,
            60_000);
    var attempt = owner.begin(f.join);
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:01Z"));
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Preparation reply lost");
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:30Z"));
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isFalse();
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void unresolvedPreparationRetainsOneExactAttemptAndNeverProducesAdmission() {
    var f = new Fixture();
    var calls = new AtomicInteger();
    var owner =
        f.owner((attempt, join, login, current) -> {
          calls.incrementAndGet();
          throw new IllegalStateException("ordinary preparation unavailable");
        });
    var attempt = owner.begin(f.join);
    var request = attempt.requestId();
    var transition = attempt.transitionId();
    var session = attempt.sessionId();
    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
          .isInstanceOf(IllegalStateException.class);
      assertThat(attempt.requestId()).isEqualTo(request);
      assertThat(attempt.transitionId()).isEqualTo(transition);
      assertThat(attempt.sessionId()).isEqualTo(session);
      assertThat(owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
          .isEmpty();
    }
    assertThat(calls.get()).isEqualTo(2);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> false))
        .isInstanceOf(IllegalStateException.class);
    assertThat(calls.get()).isEqualTo(2);
  }

  @Test
  void lostFinalReplyRetainsOriginalAndRefusesRedispatchOrMenuRecoveryAfterExpiry() {
    var f = new Fixture();
    var owner =
        f.owner((attempt, join, login, current) -> {
          throw new AssertionError("Original preparation cannot be restarted");
        });
    var attempt = owner.begin(f.join);
    var transition = attempt.transitionId();
    var session = attempt.sessionId();
    var request = attempt.requestId();
    var dispatches = new AtomicInteger();
    var lostReply = new IllegalStateException("Final owner reply lost");
    assertThatThrownBy(() ->
            attempt.completeOnce(() -> {
              dispatches.incrementAndGet();
              throw lostReply;
            }))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class)
        .hasCause(lostReply);

    // Once the original lobby authority has expired, recovery may not recreate it,
    // redispatch the operation, or treat an earlier local FINAL as Account confirmation.
    when(f.scope.original()).thenThrow(new IllegalStateException("Original authority expired"));
    assertThatThrownBy(
            () -> owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThatThrownBy(() ->
            attempt.completeOnce(() -> {
              dispatches.incrementAndGet();
              throw new AssertionError("Uncertain original must not redispatch");
            }))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThat(dispatches.get()).isEqualTo(1);
    assertThat(attempt.transitionId()).isEqualTo(transition);
    assertThat(attempt.sessionId()).isEqualTo(session);
    assertThat(attempt.requestId()).isEqualTo(request);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void durableCapacityDenialRemainsDistinctAndCannotRedispatchOrReleaseTheAttempt() {
    for (var code :
        new Failure[] {Failure.CAPACITY_QUOTA_EXCEEDED, Failure.CAPACITY_EVALUATION_EXPIRED}) {
      var f = new Fixture();
      retainedScopeExpiry(f);
      var owner =
          f.owner((attempt, join, login, current) -> {
            throw new AssertionError("Denied original must not redispatch preparation");
          });
      var attempt = owner.begin(f.join);
      var denial =
          CapacityRefusedException.retainedAdmissionDenial(new Refusal(code, UUID.randomUUID()));
      var calls = new AtomicInteger();
      assertThatThrownBy(() ->
              attempt.completeOnce(() -> {
                calls.incrementAndGet();
                throw denial;
              }))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.DurableCapacityDeniedException.class)
          .hasCause(denial);
      assertThatThrownBy(() ->
              owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.DurableCapacityDeniedException.class)
          .hasCause(denial);
      assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.DurableCapacityDeniedException.class)
          .hasCause(denial);
      assertThatThrownBy(() ->
              attempt.completeOnce(() -> {
                calls.incrementAndGet();
                throw new AssertionError("Denied original must not redispatch FINAL");
              }))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.DurableCapacityDeniedException.class)
          .hasCause(denial);
      assertThat(calls.get()).isEqualTo(1);
      assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId()))
          .isFalse();
      assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
      verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
    }
  }

  @Test
  void onlyADurableSettlementReplacesAnAttemptAtOnce() {
    var f = new Fixture();
    var settled = new java.util.HashSet<UUID>();
    var owner =
        f.owner(
            new OrdinaryGameplayAdmissionOwner.PreparationOwner() {
              @Override
              public OrdinaryGameplayAdmissionOwner.PreparedOriginal prepare(
                  OrdinaryGameplayAdmissionOwner.Attempt attempt,
                  net.firedevops.firemud.gamesession.service.directtext
                          .DirectTextAuthenticatedLobbyOwner.CurrentJoin
                      join,
                  CanonicalGameplayLoginResult login,
                  java.util.function.BooleanSupplier current) {
                throw new AssertionError();
              }

              @Override
              public boolean settledWithoutAdmission(UUID transitionId) {
                return settled.contains(transitionId);
              }
            });
    var attempt = owner.begin(f.join);
    settled.add(UUID.randomUUID());
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    settled.add(attempt.transitionId());
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isTrue();
  }

  @Test
  void unknownFinalCanReleaseOnlyLocalLatchAfterProvedMaximumContinuity() {
    var f = new Fixture();
    var clock = mock(Clock.class);
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            (attempt, join, login, current) -> {
              throw new AssertionError();
            },
            f.bridge,
            f.leases,
            f.coordinator,
            f.reader,
            clock,
            60_000);
    var attempt = owner.begin(f.join);
    long leaseExpiry = 10_000L;
    var decision = mock(CanonicalGameplayAdmissionDecision.class);
    var lease = mock(AccountGameplayAdmissionLeaseEvidence.class);
    var committed = mock(OperationEvidence.class);
    when(decision.bindingDecisionId()).thenReturn(attempt.transitionId());
    when(decision.requestId()).thenReturn(attempt.requestId());
    when(decision.leaseKind()).thenReturn(LeaseKind.NEW_BINDING);
    when(decision.leaseEvidenceJson()).thenReturn("controlled-exact-lease");
    when(decision.leaseExpiresAtEpochMillis()).thenReturn(BigInteger.valueOf(leaseExpiry));
    when(lease.canonicalJson()).thenReturn("controlled-exact-lease");
    when(committed.originalLeaseEvidence()).thenReturn(lease);
    when(committed.bindingDecisionId()).thenReturn(attempt.transitionId());

    when(clock.millis()).thenReturn(1_000_000L);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    when(committed.state()).thenReturn(State.COMMITTED);
    when(committed.bindingDecisionId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(() -> attempt.retainFinalizedLeaseBound(decision, committed))
        .isInstanceOf(IllegalStateException.class);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    when(committed.bindingDecisionId()).thenReturn(attempt.transitionId());
    attempt.retainFinalizedLeaseBound(decision, committed);
    assertThatThrownBy(() ->
            attempt.completeOnce(() -> {
              throw new IllegalStateException("FINAL reply lost");
            }))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);

    when(clock.millis()).thenReturn(leaseExpiry);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    when(clock.millis()).thenReturn(leaseExpiry + 60_000L);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    when(clock.millis()).thenReturn(leaseExpiry + 300_000L - 1L);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    when(clock.millis()).thenReturn(leaseExpiry + 300_000L);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isTrue();
    assertThatThrownBy(
            () -> owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
        .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    assertThat(
            f.owner(
                    (a, j, l, c) -> {
                      throw new AssertionError();
                    })
                .mayReplaceExpiredLocalAttempt(attempt))
        .isFalse();
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void knownFinalMayReleaseOnlyAfterItsActualContinuityExpiry() {
    var f = new Fixture();
    var clock = mock(Clock.class);
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            (attempt, join, login, current) -> {
              throw new AssertionError();
            },
            f.bridge,
            f.leases,
            f.coordinator,
            f.reader,
            clock,
            60_000);
    var attempt = owner.begin(f.join);
    var decision = mock(CanonicalGameplayAdmissionDecision.class);
    var lease = mock(AccountGameplayAdmissionLeaseEvidence.class);
    var committed = mock(OperationEvidence.class);
    when(decision.bindingDecisionId()).thenReturn(attempt.transitionId());
    when(decision.requestId()).thenReturn(attempt.requestId());
    when(decision.leaseKind()).thenReturn(LeaseKind.NEW_BINDING);
    when(decision.leaseEvidenceJson()).thenReturn("controlled-exact-lease");
    when(decision.leaseExpiresAtEpochMillis()).thenReturn(BigInteger.valueOf(10_000L));
    when(lease.canonicalJson()).thenReturn("controlled-exact-lease");
    when(committed.originalLeaseEvidence()).thenReturn(lease);
    when(committed.bindingDecisionId()).thenReturn(attempt.transitionId());
    when(committed.state()).thenReturn(State.COMMITTED);
    attempt.retainFinalizedLeaseBound(decision, committed);
    var finalResult =
        mock(CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult.class);
    when(finalResult.transitionId()).thenReturn(attempt.transitionId());
    when(finalResult.continuityExpiresAtMillis()).thenReturn(65_000L);
    attempt.completeOnce(() -> finalResult);
    when(clock.millis()).thenReturn(64_999L);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    when(clock.millis()).thenReturn(65_000L);
    assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isTrue();
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void ordinaryPreseededPlacementRequiresExactSchemaOneAssignmentAndSelectedTarget() {
    var f = new Fixture();
    UUID tenant = UUID.randomUUID(),
        realm = UUID.randomUUID(),
        game = UUID.randomUUID(),
        version = UUID.randomUUID(),
        namespace = UUID.randomUUID(),
        assignment = UUID.randomUUID();
    when(f.target.canonicalTenantId()).thenReturn(tenant);
    when(f.target.realmId()).thenReturn(realm);
    when(f.target.worldSlug()).thenReturn("two-room");
    when(f.target.realmSlug()).thenReturn("public");
    when(f.target.canonicalGameInstanceId()).thenReturn(game);
    when(f.target.catalogRevision()).thenReturn(4L);
    when(f.target.canonicalVersionId()).thenReturn(version);
    when(f.target.playableStateNamespaceId()).thenReturn(namespace);
    when(f.target.activeWorldEpoch()).thenReturn(7L);
    var expected =
        PreseededActorAssignmentExpectedTarget.newBuilder()
            .setCanonicalTenantUuid(tenant.toString())
            .setRealmUuid(realm.toString())
            .setWorldSlug("two-room")
            .setRealmSlug("public")
            .setGameInstanceId(game.toString())
            .setCatalogRevision(4L)
            .setCanonicalVersionUuid(version.toString())
            .setFrozenPolicyDigest("a".repeat(64))
            .setPlayableStateNamespaceUuid(namespace.toString())
            .setPublishedReleaseBundleRef("retained-release")
            .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
            .build();
    var placement =
        CanonicalInitialPlayerLocationRequest.newBuilder()
            .setSchemaVersion(1)
            .setPlacementOperationUuid(UUID.randomUUID().toString())
            .setCanonicalAccountUuid(f.account.toString())
            .setCharacterUuid(UUID.randomUUID().toString())
            .setAssignmentUuid(assignment.toString())
            .setAssignmentIntentDigest("b".repeat(64))
            .setExpectedTarget(expected)
            .setActiveLifecycleEpoch(7L)
            .build();
    assertThatCode(() ->
            OrdinaryGameplayAdmissionOwner.requireOrdinaryPreseededPlacement(f.target, placement))
        .doesNotThrowAnyException();
    for (var invalid :
        List.of(
            placement.toBuilder()
                .setSchemaVersion(2)
                .setPlayerCreatedOrigin(PlayerCreatedActorOrigin.getDefaultInstance())
                .build(),
            placement.toBuilder().setSchemaVersion(3).build(),
            placement.toBuilder().setAssignmentUuid(new UUID(0, 0).toString()).build(),
            placement.toBuilder().setAssignmentIntentDigest("inexact").build(),
            placement.toBuilder()
                .setExpectedTarget(
                    expected.toBuilder()
                        .setFixturePolicySeal(
                            PreseededActorAssignmentFixturePolicySeal.getDefaultInstance()))
                .build(),
            placement.toBuilder()
                .setExpectedTarget(expected.toBuilder().clearPublishedReleaseBundleRef())
                .build(),
            placement.toBuilder()
                .setExpectedTarget(expected.toBuilder().setRealmUuid(UUID.randomUUID().toString()))
                .build(),
            placement.toBuilder()
                .setExpectedTarget(
                    expected.toBuilder().setGameInstanceId(UUID.randomUUID().toString()))
                .build(),
            placement.toBuilder().setActiveLifecycleEpoch(8L).build())) {
      assertThatThrownBy(() ->
              OrdinaryGameplayAdmissionOwner.requireOrdinaryPreseededPlacement(f.target, invalid))
          .isInstanceOf(IllegalStateException.class);
    }
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void unsupportedOrdinaryPolicyCannotDispatchPreparation() {
    var f = new Fixture();
    var owner =
        f.owner((attempt, join, login, current) -> {
          throw new AssertionError("Unsupported ordinary policy must not dispatch preparation");
        });
    for (String policy : List.of("PLAYER_CREATED", "AUTO_PROVISIONED")) {
      when(f.target.characterCreationPolicy()).thenReturn(policy);
      var attempt = owner.begin(f.join);
      assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
          .isInstanceOf(IllegalStateException.class);
    }
    when(f.target.characterCreationPolicy()).thenReturn("PRESEEDED_ONLY");
    when(f.target.playableStateScope()).thenReturn("ISOLATED");
    assertThatThrownBy(() -> owner.admit(owner.begin(f.join), f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }

  @Test
  void ordinaryAdmissionCannotPromoteFixturePlacement() {
    var f = new Fixture();
    var owner =
        f.owner((attempt, join, login, current) -> {
          var decision = mock(CanonicalGameplayAdmissionDecision.class);
          var candidate = mock(CanonicalGameplayBindingIdentity.class);
          var character = UUID.randomUUID();
          when(decision.requestId()).thenReturn(attempt.requestId());
          when(decision.bindingDecisionId()).thenReturn(attempt.transitionId());
          when(decision.candidate()).thenReturn(candidate);
          when(decision.targetEvidence()).thenReturn(f.target);
          when(candidate.sessionId()).thenReturn(attempt.sessionId().toString());
          when(candidate.accountId()).thenReturn(f.account);
          when(candidate.characterId()).thenReturn(character);
          return new OrdinaryGameplayAdmissionOwner.PreparedOriginal(
              decision,
              CanonicalInitialPlayerLocationRequest.newBuilder()
                  .setSchemaVersion(3)
                  .setCanonicalAccountUuid(f.account.toString())
                  .setCharacterUuid(character.toString())
                  .build(),
              mock(CanonicalGameplayRegionLeaseOwner.Installation.class),
              () -> mock(TenantCapacityAdmission.Request.class));
        });
    var attempt = owner.begin(f.join);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
  }
}
