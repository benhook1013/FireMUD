package net.firedevops.firemud.accountservice.service.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.OptionalLong;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Facts;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.Generation;
import net.firedevops.firemud.accountservice.repository.AccountCredentialAdmissionReservationRepository.SettlementClaim;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Backend;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.CredentialSourceContext;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Decision;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Outcome;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Permit;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class AccountCredentialAdmissionCoordinatorTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void recordsKnownFailureUsingOnlyOriginalDurableFactsAndSettlerAcknowledgement(
      boolean claimCommitFails) {
    var repository = mock(AccountCredentialAdmissionReservationRepository.class);
    var abuse = mock(AccountCredentialAbuseService.class);
    var retained = mock(AccountCredentialAdmissionCoordinator.RetainedFailureSettlement.class);
    var transactions = mock(PlatformTransactionManager.class);
    var claimStatus = new SimpleTransactionStatus();
    var releaseStatus = new SimpleTransactionStatus();
    when(transactions.getTransaction(any())).thenReturn(claimStatus, releaseStatus);
    var coordinator =
        new AccountCredentialAdmissionCoordinator(abuse, repository, retained, transactions);
    var policy = AccountCredentialAbuseServiceTest.policy();
    var source = new CredentialSourceContext("192.0.2.1", Transport.HTTP);
    var backend = mock(Backend.class);
    try (var key = new AccountCredentialAbuseSubjectKeys.DigestKey("test-key", new byte[32])) {
      var prepared =
          new AccountCredentialAbuseService(
                  AccountCredentialAbusePolicySource.controlled(policy, key),
                  backend,
                  Clock.fixed(policy.validFrom(), ZoneOffset.UTC))
              .prepare(source, "controlled@example.test");
      var exact = AccountCredentialAbuseSettlement.capture(prepared);
      var generation = new Generation(exact.scope(), exact.keyId(), exact.windowMillis());
      String candidate = exact.opaqueCandidate();
      UUID token = UUID.randomUUID();
      long budget = 1_000L;
      var facts =
          new Facts(exact.windowStartMillis(), exact.buckets().expiryEpochMillis(), exact.encode());
      var permit = mock(Permit.class);
      var admission =
          new AccountCredentialAdmissionCoordinator.Admission(
              generation, candidate, token, budget, permit);
      when(repository.claimSettlement(eq(generation), eq(candidate), eq(token), any(), eq(budget)))
          .thenReturn(new SettlementClaim(candidate, facts, true));
      when(retained.settle(exact)).thenReturn(true);
      when(repository.releaseSettled(eq(generation), eq(candidate), any())).thenReturn(true);

      if (claimCommitFails) {
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic claim commit failure"))
            .when(transactions)
            .commit(claimStatus);
        assertThatThrownBy(() -> coordinator.recordFailure(admission))
            .isInstanceOf(AccountCredentialAbuseRefusal.class);
      } else {
        coordinator.recordFailure(admission);
      }

      var order = inOrder(repository, retained, transactions);
      var settler = org.mockito.ArgumentCaptor.forClass(UUID.class);
      order
          .verify(repository)
          .claimSettlement(eq(generation), eq(candidate), eq(token), settler.capture(), eq(budget));
      order.verify(transactions).commit(claimStatus);
      if (claimCommitFails) {
        verify(retained, never()).settle(any());
        verify(repository, never()).releaseSettled(any(), any(), any());
        verify(transactions, never()).commit(releaseStatus);
      } else {
        order.verify(retained).settle(exact);
        order.verify(repository).releaseSettled(generation, candidate, settler.getValue());
        order.verify(transactions).commit(releaseStatus);
      }
      assertThat(settler.getValue()).isNotEqualTo(token);
      verify(abuse, never()).recordFailure(any());
    }
  }

  @Test
  void permitsOneFailureUpdateThenRequiresExpiryOfTheEntireRetainedWindow() {
    var repository = mock(AccountCredentialAdmissionReservationRepository.class);
    var retained = mock(AccountCredentialAdmissionCoordinator.RetainedFailureSettlement.class);
    var abuse = mock(AccountCredentialAbuseService.class);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(unused -> new SimpleTransactionStatus());
    var coordinator =
        new AccountCredentialAdmissionCoordinator(abuse, repository, retained, transactions);
    var source = new CredentialSourceContext("192.0.2.1", Transport.HTTP);
    String candidate = "controlled@example.test";
    var policy = AccountCredentialAbuseServiceTest.policy();
    var backend = mock(Backend.class);
    try (var key = new AccountCredentialAbuseSubjectKeys.DigestKey("test-key", new byte[32])) {
      var policySource = AccountCredentialAbusePolicySource.controlled(policy, key);
      var original =
          new AccountCredentialAbuseService(
                  policySource, backend, Clock.fixed(policy.validFrom(), ZoneOffset.UTC))
              .prepare(source, candidate);
      var settlement = AccountCredentialAbuseSettlement.capture(original);
      long expiry = settlement.buckets().expiryEpochMillis();
      long overlapping = settlement.windowStartMillis() + settlement.windowMillis();
      assertThat(overlapping).isLessThan(expiry);
      var fresh =
          new AccountCredentialAbuseService(
                  policySource, backend, Clock.fixed(Instant.ofEpochMilli(expiry), ZoneOffset.UTC))
              .prepare(source, candidate);
      var generation =
          new Generation(settlement.scope(), settlement.keyId(), settlement.windowMillis());
      String opaque = settlement.opaqueCandidate();
      var facts = new Facts(settlement.windowStartMillis(), expiry, settlement.encode());
      when(abuse.prepare(source, candidate)).thenReturn(original, original, fresh);
      when(repository.isPinned(generation)).thenReturn(true);
      when(repository.tryClaim(eq(generation), eq(opaque), any(), anyLong(), any()))
          .thenReturn(false, false, false, true);
      when(repository.claimSettlement(eq(generation), eq(opaque), isNull(), any(), anyLong()))
          .thenReturn(
              new SettlementClaim(opaque, facts, true),
              new SettlementClaim(opaque, facts, false),
              new SettlementClaim(opaque, facts, false));
      when(retained.settle(settlement)).thenReturn(false);
      when(abuse.observeRetainedWindow(settlement))
          .thenReturn(OptionalLong.empty(), OptionalLong.of(overlapping), OptionalLong.of(expiry));
      when(repository.releaseWithVerifiedWindow(eq(generation), eq(opaque), any(), eq(expiry)))
          .thenReturn(true);
      var permit = mock(Permit.class);
      when(abuse.admitPrepared(fresh)).thenReturn(new Decision(Outcome.ADMITTED, null, permit));

      assertThatThrownBy(() -> coordinator.admit(source, candidate))
          .isInstanceOfSatisfying(
              AccountCredentialAbuseRefusal.class,
              refusal -> assertThat(refusal.retryLater()).isFalse());
      assertThatThrownBy(() -> coordinator.admit(source, candidate))
          .isInstanceOfSatisfying(
              AccountCredentialAbuseRefusal.class,
              refusal -> assertThat(refusal.retryLater()).isTrue());
      verify(retained).settle(settlement);
      verify(repository, never()).releaseWithVerifiedWindow(any(), any(), any(), anyLong());
      verify(abuse, never()).admitPrepared(any());

      assertThat(coordinator.admit(source, candidate).permit()).isSameAs(permit);
      verify(retained).settle(settlement);
      verify(repository, never()).releaseSettled(any(), any(), any());
      var order = inOrder(repository, abuse);
      order
          .verify(repository)
          .releaseWithVerifiedWindow(eq(generation), eq(opaque), any(), eq(expiry));
      var freshSettlement = AccountCredentialAbuseSettlement.capture(fresh);
      var freshFacts =
          new Facts(
              freshSettlement.windowStartMillis(),
              freshSettlement.buckets().expiryEpochMillis(),
              freshSettlement.encode());
      order
          .verify(repository)
          .tryClaim(eq(generation), eq(opaque), any(), anyLong(), eq(freshFacts));
      order.verify(abuse).admitPrepared(fresh);
    }
  }
}
