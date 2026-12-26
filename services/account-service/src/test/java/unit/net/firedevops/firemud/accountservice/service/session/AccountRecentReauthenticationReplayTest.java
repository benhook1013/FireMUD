package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountIdentityProvenance;
import net.firedevops.firemud.accountservice.entity.AccountLifecycleState;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.IssuanceFence;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.ScopeState;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAdmissionCoordinator;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Controlled replay orchestration; real MAC/custody and physical storage have separate proofs. */
class AccountRecentReauthenticationReplayTest {
  @Test
  void freshPrimaryAuthenticationReadsBackItsExactMacWithoutEnteringReplayBudget() {
    var f = new Fixture();
    Account account = new Account();
    account.setId(1L);
    account.setAccountUuid(f.account);
    account.setAccountUuidSourceNumericId(account.getId());
    account.setAccountUuidProvenance(AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT);
    account.setEmail("person@example.test");
    when(f.accounts.findByAccountUuidForUpdate(f.account)).thenReturn(Optional.of(account));
    var authenticated = mock(AccountServiceImpl.ControlUiPrimaryIdentity.class);
    when(authenticated.accountId()).thenReturn(f.account);
    when(f.primary.authenticateControlUiPrimaryIdentity("person@example.test", "test-only-secret"))
        .thenReturn(authenticated);
    var policy =
        AccountRecentReauthenticationPolicy.resolve(
            new AccountRecentReauthenticationPolicy.PlatformValue(1L, 300L, 30L),
            new AccountRecentReauthenticationPolicy.DeploymentValue(1L, 300L, 30L));
    when(f.policies.resolveCurrentForPurpose(AccountRecentReauthenticationPolicy.PURPOSE))
        .thenReturn(policy);
    var scope = AuthorityScope.account(f.account);
    var authority = new ScopeState(scope, 2L, 3L, new IssuanceFence(f.account, 5L, 7L));
    when(f.generations.read(scope)).thenReturn(authority);
    var payload =
        AccountRecentReauthenticationRepository.requestPayload(
            f.requestId, f.account, f.purpose, f.operation);
    var credentialFrame = credentialFrame(payload);
    var expectedMac =
        AccountRecentReauthenticationRepository.digest(credentialFrame)
            .substring("sha256:".length());
    var retained = new AtomicReference<AccountRecentReauthenticationEvidence>();
    var retainedProof = new AtomicReference<AccountRecentReauthenticationRepository.ReplayProof>();
    doAnswer(
            call -> {
              retained.set(call.getArgument(0));
              retainedProof.set(call.getArgument(2));
              assertThat(call.<byte[]>getArgument(1)).containsExactly(payload);
              assertThat(retained.get().requestDigest())
                  .isEqualTo(AccountRecentReauthenticationRepository.digest(payload));
              assertThat(retainedProof.get().keyId()).isEqualTo("prior-key");
              assertThat(retainedProof.get().mac().equals(expectedMac)).isTrue();
              return null;
            })
        .when(f.repository)
        .insert(any(), any(), any());
    when(f.repository.findByRequest(f.requestId))
        .thenAnswer(ignored -> Optional.ofNullable(retained.get()));
    when(f.repository.readExactOriginal(any()))
        .thenAnswer(call -> {
          assertThat(call.<AccountRecentReauthenticationEvidence>getArgument(0))
              .isSameAs(retained.get());
          return retained.get();
        });
    when(f.repository.findReplayProof(any()))
        .thenAnswer(call -> {
          assertThat(call.<AccountRecentReauthenticationEvidence>getArgument(0))
              .isSameAs(retained.get());
          return Optional.ofNullable(retainedProof.get());
        });
    when(f.crypto.currentKeyId()).thenReturn("prior-key");
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenAnswer(call -> {
          assertThat(java.util.Arrays.equals(call.<byte[]>getArgument(1), credentialFrame))
              .as("fresh and readback MAC inputs bind the requested credentials and identity")
              .isTrue();
          return expectedMac;
        });

    assertThat(f.service.reauthenticate(f.request(f.operation))).isSameAs(retained.get());

    var order = inOrder(f.accounts, f.repository, f.primary);
    order.verify(f.accounts).findByAccountUuidForUpdate(f.account);
    order.verify(f.repository).lockRequest(f.requestId);
    order.verify(f.repository).lockCreationOperation(f.operation);
    order
        .verify(f.primary)
        .authenticateControlUiPrimaryIdentity("person@example.test", "test-only-secret");
    var inserted = ArgumentCaptor.forClass(AccountRecentReauthenticationEvidence.class);
    order.verify(f.repository).insert(inserted.capture(), any(), any());
    var evidence = inserted.getValue();
    assertThat(evidence.requestId()).isEqualTo(f.requestId);
    assertThat(evidence.accountId()).isEqualTo(f.account);
    assertThat(evidence.creationOperationId()).isEqualTo(f.operation);
    assertThat(evidence.identityProvenance()).isEqualTo(account.getAccountUuidProvenance());
    assertThat(evidence.identitySourceNumericId()).isEqualTo(account.getId());
    assertThat(evidence.accountAuthorityGeneration()).isEqualTo(2L);
    assertThat(evidence.accountAuthoritySourceVersion()).isEqualTo(3L);
    assertThat(evidence.issuanceFence()).isEqualTo(5L);
    assertThat(evidence.issuanceFenceSourceVersion()).isEqualTo(7L);
    verify(f.repository).readExactOriginal(retained.get());
    verify(f.crypto, times(2)).recentReauthenticationRequestMac(eq("prior-key"), any());
    verify(f.repository, never()).countReplayFailures(any());
    verify(f.repository, never()).recordReplayFailure(any());
  }

