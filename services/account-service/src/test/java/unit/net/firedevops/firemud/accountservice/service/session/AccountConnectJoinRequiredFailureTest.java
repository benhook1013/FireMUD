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

import java.nio.charset.StandardCharsets;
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
    String bootstrap = "one-sign-in";
    String bootstrapHash = SessionServiceImpl.tokenHash(bootstrap);
    var callers = mock(AccountPlayerBootstrapCallerVerifier.class);
    var caller = mock(AccountPlayerBootstrapCallerVerifier.VerifiedCaller.class);
    when(caller.accountUuid()).thenReturn(scope.accountId());
    when(callers.requireCaller(bootstrap)).thenReturn(caller);
    var operations = mock(AccountConnectTokenIssuanceRepository.class);
    when(operations.claim(request, bootstrapHash)).thenAnswer(ignored -> operation.get());
    when(operations.findLocked(request, bootstrapHash))
        .thenAnswer(ignored -> Optional.of(operation.get()));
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
            callers,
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

    var refusal = issuer.recordJoinRequired(scope, "request", bootstrap);
    assertThat(refusal.getCode()).isEqualTo("JOIN_REQUIRED");
    verify(transactions).commit(any());
    assertThat(encrypted.get().ciphertext()).isNotEmpty();
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request", bootstrap))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> {
              assertThat(replay.getCode()).isEqualTo(refusal.getCode());
              assertThat(replay.getMessage()).isEqualTo(refusal.getMessage());
            });
    verifyNoInteractions(members, signers, readiness);

    // Even a racing success claimant fails on the retained negative before membership or signing.
    when(readiness.requireOpenFence()).thenReturn(3L);
    assertThatThrownBy(() -> issuer.issue(scope, "request", bootstrap))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("JOIN_REQUIRED"));
    verifyNoInteractions(members, signers);

    when(callers.requireCaller(bootstrap))
        .thenThrow(
            new AuthenticationException("CONNECT_CONTEXT_INVALID", "Bootstrap token expired"));
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request", bootstrap))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("CONNECT_CONTEXT_INVALID"));
    org.mockito.Mockito.doReturn(caller).when(callers).requireCaller(bootstrap);

    // A storage-row mismatch cannot transplant the authenticated refusal to another live sign-in,
    // even if an incorrect repository result bypassed the exact hash comparison.
    String otherBootstrap = "another-sign-in";
    when(callers.requireCaller(otherBootstrap)).thenReturn(caller);
    when(operations.findLocked(request, SessionServiceImpl.tokenHash(otherBootstrap)))
        .thenReturn(Optional.of(failed));
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request", otherBootstrap))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("AUTH_UNAVAILABLE"));
    verifyNoInteractions(members, signers);
    var envelope = encrypted.get();
    // Rewriting the unauthenticated binding column too does not change the ciphertext's AEAD.
    var changedBinding =
        new String(envelope.binding(), StandardCharsets.UTF_8)
            .replace(bootstrapHash, SessionServiceImpl.tokenHash(otherBootstrap))
            .getBytes(StandardCharsets.UTF_8);
    encrypted.set(new Envelope(envelope.keyringId(), envelope.ciphertext(), changedBinding));
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request", otherBootstrap))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("AUTH_UNAVAILABLE"));
    encrypted.set(envelope);
    var changed = envelope.ciphertext();
    changed[changed.length - 1] ^= 1;
    encrypted.set(new Envelope(envelope.keyringId(), changed, envelope.binding()));
    assertThatThrownBy(() -> issuer.replayJoinRequired(scope, "request", bootstrap))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            replay -> assertThat(replay.getCode()).isEqualTo("AUTH_UNAVAILABLE"));
    verifyNoInteractions(members, signers);
  }
}
