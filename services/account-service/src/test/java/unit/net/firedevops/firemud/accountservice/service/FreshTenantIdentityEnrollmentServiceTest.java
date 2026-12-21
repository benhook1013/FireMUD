package unit.net.firedevops.firemud.accountservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.accountservice.client.GameDesignFreshTenantIdentityClient;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.ScopeState;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.FreshTenantIdentityEnrollmentService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class FreshTenantIdentityEnrollmentServiceTest {
  private static final UUID REQUEST_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final String REQUEST_DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void ownerTransportFailureTouchesNoAccountRepositoryOrGenerationState() {
    GameDesignFreshTenantIdentityClient client = mock(GameDesignFreshTenantIdentityClient.class);
    FreshTenantIdentityAssociationRepository associations =
        mock(FreshTenantIdentityAssociationRepository.class);
    AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    TransactionTemplate transaction = mock(TransactionTemplate.class);
    RuntimeException unavailable = new IllegalStateException("Game Design unavailable");
    when(client.resolveCreation(REQUEST_ID, REQUEST_DIGEST)).thenThrow(unavailable);

    FreshTenantIdentityEnrollmentService service =
        new FreshTenantIdentityEnrollmentService(client, associations, generations, transaction);

    assertThatThrownBy(() -> service.enroll(REQUEST_ID, REQUEST_DIGEST)).isSameAs(unavailable);

    verify(client).resolveCreation(REQUEST_ID, REQUEST_DIGEST);
    verifyNoInteractions(associations, generations, transaction);
  }

  @Test
  void ambientAccountTransactionIsRejectedBeforeOwnerOrRepositoryCalls() {
    GameDesignFreshTenantIdentityClient client = mock(GameDesignFreshTenantIdentityClient.class);
    FreshTenantIdentityAssociationRepository associations =
        mock(FreshTenantIdentityAssociationRepository.class);
    AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    TransactionTemplate transaction = mock(TransactionTemplate.class);
    FreshTenantIdentityEnrollmentService service =
        new FreshTenantIdentityEnrollmentService(client, associations, generations, transaction);

    boolean transactionWasActive = TransactionSynchronizationManager.isActualTransactionActive();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> service.enroll(REQUEST_ID, REQUEST_DIGEST))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("outside an Account transaction");
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(transactionWasActive);
    }

    verifyNoInteractions(client, associations, generations, transaction);
  }

  @Test
  void ownerOperationMismatchIsRejectedBeforeOpeningAccountTransaction() {
    GameDesignFreshTenantIdentityClient client = mock(GameDesignFreshTenantIdentityClient.class);
    FreshTenantIdentityAssociationRepository associations =
        mock(FreshTenantIdentityAssociationRepository.class);
    AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    TransactionTemplate transaction = mock(TransactionTemplate.class);
    net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence evidence =
        evidence(UUID.fromString("22222222-2222-4222-8222-222222222222"), REQUEST_DIGEST);
    when(client.resolveCreation(REQUEST_ID, REQUEST_DIGEST)).thenReturn(evidence);

    FreshTenantIdentityEnrollmentService service =
        new FreshTenantIdentityEnrollmentService(client, associations, generations, transaction);

    assertThatThrownBy(() -> service.enroll(REQUEST_ID, REQUEST_DIGEST))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("differs from the requested operation");

    verify(client).resolveCreation(REQUEST_ID, REQUEST_DIGEST);
    verifyNoInteractions(associations, generations, transaction);
  }

  @Test
  void exactOwnerEvidenceIsImportedReadBackAndGenerationInitializedInsideOneTransaction() {
    GameDesignFreshTenantIdentityClient client = mock(GameDesignFreshTenantIdentityClient.class);
    FreshTenantIdentityAssociationRepository associations =
        mock(FreshTenantIdentityAssociationRepository.class);
    AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    TransactionTemplate transaction = mock(TransactionTemplate.class);
    net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence evidence =
        evidence(REQUEST_ID, REQUEST_DIGEST);
    AtomicBoolean transactionActive = new AtomicBoolean();
    when(client.resolveCreation(REQUEST_ID, REQUEST_DIGEST)).thenReturn(evidence);
    when(associations.importVerified(evidence))
        .thenAnswer(invocation -> {
          assertThat(transactionActive.get()).isTrue();
          return evidence;
        });
    when(associations.read(evidence.canonicalTenantId()))
        .thenAnswer(invocation -> {
          assertThat(transactionActive.get()).isTrue();
          return java.util.Optional.of(evidence);
        });
    when(generations.initializeTenantIfAbsent(evidence.canonicalTenantId()))
        .thenAnswer(invocation -> {
          assertThat(transactionActive.get()).isTrue();
          return new ScopeState(AuthorityScope.tenant(evidence.canonicalTenantId()), 1L, 1L, null);
        });
    when(transaction.execute(
            ArgumentMatchers
                .<TransactionCallback<
                        net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence>>
                    any()))
        .thenAnswer(invocation -> {
          transactionActive.set(true);
          try {
            return ((TransactionCallback<?>) invocation.getArgument(0))
                .doInTransaction(mock(TransactionStatus.class));
          } finally {
            transactionActive.set(false);
          }
        });

    FreshTenantIdentityEnrollmentService service =
        new FreshTenantIdentityEnrollmentService(client, associations, generations, transaction);

    AtomicBoolean verifiedInsideTransaction = new AtomicBoolean();
    assertThat(
            service.enrollAndInitialize(
                REQUEST_ID,
                REQUEST_DIGEST,
                verified -> {
                  assertThat(transactionActive.get()).isTrue();
                  assertThat(verified).isEqualTo(evidence);
                  verifiedInsideTransaction.set(true);
                }))
        .isEqualTo(evidence);
    assertThat(verifiedInsideTransaction.get()).isTrue();
    verify(client).resolveCreation(REQUEST_ID, REQUEST_DIGEST);
    verify(associations).importVerified(evidence);
    verify(associations).read(evidence.canonicalTenantId());
    verify(generations).initializeTenantIfAbsent(evidence.canonicalTenantId());
  }

  @Test
  void missingAssociationReadbackCannotInitializeTenantGeneration() {
    assertAssociationMismatchCannotInitializeGeneration(false, true);
  }

  @Test
  void substitutedAssociationReadbackCannotInitializeTenantGeneration() {
    assertAssociationMismatchCannotInitializeGeneration(false, false);
  }

  @Test
  void substitutedImportedAssociationCannotInitializeTenantGeneration() {
    assertAssociationMismatchCannotInitializeGeneration(true, false);
  }

  private static void assertAssociationMismatchCannotInitializeGeneration(
      boolean substituteImport, boolean missingReadback) {
    GameDesignFreshTenantIdentityClient client = mock(GameDesignFreshTenantIdentityClient.class);
    FreshTenantIdentityAssociationRepository associations =
        mock(FreshTenantIdentityAssociationRepository.class);
    AccountAuthorityGenerationRepository generations =
        mock(AccountAuthorityGenerationRepository.class);
    TransactionTemplate transaction = mock(TransactionTemplate.class);
    var original = evidence(REQUEST_ID, REQUEST_DIGEST);
    var substituted =
        evidence(UUID.fromString("22222222-2222-4222-8222-222222222222"), REQUEST_DIGEST);
    when(client.resolveCreation(REQUEST_ID, REQUEST_DIGEST)).thenReturn(original);
    when(associations.importVerified(original))
        .thenReturn(substituteImport ? substituted : original);
    when(associations.read(original.canonicalTenantId()))
        .thenReturn(
            missingReadback
                ? java.util.Optional.empty()
                : java.util.Optional.of(substituteImport ? original : substituted));
    when(transaction.execute(
            ArgumentMatchers
                .<TransactionCallback<
                        net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence>>
                    any()))
        .thenAnswer(
            invocation ->
                ((TransactionCallback<?>) invocation.getArgument(0))
                    .doInTransaction(mock(TransactionStatus.class)));

    FreshTenantIdentityEnrollmentService service =
        new FreshTenantIdentityEnrollmentService(client, associations, generations, transaction);

    assertThatThrownBy(() -> service.enroll(REQUEST_ID, REQUEST_DIGEST))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            missingReadback ? "readback is absent" : "readback differs from owner evidence");

    verify(client).resolveCreation(REQUEST_ID, REQUEST_DIGEST);
    verify(associations).importVerified(original);
    verify(associations).read(original.canonicalTenantId());
    verifyNoInteractions(generations);
  }

  private static net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence evidence(
      UUID creationRequestId, String requestDigest) {
    UUID operationId = UUID.fromString("33333333-3333-4333-8333-333333333333");
    UUID canonicalTenantId = UUID.fromString("44444444-4444-4444-8444-444444444444");
    String sourceGameTenantKey = "game-tenant-key";
    String evidenceDigest =
        net.firedevops.firemud.common.tenant.GameTenantCreationDigest.evidenceDigest(
            "account-service",
            creationRequestId,
            operationId,
            requestDigest,
            canonicalTenantId,
            17L,
            sourceGameTenantKey,
            "NEW_GAME_ROW");
    return new net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence(
        1,
        "account-service",
        creationRequestId,
        operationId,
        requestDigest,
        canonicalTenantId,
        17L,
        sourceGameTenantKey,
        "NEW_GAME_ROW",
        evidenceDigest);
  }
}