  @Test
  void operatorReplayNeedsNoAdmissionOrCredentialCheck() {
    var f = new Fixture();
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenReturn("a".repeat(64));
    assertThat(f.reauthenticateOperator()).isSameAs(f.evidence);
    verifyNoInteractions(f.primary, f.abuse, f.custody);
  }

  @Test
  void operatorDenialCommitsLocallyThenSpendsTheSharedBudget() {
    var f = new Fixture();
    var admission = f.freshOperatorAttempt();
    when(f.primary.authenticateControlUiPrimaryIdentity(
            eq("person@example.test"), eq("test-only-secret"), any(Runnable.class)))
        .thenAnswer(call -> {
          call.getArgument(2, Runnable.class).run();
          throw new AuthenticationException("AUTH_INVALID_CREDENTIALS", "Invalid credentials");
        });
    assertThatThrownBy(f::reauthenticateOperator).isInstanceOf(AuthenticationException.class);
    var order = inOrder(f.transactions, f.custody, f.accounts, f.primary);
    order.verify(f.transactions).commit(any());
    order
        .verify(f.custody)
        .admit(
            new AccountCredentialAbuseService.CredentialSourceContext(
                DevOperatorInvocationFixture.ADDRESS, AccountCredentialAbuseService.Transport.HTTP),
            "person@example.test");
    order.verify(f.custody).lockVerification(admission);
    order.verify(f.accounts).findByAccountUuidForUpdate(f.account);
    order.verify(f.primary).authenticateControlUiPrimaryIdentity(any(), any(), any(Runnable.class));
    order.verify(f.transactions).commit(any());
    order.verify(f.custody).recordFailure(admission);
    verify(f.custody, never()).completeVerificationWithoutFailure(any());
    verify(f.repository, never()).insert(any(), any(), any());
  }

  @Test
  void operatorAttemptIsReleasedWhenNoCredentialWasCheckedOrItWasCorrect() {
    // Policy unavailable before the check, permit expired in the hook, then a verified identity
    // whose current authority cannot be read.
    for (int stage = 0; stage < 3; stage++) {
      var f = new Fixture();
      var admission = f.freshOperatorAttempt();
      if (stage == 0) {
        when(f.policies.resolveCurrentForPurpose(any()))
            .thenThrow(new IllegalStateException("policy unavailable"));
      } else {
        if (stage == 1) when(f.abuse.isUsable(any())).thenReturn(false);
        var identity = mock(AccountServiceImpl.ControlUiPrimaryIdentity.class);
        when(identity.accountId()).thenReturn(f.account);
        when(f.primary.authenticateControlUiPrimaryIdentity(any(), any(), any(Runnable.class)))
            .thenAnswer(call -> {
              call.getArgument(2, Runnable.class).run();
              return identity;
            });
        when(f.generations.read(any())).thenThrow(new IllegalStateException("authority busy"));
      }
      assertThatThrownBy(f::reauthenticateOperator).isNotInstanceOf(AuthenticationException.class);
      // An expired permit must stop the check before the account's authority is read.
      verify(f.generations, times(stage == 2 ? 1 : 0)).read(any());
      var order = inOrder(f.transactions, f.custody);
      order.verify(f.custody).lockVerification(admission);
      order.verify(f.transactions).rollback(any());
      order.verify(f.custody).completeVerificationWithoutFailure(admission);
      verify(f.custody, never()).recordFailure(any());
    }
  }

