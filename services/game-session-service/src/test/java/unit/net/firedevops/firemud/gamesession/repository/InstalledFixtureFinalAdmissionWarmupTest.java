package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;

class InstalledFixtureFinalAdmissionWarmupTest {
  @Test
  void currentLoginCanWarmAnOpenBarrierInstalledByAnEarlierLogin() {
    var f = new WarmupFixture();
    var proof = f.proof(f.account, f.tenant, f.namespace);
    assertThat(proof.originalRequestId()).isNotEqualTo(f.original.requestId());
    assertThat(proof.originalCallerContextId()).isNotEqualTo(f.original.callerContextId());
    assertThat(proof.originalAttemptFence()).isNotEqualTo(f.original.expectedAttemptFence());
    when(f.owner.verifyCurrentOpenForTarget(
            eq(f.account),
            eq(f.tenant),
            eq(f.namespace),
            any(Clock.class),
            any(OperationDeadline.class)))
        .thenReturn(proof);
    f.barrier.warmCurrentForPlay(f.original, f.login, f.target);
    verify(f.owner)
        .verifyCurrentOpenForTarget(
            eq(f.account),
            eq(f.tenant),
            eq(f.namespace),
            any(Clock.class),
            any(OperationDeadline.class));
  }

  @Test
  void warmupStillRejectsWrongLoginOrNonfixtureTargetBeforeLookingUpHistoricalProof() {
    var f = new WarmupFixture();
    when(f.evidence.requestId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(() -> f.barrier.warmCurrentForPlay(f.original, f.login, f.target))
        .isInstanceOf(IllegalStateException.class);
    when(f.evidence.requestId()).thenReturn(f.original.requestId());
    when(f.evidence.callerContextId()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(() -> f.barrier.warmCurrentForPlay(f.original, f.login, f.target))
        .isInstanceOf(IllegalStateException.class);
    when(f.evidence.callerContextId()).thenReturn(f.original.callerContextId());
    when(f.target.targetNamespace()).thenReturn("playable-dev");
    assertThatThrownBy(() -> f.barrier.warmCurrentForPlay(f.original, f.login, f.target))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.owner);
  }

  @Test
  void warmupStillRefusesDifferentProofScopeUnknownAndExpiredLogin() {
    var f = new WarmupFixture();
    when(f.owner.verifyCurrentOpenForTarget(
            eq(f.account),
            eq(f.tenant),
            eq(f.namespace),
            any(Clock.class),
            any(OperationDeadline.class)))
        .thenReturn(
            f.proof(UUID.randomUUID(), f.tenant, f.namespace),
            f.proof(f.account, UUID.randomUUID(), f.namespace),
            f.proof(f.account, f.tenant, UUID.randomUUID()),
            new CanonicalGameplayAccountInitialOpenProof.Refused(
                CanonicalGameplayAccountInitialOpenProof.Reason.CURRENT_CONTROL_CHANGED),
            f.proof(f.account, f.tenant, f.namespace));
    for (int i = 0; i < 4; i++) {
      assertThatThrownBy(() -> f.barrier.warmCurrentForPlay(f.original, f.login, f.target))
          .isInstanceOf(IllegalStateException.class);
    }
    when(f.evidence.expiresAtEpochSecond())
        .thenReturn(Instant.now().minusSeconds(1).getEpochSecond());
    assertThatThrownBy(() -> f.barrier.warmCurrentForPlay(f.original, f.login, f.target))
        .isInstanceOf(IllegalStateException.class);
  }

  private static final class WarmupFixture {
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    final UUID account = UUID.randomUUID();
    final UUID tenant = UUID.randomUUID();
    final UUID namespace = UUID.randomUUID();
    final InitialGameplayLoginAttemptCoordinates original =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 17L);
    final CanonicalGameplayLoginResult login = mock(CanonicalGameplayLoginResult.class);
    final CanonicalGameplayLoginResult.NonSecretEvidence evidence =
        mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
    final CanonicalPlayableTarget target = mock(CanonicalPlayableTarget.class);
    final CanonicalGameplayAccountInitialBarrierRedisOwner owner =
        mock(CanonicalGameplayAccountInitialBarrierRedisOwner.class);
    final InstalledFixtureInitialAccountBarrier barrier =
        spy(
            new InstalledFixtureInitialAccountBarrier(
                mock(DSLContext.class),
                mock(PinnedRedisClient.class),
                "dev",
                "firemud-play-12345678"));

    WarmupFixture() {
      when(login.evidence()).thenReturn(evidence);
      when(evidence.requestId()).thenReturn(original.requestId());
      when(evidence.callerContextId()).thenReturn(original.callerContextId());
      when(evidence.accountId()).thenReturn(account);
      when(evidence.expiresAtEpochSecond())
          .thenReturn(Instant.now().plusSeconds(60).getEpochSecond());
      when(target.targetNamespace()).thenReturn("dev");
      when(target.canonicalTenantId()).thenReturn(tenant);
      when(target.playableStateNamespaceId()).thenReturn(namespace);
      doReturn(owner).when(barrier).currentOwner();
    }

    CanonicalGameplayAccountInitialOpenProof.CurrentOpen proof(
        UUID account, UUID tenant, UUID namespace) {
      UUID initializer = UUID.randomUUID();
      BigInteger epoch = BigInteger.valueOf(8);
      long issued = System.currentTimeMillis();
      var value =
          CanonicalGameplayAccountInitialBarrierValue.open(
              account, tenant, namespace, "g8-" + "b".repeat(32), initializer, epoch, DIGEST);
      return new CanonicalGameplayAccountInitialOpenProof.CurrentOpen(
          initializer,
          UUID.randomUUID(),
          UUID.randomUUID(),
          9L,
          account,
          tenant,
          namespace,
          "fixture-open",
          epoch,
          BigInteger.valueOf(4),
          DIGEST,
          DIGEST,
          DIGEST,
          issued,
          issued + 30_000L,
          Deadline.after(30, TimeUnit.SECONDS),
          value.fields());
    }
  }

