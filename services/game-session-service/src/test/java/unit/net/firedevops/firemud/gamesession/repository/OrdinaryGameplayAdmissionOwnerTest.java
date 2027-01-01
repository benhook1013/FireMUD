package net.firedevops.firemud.gamesession.repository;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.account.v1.IssueDirectTextConnectScopeResponse;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence.LeaseKind;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OperationEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.FinalResult;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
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
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionRuntimeStatusRepository.Source;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginContextState;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;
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
    final CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuer =
        mock(CanonicalGameplayIssuerAdmissionBarrierRedisOwner.class);
    final OrdinaryGameplayAdmissionOwner.FinalOwners finalOwners =
        new OrdinaryGameplayAdmissionOwner.FinalOwners() {
          @Override
          public CanonicalGameplayOriginalNewFinalAdmissionCoordinator finalAdmission(
              CanonicalPlayableTarget requested) {
            assertThat(requested).isSameAs(target);
            return coordinator;
          }

          @Override
          public CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier(
              CanonicalPlayableTarget requested) {
            assertThat(requested).isSameAs(target);
            return issuer;
          }
        };
    final UUID issuerOperation = UUID.randomUUID();
    final UUID account = UUID.randomUUID();

    /** Only the retained issuer operation of this original may be asked about. */
    org.mockito.stubbing.OngoingStubbing<CanonicalGameplayIssuerAdmissionBarrierValue>
        issuerRead() {
      return when(issuer.readExistingOpen(eq(issuerOperation), any(), any()));
    }

    void issuerOpenFor(CanonicalGameplayBindingIdentity identity) {
      var open = mock(CanonicalGameplayIssuerAdmissionBarrierValue.class);
      var tenant = identity.tenantId();
      var namespace = identity.playableStateNamespaceId();
      when(open.tenantId()).thenReturn(tenant);
      when(open.playableStateNamespaceId()).thenReturn(namespace);
      doReturn(open).when(issuer).readExistingOpen(eq(issuerOperation), any(), any());
    }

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
          prepare,
          bridge,
          leases,
          finalOwners,
          reader,
          Clock.systemUTC(),
          60_000,
          (installation, target) -> {});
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
            f.finalOwners,
            f.reader,
            clock,
            60_000,
            (installation, target) -> {});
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
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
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
            f.finalOwners,
            f.reader,
            clock,
            60_000,
            (installation, served) -> {});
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
            f.finalOwners,
            f.reader,
            clock,
            60_000,
            (installation, target) -> {});
    var attempt = owner.begin(f.join);
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:01Z"));
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Preparation reply lost");
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:30Z"));
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isFalse();
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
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
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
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
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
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
  void anExpiredJoinIsReleasedOnlyWhenDurableRecordsExcludeItsAttempt() {
    var f = new Fixture();
    retainedScopeExpiry(f);
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:01Z"));
    when(clock.millis()).thenAnswer(call -> clock.instant().toEpochMilli());
    var excluded = new java.util.HashSet<UUID>();
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            new OrdinaryGameplayAdmissionOwner.PreparationOwner() {
              @Override
              public OrdinaryGameplayAdmissionOwner.PreparedOriginal prepare(
                  OrdinaryGameplayAdmissionOwner.Attempt attempt,
                  net.firedevops.firemud.gamesession.service.directtext
                          .DirectTextAuthenticatedLobbyOwner.CurrentJoin
                      join,
                  CanonicalGameplayLoginResult login,
                  java.util.function.BooleanSupplier current) {
                throw new OrdinaryGameplayAdmissionOwner.RegionStartingException();
              }

              @Override
              public boolean excludesAdmission(UUID transitionId) {
                return excluded.contains(transitionId);
              }
            },
            f.bridge,
            f.leases,
            f.finalOwners,
            f.reader,
            clock,
            60_000,
            (installation, target) -> {});
    var attempt = owner.begin(f.join);
    // The region was still settling, so the player types PLAY again until the JOIN runs out.
    for (int typed = 0; typed < 2; typed++) {
      assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.RegionStartingException.class);
    }
    excluded.add(attempt.transitionId());
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isFalse();

    when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:30Z"));
    excluded.clear();
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isFalse();
    excluded.add(attempt.transitionId());
    assertThat(owner.cancelExpiredUnstartedAttempt(attempt, f.scope, f.join.requestId())).isTrue();
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader);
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
              public boolean excludesAdmission(UUID transitionId) {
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
            f.finalOwners,
            f.reader,
            clock,
            60_000,
            (installation, target) -> {});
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
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
  }

  @Test
  void anAdmittedAttemptIsNeverReplacedForItsAge() {
    var f = new Fixture();
    var clock = mock(Clock.class);
    var owner =
        new OrdinaryGameplayAdmissionOwner(
            (attempt, join, login, current) -> {
              throw new AssertionError();
            },
            f.bridge,
            f.leases,
            f.finalOwners,
            f.reader,
            clock,
            60_000,
            (installation, target) -> {});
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
    for (long now : new long[] {64_999L, 65_000L, 10_000L + 300_000L}) {
      when(clock.millis()).thenReturn(now);
      assertThat(owner.mayReplaceExpiredLocalAttempt(attempt)).isFalse();
    }
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
  }

  @Test
  void everyUseOfRetainedAdmissionRequiresAnActiveAccountLineage() {
    var f = new Fixture();
    var decision = mock(CanonicalGameplayAdmissionDecision.class);
    var identity = mock(CanonicalGameplayBindingIdentity.class);
    when(decision.candidate()).thenReturn(identity);
    when(identity.tenantId()).thenReturn(UUID.randomUUID());
    when(identity.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
    var owner =
        f.owner((attempt, join, login, current) -> {
          throw new AssertionError("Retained admission must not prepare again");
        });
    var attempt = owner.begin(f.join);
    ReflectionTestUtils.setField(
        attempt,
        "prepared",
        new OrdinaryGameplayAdmissionOwner.PreparedOriginal(decision, null, null, 101, null));
    var selector = mock(Selector.class);
    var lineage =
        new OriginalNewLineage(
            UUID.randomUUID(), UUID.randomUUID(), 7L, "a".repeat(64), "b".repeat(64), 1L, 9L);
    long expiry = System.currentTimeMillis() + 60_000L;
    String sha = "c".repeat(64);
    var result =
        mock(CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult.class);
    when(result.transitionId()).thenReturn(attempt.transitionId());
    when(result.finalReadSelector()).thenReturn(selector);
    when(result.lineage()).thenReturn(lineage);
    when(result.finalSessionSha256()).thenReturn(sha);
    when(result.continuityExpiresAtMillis()).thenReturn(expiry);
    var retained = mock(FinalResult.class);
    when(retained.canonicalSessionSha256()).thenReturn(sha);
    when(retained.continuityExpiresAtMillis()).thenReturn(expiry);
    // Game Session's own bytes never change below; only Account's answer does.
    when(f.reader.readOrdinaryAdmission(selector, f.target.targetNamespace()))
        .thenReturn(
            new CanonicalGameplayOriginalNewFinalAdmissionReadRepository.OrdinaryAdmissionRead(
                retained, identity, f.issuerOperation));
    f.issuerOpenFor(identity);
    attempt.completeOnce(() -> result);

    var admitted =
        owner
            .recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true)
            .orElseThrow();
    owner.requireAdmitted(admitted, f.scope, f.join.requestId(), f.login, () -> true);
    verify(f.leases, times(2)).requireActiveOriginalNewLineage(lineage);

    var revoked = new IllegalStateException("Account original-new lineage is not active");
    doThrow(revoked).when(f.leases).requireActiveOriginalNewLineage(lineage);
    assertThatThrownBy(
            () -> owner.requireAdmitted(admitted, f.scope, f.join.requestId(), f.login, () -> true))
        .isSameAs(revoked);
    assertThatThrownBy(
            () -> owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true))
        .isSameAs(revoked);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true)).isSameAs(revoked);

    // The socket can also close while Account is answering.
    var connected = new java.util.concurrent.atomic.AtomicBoolean(true);
    doAnswer(
            call -> {
              connected.set(false);
              return null;
            })
        .when(f.leases)
        .requireActiveOriginalNewLineage(lineage);
    assertThatThrownBy(() ->
            owner.requireAdmitted(admitted, f.scope, f.join.requestId(), f.login, connected::get))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.bridge, f.coordinator);
  }

  @Test
  void ordinaryPreseededPlacementRequiresExactSchemaOneAssignmentAndSelectedTarget() {
    var f = new Fixture();
    var placement = preseededPlacement(f, UUID.randomUUID());
    var expected = placement.getExpectedTarget();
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
              101,
              () -> mock(TenantCapacityAdmission.Request.class));
        });
    var attempt = owner.begin(f.join);
    assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.bridge, f.leases, f.coordinator, f.reader, f.issuer);
  }

  /** The exact published target and the placement of its already assigned character. */
  private static CanonicalInitialPlayerLocationRequest preseededPlacement(
      Fixture f, UUID character) {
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
    return CanonicalInitialPlayerLocationRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(UUID.randomUUID().toString())
        .setCanonicalAccountUuid(f.account.toString())
        .setCharacterUuid(character.toString())
        .setAssignmentUuid(assignment.toString())
        .setAssignmentIntentDigest("b".repeat(64))
        .setExpectedTarget(expected)
        .setActiveLifecycleEpoch(7L)
        .build();
  }

  /** One prepared original whose upstream steps succeed; only the final coordinator is scripted. */
  private static final class PreparedFixture implements AutoCloseable {
    static final long LEASE_EXPIRY = 10_000L;
    final Fixture f = new Fixture();
    final Clock clock = mock(Clock.class);
    final CanonicalGameplayAdmissionDecision decision =
        mock(CanonicalGameplayAdmissionDecision.class);
    final CanonicalGameplayBindingIdentity candidate = mock(CanonicalGameplayBindingIdentity.class);
    final TenantCapacityAdmission.Request capacity = mock(TenantCapacityAdmission.Request.class);
    final CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult result =
        mock(CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult.class);
    final MockedStatic<RuntimePlayerAdmissionEntitlementEvidence> entitlement =
        mockStatic(RuntimePlayerAdmissionEntitlementEvidence.class);
    final MockedStatic<OriginalNewCapacityExecution> execution =
        mockStatic(OriginalNewCapacityExecution.class);
    final AtomicInteger preparations = new AtomicInteger();
    final OrdinaryGameplayAdmissionOwner owner;
    final OrdinaryGameplayAdmissionOwner.Attempt attempt;
    final CanonicalGameplayRegionLeaseOwner regionOwner =
        mock(CanonicalGameplayRegionLeaseOwner.class);
    final CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation =
        mock(CanonicalGameplayRegionIncarnationSource.StableEvidence.class);
    Installation installation;

    java.util.function.Consumer<Installation> afterFinal = ignored -> {};

    Installation installed(
        UUID transition, CanonicalInitialPlayerLocationRequest placement, Source source, long fence)
        throws Exception {
      var status = mock(CanonicalGameplayRegionRuntimeStatus.class);
      when(status.regionEpoch()).thenReturn(1L);
      when(status.executorFence()).thenReturn(BigInteger.valueOf(fence));
      var constructor = Installation.class.getDeclaredConstructors()[0];
      constructor.setAccessible(true);
      return (Installation)
          constructor.newInstance(
              regionOwner,
              transition,
              placement,
              mock(
                  net.firedevops.firemud.gamesession.binding
                      .CanonicalGameplayBindingProvisionalCasEvidence.class),
              source,
              incarnation,
              null,
              mock(CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant.class),
              status,
              null);
    }

    PreparedFixture() throws Exception {
      owner =
          new OrdinaryGameplayAdmissionOwner(
              (original, join, login, current) -> {
                preparations.incrementAndGet();
                return new OrdinaryGameplayAdmissionOwner.PreparedOriginal(
                    decision, installation.worldRequest, installation, 101, () -> capacity);
              },
              f.bridge,
              f.leases,
              f.finalOwners,
              f.reader,
              clock,
              60_000,
              (installation, target) -> afterFinal.accept(installation));
      attempt = owner.begin(f.join);
      var character = UUID.randomUUID();
      var placement = preseededPlacement(f, character);
      when(candidate.tenantId()).thenReturn(UUID.randomUUID());
      when(candidate.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
      when(candidate.gameInstanceId()).thenReturn(UUID.randomUUID());
      when(candidate.regionId()).thenReturn(UUID.randomUUID());
      when(candidate.regionEpoch()).thenReturn(BigInteger.ONE);
      when(candidate.sessionId()).thenReturn(attempt.sessionId().toString());
      when(candidate.accountId()).thenReturn(f.account);
      when(candidate.characterId()).thenReturn(character);
      var tenant = candidate.tenantId();
      var instance = candidate.gameInstanceId();
      var lifecycle =
          new WorldCanonicalInstanceLifecycleEvidence.Request(
              WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
              UUID.randomUUID(),
              "test",
              tenant,
              "test-world",
              instance,
              candidate.playableStateNamespaceId(),
              "SHARED",
              true,
              "test-admission",
              UUID.randomUUID(),
              "sha256:" + "1".repeat(64),
              "sha256:" + "2".repeat(64),
              "sha256:" + "3".repeat(64));
      var source =
          new Source(
              tenant,
              instance,
              UUID.randomUUID(),
              candidate.regionId(),
              7L,
              1L,
              lifecycle,
              UUID.randomUUID(),
              "4".repeat(64),
              "sha256:" + "5".repeat(64));
      installation = installed(attempt.transitionId(), placement, source, 1L);
      when(decision.requestId()).thenReturn(attempt.requestId());
      when(decision.bindingDecisionId()).thenReturn(attempt.transitionId());
      when(decision.candidate()).thenReturn(candidate);
      when(decision.targetEvidence()).thenReturn(f.target);
      when(decision.leaseKind()).thenReturn(LeaseKind.NEW_BINDING);
      when(decision.leaseEvidenceJson()).thenReturn("controlled-exact-lease");
      when(decision.leaseExpiresAtEpochMillis()).thenReturn(BigInteger.valueOf(LEASE_EXPIRY));
      var lease = mock(AccountGameplayAdmissionLeaseEvidence.class);
      when(lease.canonicalJson()).thenReturn("controlled-exact-lease");
      var committed = mock(OperationEvidence.class);
      when(committed.state()).thenReturn(State.COMMITTED);
      when(committed.bindingDecisionId()).thenReturn(attempt.transitionId());
      when(committed.originalLeaseEvidence()).thenReturn(lease);
      when(f.leases.finalizeLease(any(), any(), any())).thenReturn(committed);
      when(f.login.compactJwtBytes()).thenAnswer(ignored -> "controlled".getBytes(US_ASCII));
      when(capacity.admissionAttemptId()).thenReturn(attempt.capacityAttemptId());
      when(capacity.evidence()).thenReturn(mock(TenantCapacityAdmission.Evidence.class));
      entitlement
          .when(() -> RuntimePlayerAdmissionEntitlementEvidence.parseCanonical(any()))
          .thenReturn(mock(RuntimePlayerAdmissionEntitlementEvidence.class));
      when(result.transitionId()).thenReturn(attempt.transitionId());
      when(result.finalSessionSha256()).thenReturn("a".repeat(64));
      when(result.continuityExpiresAtMillis()).thenReturn(60_000L);
      var read = mock(CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.FinalResult.class);
      when(read.canonicalSessionSha256()).thenReturn("a".repeat(64));
      when(read.continuityExpiresAtMillis()).thenReturn(60_000L);
      when(f.reader.readOrdinaryAdmission(any(), any()))
          .thenReturn(
              new CanonicalGameplayOriginalNewFinalAdmissionReadRepository.OrdinaryAdmissionRead(
                  read, candidate, f.issuerOperation));
      f.issuerOpenFor(candidate);
      when(clock.millis()).thenReturn(1_000L);
      when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(clock.millis()));
    }

    org.mockito.stubbing.OngoingStubbing<
            CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult>
        exactFinal() {
      return when(
          f.coordinator.completeOriginalNew(
              decision, "controlled", installation, 60_000L, LEASE_EXPIRY, capacity));
    }

    java.util.Optional<OrdinaryGameplayAdmissionOwner.Admitted> recover() {
      return owner.recoverAdmitted(attempt, f.scope, f.join.requestId(), f.login, () -> true);
    }

    void loseFirstFinalReply() {
      assertThatThrownBy(() -> owner.admit(attempt, f.join, f.login, () -> true))
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class);
    }

    void verifyFinalDispatches(int expected) {
      verify(f.coordinator, times(expected))
          .completeOriginalNew(any(), any(), any(), anyLong(), anyLong(), any());
    }

    @Override
    public void close() {
      execution.close();
      entitlement.close();
    }
  }

  @Test
  void moreCompletionsThanTheCapacityOwnerAdmitsWaitForTheirTurn() throws Exception {
    var owner =
        new Fixture()
            .owner((attempt, join, login, current) -> {
              throw new AssertionError("No preparation expected");
            });
    int players = 6;
    var running = new AtomicInteger();
    var most = new AtomicInteger();
    var bothEntered = new CountDownLatch(2);
    try (var together = java.util.concurrent.Executors.newFixedThreadPool(players)) {
      var completed = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int player = 0; player < players; player++) {
        completed.add(
            together.submit(() ->
                owner.inTurn(
                    10_000L,
                    () -> {
                      most.accumulateAndGet(running.incrementAndGet(), Math::max);
                      try {
                        bothEntered.countDown();
                        assertThat(bothEntered.await(5, TimeUnit.SECONDS)).isTrue();
                        return true;
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(
                            "Interrupted while waiting for both turns", interrupted);
                      } finally {
                        running.decrementAndGet();
                      }
                    })));
      }
      for (var completion : completed) assertThat(completion.get()).isTrue();
    }
    assertThat(most).hasValue(2);

    // Nested turns stand in for two slow players. The third gets no turn and dispatches nothing.
    var dispatched = new AtomicInteger();
    owner.inTurn(
        0L,
        () ->
            owner.inTurn(
                0L,
                () -> {
                  assertThatThrownBy(() -> owner.inTurn(1L, dispatched::incrementAndGet))
                      .isInstanceOf(IllegalStateException.class);
                  return null;
                }));
    assertThat(dispatched).hasValue(0);
    assertThat(owner.inTurn(0L, dispatched::incrementAndGet)).isEqualTo(1);
  }

  /** First OPENs use the same execution slots as FINALs, so they must leave two of them free. */
  @Test
  void aFirstOpenWaitsForACompletionTurnBeforeItUsesASlot() {
    var f = new Fixture();
    var account = f.account;
    var tenant = UUID.randomUUID();
    var instance = UUID.randomUUID();
    when(f.target.canonicalTenantId()).thenReturn(tenant);
    when(f.target.canonicalGameInstanceId()).thenReturn(instance);
    when(f.target.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
    var placement =
        CanonicalInitialPlayerLocationRequest.newBuilder()
            .setSchemaVersion(1)
            .setCanonicalAccountUuid(account.toString());
    placement
        .getExpectedTargetBuilder()
        .setCanonicalTenantUuid(f.target.canonicalTenantId().toString())
        .setGameInstanceId(f.target.canonicalGameInstanceId().toString())
        .setPlayableStateNamespaceUuid(f.target.playableStateNamespaceId().toString());
    var region = mock(ResolvedRegion.class);
    when(region.observation())
        .thenReturn(
            CanonicalInitialPlayerLocationRegionResponse.newBuilder()
                .setExpectedTarget(placement.getExpectedTarget())
                .build());
    var lifecycle = mock(WorldCanonicalInstanceLifecycleEvidence.Request.class);
    when(lifecycle.canonicalTenantId()).thenReturn(tenant);
    when(lifecycle.canonicalGameInstanceId()).thenReturn(instance);
    var assignment = mock(CanonicalRegionBootstrapAssignmentResolver.Assignment.class);
    when(assignment.canonicalRegionId()).thenReturn(UUID.randomUUID());
    when(assignment.operationalRegionId()).thenReturn(UUID.randomUUID());
    when(assignment.lifecycleEpoch()).thenReturn(1L);
    when(assignment.request()).thenReturn(lifecycle);
    when(assignment.captureId()).thenReturn(UUID.randomUUID());
    when(assignment.graphSha256()).thenReturn("a".repeat(64));
    when(assignment.preparationInputDigest()).thenReturn("sha256:" + "b".repeat(64));
    when(region.lifecycleAssignment()).thenReturn(assignment);
    var registration = mock(FirstWalkInstanceSourceCodec.Identity.class);
    var serving = mock(FirstWalkInstanceSourceCodec.Result.class);
    when(serving.identity()).thenReturn(registration);
    var firstWalk = mock(OrdinaryFirstWalkCurrentness.class);
    when(firstWalk.requireServing(any(), any())).thenReturn(serving);

    var owner =
        f.owner((attempt, join, login, current) -> {
          throw new AssertionError("No preparation expected");
        });
    var opens = new AtomicInteger();
    var accounts = mock(OrdinaryDevCurrentJoinAccountOwner.class);
    org.mockito.Mockito.doAnswer(
            call -> {
              opens.incrementAndGet();
              // One turn is held outside and this OPEN has the other.
              assertThatThrownBy(() -> owner.inTurn(0L, () -> null))
                  .isInstanceOf(IllegalStateException.class);
              throw new IllegalStateException("first OPEN reached");
            })
        .when(accounts)
        .requireInitialOpen(any(), any(), any(), any());
    var preparation =
        new OrdinaryDevProvisionalAdmissionOwner(
            mock(org.jooq.DSLContext.class),
            mock(OrdinaryFirstWalkIssuerBootstrap.class),
            firstWalk,
            accounts,
            f.leases,
            mock(CanonicalGameplayTenantGameplayTagRepository.class),
            mock(OrdinaryGameplayRegionCustody.class),
            mock(ExpiredGameplayAdmissionSettlementOwner.class));
    var attempt = owner.begin(f.join);
    org.assertj.core.api.ThrowableAssert.ThrowingCallable prepare =
        () ->
            preparation.prepare(
                attempt,
                f.join,
                f.login,
                () -> true,
                placement.build(),
                region,
                registration,
                io.grpc.Deadline.after(5, TimeUnit.SECONDS));

    owner.<Void>inTurn(
        0L,
        () -> {
          owner.<Void>inTurn(
              0L,
              () -> {
                assertThatThrownBy(() ->
                        preparation.prepare(
                            attempt,
                            f.join,
                            f.login,
                            () -> true,
                            placement.build(),
                            region,
                            registration,
                            io.grpc.Deadline.after(300, TimeUnit.MILLISECONDS)))
                    .isInstanceOf(IllegalStateException.class);
                assertThat(opens).hasValue(0);
                return null;
              });
          assertThatThrownBy(prepare).hasMessage("first OPEN reached");
          return null;
        });
    assertThat(opens).hasValue(1);
  }

  @Test
  void aPlayKeepsItsTurnFromBeforeItsLeaseThroughEveryRepeatedStep() throws Exception {
    var leasing = new java.util.concurrent.Semaphore(0);
    var mayFail = new CountDownLatch(1);
    var tries = new java.util.concurrent.ConcurrentHashMap<UUID, Integer>();
    var owners = new java.util.concurrent.atomic.AtomicReference<OrdinaryGameplayAdmissionOwner>();
    OrdinaryGameplayAdmissionOwner.PreparationOwner preparation =
        (attempt, join, login, current) -> {
          attempt.keepTurn(io.grpc.Deadline.after(10, TimeUnit.SECONDS));
          if (tries.merge(attempt.transitionId(), 1, Integer::sum) == 1) {
            leasing.release();
            try {
              assertThat(mayFail.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
              throw new AssertionError(interrupted);
            }
            // Another player's step held what this one needed.
            throw new IllegalStateException(
                io.grpc.Status.UNAVAILABLE.withDescription("crowded").asRuntimeException());
          }
          // Any step that asks for a turn runs in the one this PLAY still has.
          owners.get().inTurn(0L, () -> null);
          throw new IllegalStateException("refused for good");
        };
    var fixtures = List.of(new Fixture(), new Fixture(), new Fixture());
    var owner = fixtures.getFirst().owner(preparation);
    owners.set(owner);
    try (var together = java.util.concurrent.Executors.newFixedThreadPool(3)) {
      var plays = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (var f : fixtures) {
        plays.add(
            together.submit(() -> owner.admit(owner.begin(f.join), f.join, f.login, () -> true)));
      }
      try {
        assertThat(leasing.tryAcquire(2, 10, TimeUnit.SECONDS)).isTrue();
        // The third player has no turn, so it must not have started the seconds of a lease.
        assertThat(leasing.tryAcquire(200, TimeUnit.MILLISECONDS)).isFalse();
      } finally {
        mayFail.countDown();
      }
      for (var play : plays) {
        assertThatThrownBy(play::get).hasRootCauseMessage("refused for good");
      }
    }
    assertThat(tries).hasSize(3);
    assertThat(tries.values()).containsOnly(2);
    // Every turn came back.
    assertThat(owner.<Integer>inTurn(0L, () -> owner.inTurn(0L, () -> 1))).isEqualTo(1);
  }

  @Test
  void repeatedPlayAfterGrantExpiryRequestsOnlySchedulerDiscoveryForTheSameFinal()
      throws Exception {
    var regionOwner = mock(CanonicalGameplayRegionLeaseOwner.class);
    var scheduler = mock(RegionalLeaseOwner.class);
    when(regionOwner.scheduler()).thenReturn(scheduler);
    try (var p = new PreparedFixture();
        var custody = new OrdinaryGameplayRegionCustody(regionOwner, null, p.clock)) {
      var installed = p.installation;
      var transition = p.attempt.transitionId();
      long deadline = PreparedFixture.LEASE_EXPIRY;
      when(regionOwner.installForTransition(
              null, transition, installed.worldRequest, null, deadline))
          .thenReturn(installed);
      custody.install(p.candidate, transition, installed.worldRequest, deadline);
      p.afterFinal = custody::admitted;
      p.exactFinal().thenReturn(p.result);
      var unavailable = new IllegalStateException("Grant not confirmed");
      org.mockito.Mockito.doThrow(unavailable).when(installed.grant).handoffTo(scheduler);
      when(regionOwner.isRegionGrantLive(org.mockito.ArgumentMatchers.eq(installed), anyLong()))
          .thenThrow(new IllegalStateException("Read unavailable"))
          .thenReturn(false);
      assertThatThrownBy(() -> p.owner.admit(p.attempt, p.f.join, p.f.login, () -> true))
          .isSameAs(unavailable);
      verify(scheduler, org.mockito.Mockito.never()).requestTransfer(any(), anyLong());

      // The original grant is now definitively gone, while this FINAL remains current.
      when(p.clock.millis()).thenReturn(PreparedFixture.LEASE_EXPIRY + 1);
      assertThat(
              p.owner
                  .requireAdmitted(
                      p.recover().orElseThrow(),
                      p.f.scope,
                      p.f.join.requestId(),
                      p.f.login,
                      () -> true)
                  .originalTransitionId())
          .isEqualTo(transition);
      verify(scheduler).requestTransfer(installed.source, 1L);
      assertThat(custody.serving(OrdinaryGameplayRegionCustody.Region.of(p.candidate))).isEmpty();
      p.verifyFinalDispatches(1);
      assertThat(p.preparations).hasValue(1);
    }
  }

  @ParameterizedTest
  @CsvSource({"2, 2", "1, 1"})
  void aDifferentEpochOrUnchangedFenceCannotSettleTheNotification(long epoch, long fence)
      throws Exception {
    var scheduler = mock(RegionalLeaseOwner.class);
    try (var p = new PreparedFixture();
        var custody = new OrdinaryGameplayRegionCustody(p.regionOwner, null, p.clock)) {
      var original = p.installation;
      var other = p.installed(UUID.randomUUID(), original.worldRequest, original.source, fence);
      when(other.status.regionEpoch()).thenReturn(epoch);
      when(p.regionOwner.scheduler()).thenReturn(scheduler);
      when(scheduler.isActive(other.grant)).thenReturn(true);
      long deadline = PreparedFixture.LEASE_EXPIRY;
      when(p.regionOwner.installForTransition(
              null, other.transitionId, other.worldRequest, null, deadline))
          .thenReturn(other);
      custody.install(p.candidate, other.transitionId, other.worldRequest, deadline);
      assertThatThrownBy(() -> custody.admitted(original))
          .isInstanceOf(IllegalStateException.class);
      verify(p.regionOwner, never()).isRegionGrantLive(eq(original), anyLong());
      verifyNoInteractions(scheduler);
    }
  }

  @Test
  void retainedFinalRecoversOnlyWithAConfirmedSameEpochSuccessor() throws Exception {
    var scheduler = mock(RegionalLeaseOwner.class);
    var transfers = mock(CanonicalGameplayRegionOwnerTransferCoordinator.class);
    try (var p = new PreparedFixture();
        var custody = new OrdinaryGameplayRegionCustody(p.regionOwner, transfers, p.clock)) {
      var original = p.installation;
      var lineage = mock(OriginalNewLineage.class);
      when(p.result.lineage()).thenReturn(lineage);
      when(p.decision.bindingGeneration()).thenReturn(BigInteger.TEN);
      p.exactFinal().thenReturn(p.result);
      p.afterFinal = custody::admitted;

      // Only the successor occupies the slot by the time the original FINAL is reported.
      var successor = p.installed(UUID.randomUUID(), original.worldRequest, original.source, 2L);
      long deadline = PreparedFixture.LEASE_EXPIRY;
      when(p.regionOwner.scheduler()).thenReturn(scheduler);
      when(p.regionOwner.installForTransition(
              null, successor.transitionId, successor.worldRequest, transfers, deadline))
          .thenReturn(successor);
      custody.install(p.candidate, successor.transitionId, successor.worldRequest, deadline);
      var region = OrdinaryGameplayRegionCustody.Region.of(p.candidate);
      var unknown = new IllegalStateException("No answer");
      when(p.regionOwner.isRegionGrantLive(eq(original), anyLong()))
          .thenThrow(unknown)
          .thenReturn(true, false);
      when(scheduler.isActive(successor.grant)).thenReturn(false, true);

      assertThatThrownBy(() -> p.owner.admit(p.attempt, p.f.join, p.f.login, () -> true))
          .isSameAs(unknown);
      when(p.clock.millis()).thenReturn(deadline + 1);
      assertThatThrownBy(p::recover).isInstanceOf(IllegalStateException.class);
      verifyNoInteractions(scheduler);
      assertThatThrownBy(p::recover).isInstanceOf(IllegalStateException.class);

      var recovered = p.recover().orElseThrow();
      assertThat(p.attempt.possiblyAdmittedTransition()).contains(original.transitionId);
      assertThat(recovered.lineage()).isSameAs(lineage);
      assertThat(recovered.binding().identity()).isSameAs(p.candidate);
      assertThat(recovered.binding().bindingGeneration()).isEqualTo(BigInteger.TEN);
      assertThat(recovered.requestId()).isEqualTo(p.attempt.requestId());
      verify(p.f.leases, times(4)).requireActiveOriginalNewLineage(lineage);
      verify(scheduler, times(2)).isActive(successor.grant);
      verify(scheduler, never()).requestTransfer(any(), anyLong());
      verify(original.grant, never()).handoffTo(any());
      verify(successor.grant, never()).handoffTo(any());
      assertThat(custody.serving(region)).containsSame(successor);
      assertThatThrownBy(() -> custody.handoff(region, original))
          .isInstanceOf(IllegalStateException.class);
      p.verifyFinalDispatches(1);
      assertThat(p.preparations).hasValue(1);
    }
  }

  @Test
  void unresolvedFinalIsFinishedByRepeatingOnlyTheExactOriginalUnderItsLiveLease()
      throws Exception {
    try (var p = new PreparedFixture()) {
      var lost = new IllegalStateException("FINAL reply lost");
      var stillUncertain = new IllegalStateException("Account confirmation lost");
      p.exactFinal().thenThrow(lost).thenThrow(stillUncertain).thenReturn(p.result);
      p.loseFirstFinalReply();
      // An expired menu or JOIN cannot matter to an original that was already dispatched.
      when(p.f.scope.original()).thenThrow(new IllegalStateException("Original scope expired"));
      assertThatThrownBy(p::recover)
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class)
          .hasCause(stillUncertain);
      assertThat(p.attempt.admittedTransition()).isEmpty();
      when(p.clock.millis()).thenReturn(PreparedFixture.LEASE_EXPIRY - 1L);
      var recovered = p.recover().orElseThrow();
      assertThat(p.attempt.admittedTransition()).isEqualTo(p.attempt.possiblyAdmittedTransition());
      assertThat(
              p.owner
                  .requireAdmitted(
                      recovered, p.f.scope, p.f.join.requestId(), p.f.login, () -> true)
                  .originalTransitionId())
          .isEqualTo(p.attempt.transitionId());
      // Once known, the retained result is reread and never dispatched again.
      assertThat(p.recover()).isPresent();
      p.verifyFinalDispatches(3);
      assertThat(p.preparations).hasValue(1);
      verify(p.f.bridge, times(1)).bridge(p.installation);
      verify(p.f.leases, times(1)).finalizeLease(any(), any(), any());
    }
  }

  @Test
  void everyUseOfRetainedAdmissionRequiresTheIssuerToStayOpenForItsOwnTarget() throws Throwable {
    try (var p = new PreparedFixture()) {
      p.exactFinal().thenReturn(p.result);
      var admitted = p.owner.admit(p.attempt, p.f.join, p.f.login, () -> true);
      org.junit.jupiter.api.function.Executable use =
          () ->
              p.owner.requireAdmitted(
                  admitted, p.f.scope, p.f.join.requestId(), p.f.login, () -> true);
      use.execute();
      // A connected player keeps playing long after the resume window ended.
      long nextDay = p.result.continuityExpiresAtMillis() + 86_400_000L;
      when(p.clock.millis()).thenReturn(nextDay);
      use.execute();

      // A cutoff changes neither the retained final session nor the Account lineage.
      var closed = new IllegalStateException("Issuer admission is not OPEN");
      p.f.issuerRead().thenThrow(closed);
      assertThatThrownBy(use::execute).isSameAs(closed);
      assertThatThrownBy(p::recover).isSameAs(closed);

      var own = p.candidate;
      for (boolean otherTenant : new boolean[] {true, false}) {
        var tenantId = otherTenant ? UUID.randomUUID() : own.tenantId();
        var namespaceId = otherTenant ? own.playableStateNamespaceId() : UUID.randomUUID();
        var other = mock(CanonicalGameplayBindingIdentity.class);
        when(other.tenantId()).thenReturn(tenantId);
        when(other.playableStateNamespaceId()).thenReturn(namespaceId);
        p.f.issuerOpenFor(other);
        assertThatThrownBy(use::execute).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(p::recover).isInstanceOf(IllegalStateException.class);
      }
      p.verifyFinalDispatches(1);
    }
  }

  @Test
  void unresolvedFinalIsNeverRepeatedAfterItsLeaseOrForAnotherConnection() throws Exception {
    try (var p = new PreparedFixture()) {
      p.exactFinal().thenThrow(new IllegalStateException("FINAL reply lost")).thenReturn(p.result);
      p.loseFirstFinalReply();
      assertThatThrownBy(() ->
              p.owner.recoverAdmitted(
                  p.attempt, p.f.scope, p.f.join.requestId(), p.f.login, () -> false))
          .isInstanceOf(IllegalStateException.class);
      // The connection closes while its recovery waits for a turn.
      var checks = new AtomicInteger();
      assertThatThrownBy(() ->
              p.owner.recoverAdmitted(
                  p.attempt,
                  p.f.scope,
                  p.f.join.requestId(),
                  p.f.login,
                  () -> checks.incrementAndGet() == 1))
          .isInstanceOf(IllegalStateException.class);
      assertThat(checks).hasValue(2);
      assertThatThrownBy(() ->
              p.owner.recoverAdmitted(
                  p.attempt, p.f.scope, UUID.randomUUID(), p.f.login, () -> true))
          .isInstanceOf(IllegalStateException.class);
      when(p.clock.millis()).thenReturn(PreparedFixture.LEASE_EXPIRY);
      assertThatThrownBy(p::recover)
          .isInstanceOf(OrdinaryGameplayAdmissionOwner.RecoveryRequiredException.class)
          .hasNoCause();
      assertThat(p.owner.mayReplaceExpiredLocalAttempt(p.attempt)).isFalse();
      p.verifyFinalDispatches(1);
      verifyNoInteractions(p.f.reader);
      when(p.clock.millis()).thenReturn(PreparedFixture.LEASE_EXPIRY + 300_000L);
      assertThat(p.owner.mayReplaceExpiredLocalAttempt(p.attempt)).isTrue();
    }
  }
}