  @Test
  void operatorAttemptWithAnUnknownCredentialResultStaysReserved() {
    var f = new Fixture();
    f.freshOperatorAttempt();
    when(f.primary.authenticateControlUiPrimaryIdentity(any(), any(), any(Runnable.class)))
        .thenAnswer(call -> {
          call.getArgument(2, Runnable.class).run();
          throw new IllegalStateException("database lost during the check");
        });
    assertThatThrownBy(f::reauthenticateOperator).hasMessageContaining("database lost");
    verify(f.custody, never()).completeVerificationWithoutFailure(any());
    verify(f.custody, never()).recordFailure(any());
  }

  @Test
  void exactReplayUsesRetainedKeyWithoutPrimaryAuthenticationAndClearsTransientBytes() {
    var f = new Fixture();
    var transientRequests = new ArrayList<byte[]>();
    byte[] identity =
        AccountRecentReauthenticationRepository.requestPayload(
            f.requestId, f.account, f.purpose, f.operation);
    byte[] email = "person@example.test".getBytes(StandardCharsets.UTF_8);
    byte[] syntheticSecret = "test-only-secret".getBytes(StandardCharsets.UTF_8);
    byte[] expectedRequest =
        ByteBuffer.allocate(12 + identity.length + email.length + syntheticSecret.length)
            .putInt(identity.length)
            .put(identity)
            .putInt(email.length)
            .put(email)
            .putInt(syntheticSecret.length)
            .put(syntheticSecret)
            .array();
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenAnswer(invocation -> {
          byte[] request = invocation.getArgument(1);
          assertThat(Arrays.equals(request, expectedRequest))
              .as("Each MAC is calculated over the intact synthetic request")
              .isTrue();
          transientRequests.add(request);
          return "a".repeat(64);
        });
    AccountRecentReauthenticationEvidence replayed =
        f.service.reauthenticate(f.request(f.operation));
    assertThat(replayed).isSameAs(f.evidence);
    verify(f.crypto, times(2)).recentReauthenticationRequestMac(eq("prior-key"), any());
    verify(f.crypto, never()).currentKeyId();
    verify(f.repository).readExactOriginal(f.evidence);
    verify(f.repository).countReplayFailures(f.evidence);
    verifyNoInteractions(f.primary, f.generations, f.policies);
    assertThat(transientRequests)
        .hasSize(2)
        .allSatisfy(requestBytes -> assertThat(requestBytes).containsOnly((byte) 0));
    assertThat(f.proof.toString()).doesNotContain("prior-key", "a".repeat(64));
  }