  @Test
  void readOnlyInitialWarmupRunsBeforeCandidateOrFinal() {
    var steps = new ArrayList<String>();
    Object admitted = new Object();
    assertThat(
            InstalledFixtureFinalAdmission.afterInitialAccountWarmup(
                () -> {
                  steps.add("current");
                  return true;
                },
                () -> steps.add("initial"),
                () -> {
                  steps.add("candidate and final");
                  return admitted;
                }))
        .isSameAs(admitted);
    assertThat(steps).containsExactly("current", "initial", "current", "candidate and final");
  }

  @Test
  void failedWarmupCannotDispatchCandidateOrAcquireLease() {
    var steps = new ArrayList<String>();
    var unavailable = new IllegalStateException("INITIAL owner unavailable");
    assertThatThrownBy(() ->
            InstalledFixtureFinalAdmission.afterInitialAccountWarmup(
                () -> true,
                () -> {
                  steps.add("initial");
                  throw unavailable;
                },
                () -> steps.add("candidate and final")))
        .isSameAs(unavailable);
    assertThat(steps).containsExactly("initial");
  }

  @Test
  void connectionMustRemainCurrentBeforeAndAfterWarmup() {
    for (boolean initiallyCurrent : List.of(true, false)) {
      var current = new AtomicBoolean(initiallyCurrent);
      var steps = new ArrayList<String>();
      assertThatThrownBy(() ->
              InstalledFixtureFinalAdmission.afterInitialAccountWarmup(
                  current::get,
                  () -> {
                    steps.add("initial");
                    current.set(false);
                  },
                  () -> steps.add("candidate and final")))
          .isInstanceOf(IllegalStateException.class);
      assertThat(steps).isEqualTo(initiallyCurrent ? List.of("initial") : List.of());
    }
  }
}
