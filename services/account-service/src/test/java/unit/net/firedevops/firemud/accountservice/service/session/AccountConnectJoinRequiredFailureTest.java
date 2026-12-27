package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.dto.CanonicalJoinScopeV2;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.IssuanceFence;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository.IssuerAccountSourceSnapshot;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectIssuanceFenceCaptureRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectIssuanceFenceEvidence;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository.Envelope;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository.Operation;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.ConnectTokenRequestFingerprint;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class AccountConnectJoinRequiredFailureTest {
  private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");

  @TempDir Path keyring;

  @Test
  void exactFailureUsesAuthenticatedRetainedAnswerWithoutMembershipOrSigning() throws Exception {
    var scope =
        new CanonicalJoinScopeV2(
            "scope",
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "tenant",
            "world",
            "production",
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            2,
            3,
            NOW.toString(),
            NOW.plusSeconds(120).toString());
    var request =
        ConnectTokenRequestFingerprint.lookup(
            scope.accountId(), scope.tenantId(), scope.connectScopeId(), "request");
    var operationId = UUID.randomUUID();
    var pending =
        new Operation(
            operationId,
            scope.accountId(),
            "PENDING",
            null,
            null,
            null,
            null,
            null,
            NOW.plusSeconds(60));
    var failed =
        new Operation(
            operationId,
            scope.accountId(),
            "FAILED",
            null,
            null,
            null,
            null,
            "JOIN_REQUIRED",
            pending.recoveryExpiresAt());
    var operation = new AtomicReference<>(pending);
    var encrypted = new AtomicReference<Envelope>();
    var accounts = mock(AccountRepository.class);
    var account = mock(Account.class);
    when(accounts.findByAccountUuidForUpdate(scope.accountId())).thenReturn(Optional.of(account));
    var operations = mock(AccountConnectTokenIssuanceRepository.class);
    when(operations.claim(request)).thenAnswer(ignored -> operation.get());
    when(operations.findLocked(request)).thenAnswer(ignored -> Optional.of(operation.get()));
    when(operations.envelope(failed)).thenAnswer(ignored -> encrypted.get());
    doAnswer(
            invocation -> {
              encrypted.set(invocation.getArgument(1));
              operation.set(failed);
              return null;
            })
        .when(operations)
        .failJoinRequired(eq(pending), any(), any());
    var fence = new IssuanceFence(scope.accountId(), 7, 1);
    var captured = mock(AccountConnectIssuanceFenceEvidence.class);
    when(captured.fence()).thenReturn(fence);
    when(captured.digest()).thenReturn("a".repeat(64));
    var fences = mock(AccountConnectIssuanceFenceCaptureRepository.class);
    when(fences.capture(operationId, request, fence)).thenReturn(captured);
    when(fences.read(operationId, request)).thenReturn(Optional.of(captured));
    var source = mock(IssuerAccountSourceSnapshot.class);
    when(source.issuanceFence()).thenReturn(fence);
    var sources = mock(AccountAuthoritySourceEvidenceRepository.class);
    when(sources.readCurrentIssuerAccountSources("firemud-account-service", scope.accountId()))
        .thenReturn(source);
    var members = mock(AccountCanonicalRuntimeMembershipSnapshotRepository.class);
    var signers = mock(AccountControlUiSignerOwner.class);
    var readiness = mock(AccountConnectTokenReplayReadiness.class);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
    Files.writeString(
        keyring.resolve("keyring"),
        "firemud-account-response-envelope-keyring-v1"
            + System.lineSeparator()
            + "active test-key "
            + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32])
            + System.lineSeparator());
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    var crypto =
        new AccountResponseEnvelopeCryptography(
            new AccountResponseEnvelopeKeyring(keyring.toString()), clock, new SecureRandom());
    var issuer =
        new AccountConnectTokenIssuanceOwner(
            accounts,
            operations,
            fences,
            sources,
            members,
            signers,
            crypto,
            readiness,
            transactions,
            30_000,
            clock);

    var refusal = issuer.recordJoinRequired(scope, "request");
    assertThat(refusal.getCode()).isEqualTo("JOIN_REQUIRED");
    verify(transactions).commit(any());
    assertThat(encrypted.get().ciphertext()).isNotEmpty();
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request"))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> {
              assertThat(replay.getCode()).isEqualTo(refusal.getCode());
              assertThat(replay.getMessage()).isEqualTo(refusal.getMessage());
            });
    verifyNoInteractions(members, signers, readiness);

    // Even a racing success claimant fails on the retained negative before membership or signing.
    when(readiness.requireOpenFence()).thenReturn(3L);
    assertThatThrownBy(() -> issuer.issue(scope, "request"))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("JOIN_REQUIRED"));
    verifyNoInteractions(members, signers);

    var envelope = encrypted.get();
    var changed = envelope.ciphertext();
    changed[changed.length - 1] ^= 1;
    encrypted.set(new Envelope(envelope.keyringId(), changed, envelope.binding()));
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request"))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("AUTH_UNAVAILABLE"));
    verifyNoInteractions(members, signers);
  }
}