  @Test
  void freshBillingProofPreverifiesBeforeOwnerScopeAndLocksAccountBeforeRequest() {
    var f = new Fixture(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    when(f.repository.findByRequest(f.requestId)).thenReturn(Optional.empty());
    var account = new Account();
    account.setId(7L);
    account.setAccountUuid(f.account);
    account.setAccountUuidSourceNumericId(7L);
    account.setAccountUuidProvenance(AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT);
    when(f.accounts.findByAccountUuidForUpdate(f.account)).thenReturn(Optional.of(account));
    var policy = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(f.policies.resolveCurrentForPurpose(f.purpose)).thenReturn(policy);
    var request =
        new AccountRecentReauthenticationService.Request(
            f.requestId,
            f.account,
            f.purpose,
            f.operation,
            billingContext(f, Instant.parse("2026-11-02T01:02:03Z")),
            "person@example.test",
            "test-only-secret");
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(f.account);
    var actors = mock(AccountControlUiActorService.class);
    when(actors.withCurrentAccount(eq("controlled-bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, ?> action =
              call.getArgument(1);
          return action.apply(actor);
        });

    assertThatThrownBy(() ->
            f.service.reauthenticateAndBindBilling(
                request,
                actors,
                "controlled-bearer",
                effective -> {
                  assertThat(effective).isSameAs(policy);
                  verify(f.accounts).findByAccountUuidForUpdate(f.account);
                  throw new IllegalStateException("Insufficient effective billing window");
                },
                evidence -> {
                  throw new AssertionError("Checkout binding must stay untouched");
                }))
        .hasMessage("Insufficient effective billing window");
    var billingOrder = inOrder(f.primary, actors, f.accounts, f.repository);
    billingOrder
        .verify(f.primary)
        .preverifyBillingPrimaryCredential(f.account, "person@example.test", "test-only-secret");
    billingOrder.verify(actors).withCurrentAccount(eq("controlled-bearer"), any());
    billingOrder.verify(f.accounts).findByAccountUuidForUpdate(f.account);
    billingOrder.verify(f.repository).lockRequest(f.requestId);
    verify(f.primary, never()).applyBillingPrimaryVerification(any(), any());
    verify(f.repository, never()).insert(any(), any(), any());
  }

  @Test
  void missingProofAndUnavailableOriginalKeyDenyWithoutReplacementOrAuthentication() {
    var f = new Fixture();
    when(f.repository.findReplayProof(f.evidence)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(f.operation)))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(f.primary, f.crypto);
    var unavailable = new Fixture();
    when(unavailable.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenThrow(new IllegalStateException("Original key unavailable"));
    assertThatThrownBy(
            () -> unavailable.service.reauthenticate(unavailable.request(unavailable.operation)))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(unavailable.primary);
    verify(unavailable.crypto, never()).currentKeyId();
  }

  @Test
  void equalRequestAndCreationIdsAreRejectedBeforeAnyOwnerOrCredentialAccess() {
    var f = new Fixture();
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(f.requestId)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Distinct");
    verifyNoInteractions(f.repository, f.primary, f.accounts, f.generations, f.policies, f.crypto);
  }

  @Test
  void genericEntryRejectsTypedBillingBeforeReadingOrRetainingEvidence() {
    var f = new Fixture();
    var binding =
        new AccountRecentReauthenticationEvidence.BillingContext(
            f.account,
            UUID.randomUUID(),
            f.operation,
            "sha256:" + "d".repeat(64),
            1L,
            Instant.parse("2027-01-01T00:00:00Z"),
            f.operation,
            0L,
            AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.INITIAL_CONFIRMATION);
    var billing =
        new AccountRecentReauthenticationService.Request(
            f.requestId,
            f.account,
            AccountRecentReauthenticationPolicy.BILLING_PURPOSE,
            f.operation,
            binding,
            "controlled@example.invalid",
            "controlled-fixture");
    assertThatThrownBy(() -> f.service.reauthenticate(billing))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    verifyNoInteractions(f.repository, f.primary, f.accounts, f.generations, f.policies, f.crypto);
  }

  @Test
  void changedTupleConflictsBeforeMacOrPrimaryAuthentication() {
    var f = new Fixture();
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(UUID.randomUUID())))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    verifyNoInteractions(f.primary, f.crypto);
  }

  @Test
  void mismatchCommitsFailureBeforeDenialAndDoesNotRunIndependentReadback() {
    var f = new Fixture();
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenReturn("b".repeat(64));
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(f.operation)))
        .isInstanceOf(AuthenticationException.class);
    var order = inOrder(f.repository, f.transactions);
    order.verify(f.repository).lockRequest(f.requestId);
    order.verify(f.repository).recordReplayFailure(f.evidence);
    order.verify(f.transactions).commit(any());
    verify(f.transactions, never()).rollback(any());
    verify(f.repository, never()).readExactOriginal(any());
    verifyNoInteractions(f.primary, f.generations, f.policies);
  }

  @Test
  void exhaustedBudgetDeniesWithoutAnyCredentialAccessOrAdditionalFailure() {
    var f = new Fixture();
    when(f.repository.countReplayFailures(f.evidence)).thenReturn(5);
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(f.operation)))
        .isInstanceOf(AuthenticationException.class);
    verify(f.repository, never()).findReplayProof(any());
    verify(f.repository, never()).recordReplayFailure(any());
    verify(f.transactions).commit(any());
    verifyNoInteractions(f.crypto, f.primary, f.generations, f.policies);
  }

  @Test
  void independentReadbackMismatchDeniesAsUnavailableWithoutChargingReplayBudget() {
    var f = new Fixture();
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenReturn("a".repeat(64), "b".repeat(64));
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(f.operation)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("authority is unavailable");
    verify(f.repository, times(2)).lockRequest(f.requestId);
    verify(f.repository).countReplayFailures(f.evidence);
    verify(f.repository, never()).recordReplayFailure(any());
    var order = inOrder(f.repository, f.transactions);
    order.verify(f.transactions).commit(any());
    order.verify(f.repository).readExactOriginal(f.evidence);
    order.verify(f.transactions).rollback(any());
  }

  @Test
  void successfulReplayDoesNotResetPriorFailures() {
    var f = new Fixture();
    when(f.repository.countReplayFailures(f.evidence)).thenReturn(4);
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenReturn("a".repeat(64));
    assertThat(f.service.reauthenticate(f.request(f.operation))).isSameAs(f.evidence);
    verify(f.repository, never()).recordReplayFailure(any());
    verify(f.transactions, times(2)).commit(any());
  }

  @Test
  void alreadyAcceptedReplayReadsBackTheMacEvenIfTheBudgetWouldNowBeExhausted() {
    var f = new Fixture();
    var failureCount = new java.util.concurrent.atomic.AtomicInteger(4);
    var countQueries = new java.util.concurrent.atomic.AtomicInteger();
    var commits = new java.util.concurrent.atomic.AtomicInteger();
    when(f.repository.countReplayFailures(f.evidence))
        .thenAnswer(ignored -> {
          countQueries.incrementAndGet();
          return failureCount.get();
        });
    doAnswer(
            call -> {
              if (commits.incrementAndGet() == 1) failureCount.set(5);
              return null;
            })
        .when(f.transactions)
        .commit(any());
    when(f.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenReturn("a".repeat(64));
    when(f.repository.readExactOriginal(f.evidence))
        .thenAnswer(ignored -> {
          assertThat(failureCount.get())
              .as("the second transaction reads the original after the budget advances")
              .isEqualTo(5);
          return f.evidence;
        });
    assertThat(f.service.reauthenticate(f.request(f.operation))).isSameAs(f.evidence);
    verify(f.repository).countReplayFailures(f.evidence);
    assertThat(countQueries).hasValue(1);
    assertThat(commits).hasValue(2);
    verify(f.crypto, times(2)).recentReauthenticationRequestMac(eq("prior-key"), any());
    verify(f.repository, never()).recordReplayFailure(any());
    verify(f.transactions, times(2)).commit(any());
  }

  @Test
  void legacyUntypedBillingCannotReplayAtGenericEntryOrAsGameCreation() {
    var f = new Fixture(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    assertThatThrownBy(() -> f.service.reauthenticate(f.request(f.operation)))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    verifyNoInteractions(f.repository, f.primary, f.accounts, f.generations, f.policies, f.crypto);
    var wrongPurpose = new Fixture(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    var changed =
        new AccountRecentReauthenticationService.Request(
            wrongPurpose.requestId,
            wrongPurpose.account,
            AccountRecentReauthenticationPolicy.PURPOSE,
            wrongPurpose.operation,
            "person@example.test",
            "test-only-secret");
    assertThatThrownBy(() -> wrongPurpose.service.reauthenticate(changed))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    verifyNoInteractions(wrongPurpose.primary, wrongPurpose.crypto);
  }

  @Test
  void newBillingEvidenceRequiresTypedContextAndTypedReplayCannotChangeIt() {
    var unbound = new Fixture(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    var unboundActors = mock(AccountControlUiActorService.class);
    @SuppressWarnings("unchecked")
    Consumer<AccountRecentReauthenticationEvidence> unboundBind = mock(Consumer.class);
    assertThatThrownBy(() ->
            unbound.service.reauthenticateAndBindBilling(
                unbound.request(unbound.operation),
                unboundActors,
                "controlled-bearer",
                policy -> {},
                unboundBind))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    verifyNoInteractions(
        unbound.repository,
        unbound.primary,
        unbound.accounts,
        unbound.generations,
        unbound.crypto,
        unboundActors,
        unboundBind);

    var bound = new Fixture(AccountRecentReauthenticationPolicy.BILLING_PURPOSE);
    Instant expiry = Instant.parse("2026-11-02T01:02:03.123400Z");
    Instant issuedAt = expiry.minusSeconds(2);
    Instant databaseNow = expiry.minusSeconds(1);
    var context = billingContext(bound, expiry);
    when(bound.evidence.billingContext()).thenReturn(context);
    var payload =
        AccountRecentReauthenticationRepository.requestPayload(
            bound.requestId, bound.account, bound.purpose, bound.operation, context);
    var credentialFrame = credentialFrame(payload);
    var transientRequests = new ArrayList<byte[]>();
    when(bound.crypto.recentReauthenticationRequestMac(eq("prior-key"), any()))
        .thenAnswer(call -> {
          byte[] requestBytes = call.getArgument(1);
          assertThat(requestBytes).containsExactly(credentialFrame);
          transientRequests.add(requestBytes);
          return "a".repeat(64);
        });
    when(bound.evidence.requestDigest())
        .thenReturn(AccountRecentReauthenticationRepository.digest(payload));
    var exactRequest =
        new AccountRecentReauthenticationService.Request(
            bound.requestId,
            bound.account,
            bound.purpose,
            bound.operation,
            context,
            "Person@Example.Test",
            "test-only-secret");
    var actor = mock(AccountControlUiActorService.AccountAuthenticatedActor.class);
    when(actor.accountId()).thenReturn(bound.account);
    var actors = mock(AccountControlUiActorService.class);
    when(actors.withCurrentAccount(eq("controlled-bearer"), any()))
        .thenAnswer(call -> {
          Function<AccountControlUiActorService.AccountAuthenticatedActor, ?> action =
              call.getArgument(1);
          TransactionSynchronizationManager.setActualTransactionActive(true);
          try {
            return action.apply(actor);
          } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
          }
        });
    var currentAccount = mock(Account.class);
    when(currentAccount.getId()).thenReturn(1L);
    when(currentAccount.getAccountUuid()).thenReturn(bound.account);
    when(currentAccount.getAccountUuidSourceNumericId()).thenReturn(1L);
    when(currentAccount.getAccountUuidProvenance())
        .thenReturn(AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT);
    when(currentAccount.getLifecycleState()).thenReturn(AccountLifecycleState.ACTIVE);
    when(bound.accounts.findByAccountUuidForUpdate(bound.account))
        .thenReturn(Optional.of(currentAccount));
    var authority = mock(ScopeState.class);
    var fence = new IssuanceFence(bound.account, 1L, 1L);
    when(authority.scope()).thenReturn(AuthorityScope.account(bound.account));
    when(authority.generation()).thenReturn(1L);
    when(authority.sourceVersion()).thenReturn(1L);
    when(authority.issuanceFence()).thenReturn(fence);
    when(bound.generations.read(AuthorityScope.account(bound.account))).thenReturn(authority);
    when(bound.evidence.identityProvenance())
        .thenReturn(AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT);
    when(bound.evidence.identitySourceNumericId()).thenReturn(1L);
    when(bound.evidence.lifecycleState()).thenReturn(AccountLifecycleState.ACTIVE);
    when(bound.evidence.accountAuthorityGeneration()).thenReturn(1L);
    when(bound.evidence.accountAuthoritySourceVersion()).thenReturn(1L);
    when(bound.evidence.issuanceFence()).thenReturn(1L);
    when(bound.evidence.issuanceFenceSourceVersion()).thenReturn(1L);
    UUID evidenceId = UUID.randomUUID();
    assertThat(evidenceId).isNotEqualTo(bound.requestId);
    when(bound.evidence.evidenceId()).thenReturn(evidenceId);
    when(bound.evidence.effectivePolicyVersion()).thenReturn("controlled-policy");
    when(bound.evidence.issuedAt()).thenReturn(issuedAt);
    var policy = mock(AccountRecentReauthenticationPolicy.Effective.class);
    when(policy.effectivePolicyVersion()).thenReturn("controlled-policy");
    when(bound.repository.billingWallClock()).thenReturn(databaseNow);
    when(policy.isRecent(issuedAt, databaseNow)).thenReturn(true);
    when(bound.policies.resolveCurrentForPurpose(bound.purpose)).thenReturn(policy);
    when(bound.repository.findByEvidenceId(evidenceId)).thenReturn(Optional.of(bound.evidence));
    when(bound.repository.lockExact(bound.evidence)).thenReturn(bound.evidence);
    @SuppressWarnings("unchecked")
    Consumer<AccountRecentReauthenticationEvidence> bind = mock(Consumer.class);
    doAnswer(
            call -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
              return null;
            })
        .when(bind)
        .accept(bound.evidence);
    var bearerCheckTransactions = new ArrayList<Boolean>();
    doAnswer(
            call -> {
              bearerCheckTransactions.add(
                  TransactionSynchronizationManager.isActualTransactionActive());
              return null;
            })
        .when(actors)
        .requireCurrentOriginalToken(actor);
    assertThat(
            bound.service.reauthenticateAndBindBilling(
                exactRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isSameAs(bound.evidence);
    var bindingOrder = inOrder(bind, actors, bound.repository);
    bindingOrder.verify(bind).accept(bound.evidence);
    bindingOrder.verify(actors).requireCurrentOriginalToken(actor);
    bindingOrder.verify(bound.repository).readExactOriginal(bound.evidence);
    bindingOrder.verify(actors).requireCurrentOriginalToken(actor);
    assertThat(bearerCheckTransactions).containsExactly(true, false);
    verify(bound.repository).findByEvidenceId(evidenceId);
    verify(bound.crypto, times(2)).recentReauthenticationRequestMac(eq("prior-key"), any());
    verify(bound.crypto, never()).currentKeyId();
    verify(bound.repository).readExactOriginal(bound.evidence);
    verify(bound.repository).countReplayFailures(bound.evidence);
    assertThat(transientRequests)
        .hasSize(2)
        .allSatisfy(requestBytes -> assertThat(requestBytes).containsOnly((byte) 0));

    var changedContext =
        new AccountRecentReauthenticationEvidence.BillingContext(
            context.accountId(),
            context.subscriptionId(),
            context.originalRequestId(),
            context.tupleDigest(),
            context.expectedRowVersion(),
            Instant.parse("2026-11-02T01:02:03.123000Z"),
            context.authorizationRequestId(),
            context.expectedAuthorizationVersion(),
            context.authorizationPurpose());
    var changedRequest =
        new AccountRecentReauthenticationService.Request(
            bound.requestId,
            bound.account,
            bound.purpose,
            bound.operation,
            changedContext,
            "person@example.test",
            "test-only-secret");
    assertThatThrownBy(() ->
            bound.service.reauthenticateAndBindBilling(
                changedRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isInstanceOf(AccountRecentReauthenticationService.IdempotencyConflictException.class);
    verify(bind, times(1)).accept(any());
    verifyNoInteractions(bound.primary);

    var signedIntake =
        new net.firedevops.firemud.accountservice.repository
            .AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained();
    org.mockito.Mockito.doThrow(signedIntake).when(bind).accept(bound.evidence);
    assertThatThrownBy(() ->
            bound.service.reauthenticateAndBindBilling(
                exactRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isSameAs(signedIntake);
    var billingExpiry =
        new net.firedevops.firemud.accountservice.repository
            .AccountHostingFirstInvoicePaymentRepository.BillingTimeExpired();
    org.mockito.Mockito.doAnswer(
            ignored -> {
              throw billingExpiry;
            })
        .when(bind)
        .accept(bound.evidence);
    assertThatThrownBy(() ->
            bound.service.reauthenticateAndBindBilling(
                exactRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isSameAs(billingExpiry);

    // The fixture raises only the typed business refusal; no database or lock is involved.
    var busy = mock(FreshReauthenticationInvoiceBusy.class);
    org.mockito.Mockito.doThrow(busy).when(bind).accept(bound.evidence);
    assertThatThrownBy(() ->
            bound.service.reauthenticateAndBindBilling(
                exactRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isSameAs(busy);
    var expired = mock(AccountControlUiActorService.OriginalAccountBearerTimeRefused.class);
    org.mockito.Mockito.doThrow(expired).when(actors).requireCurrentOriginalToken(actor);
    assertThatThrownBy(() ->
            bound.service.reauthenticateAndBindBilling(
                exactRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isSameAs(expired);

    // Readback succeeds, but the original bearer is no longer current at response time.
    org.mockito.Mockito.clearInvocations(bind, actors, bound.repository);
    org.mockito.Mockito.doNothing().when(bind).accept(bound.evidence);
    doAnswer(
            ignored -> {
              if (!TransactionSynchronizationManager.isActualTransactionActive()) throw expired;
              return null;
            })
        .when(actors)
        .requireCurrentOriginalToken(actor);
    assertThatThrownBy(() ->
            bound.service.reauthenticateAndBindBilling(
                exactRequest, actors, "controlled-bearer", effective -> {}, bind))
        .isSameAs(expired);
    var expiryOrder = inOrder(bind, actors, bound.repository);
    expiryOrder.verify(bind).accept(bound.evidence);
    expiryOrder.verify(actors).requireCurrentOriginalToken(actor);
    expiryOrder.verify(bound.repository).readExactOriginal(bound.evidence);
    expiryOrder.verify(actors).requireCurrentOriginalToken(actor);
  }

  private static byte[] credentialFrame(byte[] payload) {
    var email = "person@example.test".getBytes(StandardCharsets.UTF_8);
    var secret = "test-only-secret".getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(3 * Integer.BYTES + payload.length + email.length + secret.length)
        .putInt(payload.length)
        .put(payload)
        .putInt(email.length)
        .put(email)
        .putInt(secret.length)
        .put(secret)
        .array();
  }

  private static AccountRecentReauthenticationEvidence.BillingContext billingContext(
      Fixture fixture, Instant expiry) {
    return new AccountRecentReauthenticationEvidence.BillingContext(
        fixture.account,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "sha256:" + "e".repeat(64),
        3L,
        expiry,
        fixture.operation,
        0L,
        AccountRecentReauthenticationEvidence.BillingAuthorizationPurpose.PRE_ROW_RENEWAL);
  }

  private static final class Fixture {
    final UUID requestId = UUID.randomUUID(),
        account = UUID.randomUUID(),
        operation = UUID.randomUUID();
    final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    final AccountServiceImpl primary = mock(AccountServiceImpl.class);
    final AccountRepository accounts = mock(AccountRepository.class);
    final AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    final AccountRecentReauthenticationRepository repository =
        mock(AccountRecentReauthenticationRepository.class);
    final AccountRecentReauthenticationPolicyRepository policies =
        mock(AccountRecentReauthenticationPolicyRepository.class);
    final AccountControlUiResponseCryptography crypto =
        mock(AccountControlUiResponseCryptography.class);
    final AccountRecentReauthenticationEvidence evidence =
        mock(AccountRecentReauthenticationEvidence.class);
    final AccountRecentReauthenticationRepository.ReplayProof proof =
        new AccountRecentReauthenticationRepository.ReplayProof("prior-key", "a".repeat(64));
    final AccountCredentialAbuseService abuse = mock(AccountCredentialAbuseService.class);
    final AccountCredentialAdmissionCoordinator custody =
        mock(AccountCredentialAdmissionCoordinator.class);
    final AccountRecentReauthenticationService service;
    final String purpose;

    Fixture() {
      this(AccountRecentReauthenticationPolicy.PURPOSE);
    }

    Fixture(String purpose) {
      this.purpose = purpose;
      when(transactions.getTransaction(any()))
          .thenAnswer(invocation -> mock(TransactionStatus.class));
      when(evidence.requestId()).thenReturn(requestId);
      when(evidence.accountId()).thenReturn(account);
      when(evidence.purpose()).thenReturn(purpose);
      when(evidence.creationOperationId()).thenReturn(operation);
      String requestDigest =
          AccountRecentReauthenticationRepository.digest(
              AccountRecentReauthenticationRepository.requestPayload(
                  requestId, account, purpose, operation));
      when(evidence.requestDigest()).thenReturn(requestDigest);
      when(repository.findByRequest(requestId)).thenReturn(Optional.of(evidence));
      when(repository.findReplayProof(evidence)).thenReturn(Optional.of(proof));
      when(repository.readExactOriginal(evidence)).thenReturn(evidence);
      service =
          new AccountRecentReauthenticationService(
              primary,
              accounts,
              generations,
              repository,
              policies,
              transactions,
              Clock.systemUTC(),
              crypto,
              abuse,
              custody);
    }

    AccountCredentialAdmissionCoordinator.Admission freshOperatorAttempt() {
      when(repository.findByRequest(requestId)).thenReturn(Optional.empty());
      var row = new Account();
      row.setId(1L);
      row.setAccountUuid(account);
      row.setAccountUuidSourceNumericId(row.getId());
      row.setAccountUuidProvenance(AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT);
      row.setEmail("person@example.test");
      when(accounts.findByAccountUuidForUpdate(account)).thenReturn(Optional.of(row));
      var admission = mock(AccountCredentialAdmissionCoordinator.Admission.class);
      var permit = mock(AccountCredentialAbuseService.Permit.class);
      when(admission.permit()).thenReturn(permit);
      when(abuse.isUsable(permit)).thenReturn(true);
      when(custody.admit(any(), any())).thenReturn(admission);
      return admission;
    }

    AccountRecentReauthenticationEvidence reauthenticateOperator() {
      return DevOperatorInvocationFixture.asOperator(
          () -> service.reauthenticateDevOperator(request(operation)));
    }

    AccountRecentReauthenticationService.Request request(UUID creationOperation) {
      return new AccountRecentReauthenticationService.Request(
          requestId,
          account,
          purpose,
          creationOperation,
          "person@example.test",
          "test-only-secret");
    }
  }
}
