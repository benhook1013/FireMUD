package unit.net.firedevops.firemud.accountservice.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.UUID;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionBirthSource.Category;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionMutationRequest;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionMutationRequest.RestrictionState;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionMutationRequest.SourceKind;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.IssuanceFence;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.ScopeState;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionBirthRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository.CurrentProjection;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountPlatformRestrictionOperationRepositoryTest {
  @Test
  void aNewerRestrictionCompositeFenceRequiresIndependentlyObservedProvenance() throws Exception {
    var dsl = mock(DSLContext.class);
    UUID account = UUID.fromString("11111111-1111-4111-8111-111111111111");
    var scope = AuthorityScope.account(account);
    var current = new ScopeState(scope, 2, 2, new IssuanceFence(account, 3, 3));
    var older = new ScopeState(scope, 2, 2, new IssuanceFence(account, 2, 2));
    var future = new ScopeState(scope, 2, 2, new IssuanceFence(account, 4, 4));
    Method matches =
        AccountPlatformRestrictionOperationRepository.class.getDeclaredMethod(
            "matchesRestrictionReceiptSource",
            DSLContext.class,
            UUID.class,
            ScopeState.class,
            ScopeState.class);
    matches.setAccessible(true);
    assertThat(matches.invoke(null, dsl, account, current, current)).isEqualTo(true);
    assertThat(matches.invoke(null, dsl, account, current, future)).isEqualTo(false);
    verifyNoInteractions(dsl);
    assertThat(matches.invoke(null, dsl, account, current, older)).isEqualTo(false);
    var table = mock(Record.class);
    when(table.get(0)).thenReturn("account_issuance_fence_provenance");
    when(dsl.fetchOne("SELECT to_regclass('account_issuance_fence_provenance')")).thenReturn(table);
    assertThat(matches.invoke(null, dsl, account, current, older)).isEqualTo(false);
    var proof = mock(Record.class);
    when(proof.get(0, Boolean.class)).thenReturn(true);
    when(dsl.fetchOne("SELECT account_has_current_fence_provenance(?, ?, ?)", account, 3L, 3L))
        .thenReturn(proof);
    assertThat(matches.invoke(null, dsl, account, current, older)).isEqualTo(true);
  }

  @Test
  void nonrestrictedProjectionAllowsPendingDeletionButRestrictedMismatchFailsClosed() {
    DSLContext dsl = mock(DSLContext.class);
    Record account = mock(Record.class);
    when(dsl.fetchOne(
            "SELECT lifecycle_state FROM accounts WHERE account_uuid = ? FOR SHARE",
            UUID.fromString("68d408e1-ec07-4e0f-a59b-9bfc521365a0")))
        .thenReturn(account);
    when(account.get("lifecycle_state", String.class)).thenReturn("deactivated_pending_delete");
    UUID accountUuid = UUID.fromString("68d408e1-ec07-4e0f-a59b-9bfc521365a0");

    assertThatCode(() ->
            requireLifecycleProjection(
                dsl,
                projection(
                    accountUuid, Category.ACCOUNT_SECURITY_LOCK, RestrictionState.NONRESTRICTED)))
        .doesNotThrowAnyException();

    assertThatThrownBy(() ->
            requireLifecycleProjection(
                dsl,
                projection(
                    accountUuid, Category.ACCOUNT_SECURITY_LOCK, RestrictionState.RESTRICTED)))
        .isInstanceOf(
            AccountPlatformRestrictionOperationRepository.RestrictionProjectionUnavailableException
                .class);
  }

  @Test
  void missingAccountStillFailsClosedForRestrictionReadback() {
    DSLContext dsl = mock(DSLContext.class);
    UUID accountUuid = UUID.fromString("27c78e90-747b-4afd-9a2f-c48ad9cc826f");
    when(dsl.fetchOne(
            "SELECT lifecycle_state FROM accounts WHERE account_uuid = ? FOR SHARE", accountUuid))
        .thenReturn(null);

    assertThatThrownBy(() ->
            requireLifecycleProjection(
                dsl,
                projection(
                    accountUuid, Category.ACCOUNT_SECURITY_LOCK, RestrictionState.NONRESTRICTED)))
        .isInstanceOf(
            AccountPlatformRestrictionOperationRepository.RestrictionProjectionUnavailableException
                .class);
  }

  @Test
  void restrictedDraftRejectsPendingDeletionAndDeletedBeforeAdvancingAuthority() {
    assertRestrictedDraftRejectedForLifecycle("deactivated_pending_delete");
    assertRestrictedDraftRejectedForLifecycle("deleted");
  }

  private static void assertRestrictedDraftRejectedForLifecycle(String lifecycleState) {
    DSLContext dsl = mock(DSLContext.class);
    UUID accountUuid = UUID.randomUUID();
    UUID requestId = UUID.randomUUID();
    Record account = mock(Record.class);
    when(dsl.fetchOne(
            "SELECT id, account_uuid, account_uuid_provenance, account_uuid_source_numeric_id, "
                + "lifecycle_state FROM accounts WHERE account_uuid = ? FOR UPDATE",
            accountUuid))
        .thenReturn(account);
    when(account.get("id", Long.class)).thenReturn(73L);
    when(account.get("account_uuid", UUID.class)).thenReturn(accountUuid);
    when(account.get("account_uuid_source_numeric_id", Long.class)).thenReturn(73L);
    when(account.get("account_uuid_provenance", String.class))
        .thenReturn("ACCOUNT_REPOSITORY_INSERT");
    when(account.get("lifecycle_state", String.class)).thenReturn(lifecycleState);
    String operationRead =
        "SELECT * FROM account_platform_restriction_operations WHERE request_id = ? FOR UPDATE";
    when(dsl.fetchOne(operationRead, requestId)).thenReturn(null);
    var request =
        new AccountPlatformRestrictionMutationRequest(
            requestId,
            accountUuid,
            Category.ACCOUNT_SECURITY_LOCK,
            1L,
            1L,
            1L,
            1L,
            UUID.randomUUID(),
            RestrictionState.RESTRICTED,
            SourceKind.ACCOUNT_SECURITY_POLICY,
            UUID.randomUUID(),
            "sha256:" + "3".repeat(64));
    var generations = new AccountAuthorityGenerationRepository(dsl);
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    var repository =
        new AccountPlatformRestrictionOperationRepository(
            dsl,
            generations,
            outbox,
            new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox),
            new AccountPlatformRestrictionBirthRepository(dsl));

    assertThatThrownBy(() -> persistInActiveTransaction(repository, request))
        .isInstanceOf(
            AccountPlatformRestrictionOperationRepository.RestrictionProjectionUnavailableException
                .class);

    verify(dsl)
        .fetchOne(
            "SELECT id, account_uuid, account_uuid_provenance, account_uuid_source_numeric_id, "
                + "lifecycle_state FROM accounts WHERE account_uuid = ? FOR UPDATE",
            accountUuid);
    verify(dsl).fetchOne(operationRead, requestId);
    verifyNoMoreInteractions(dsl);
  }

  private static CurrentProjection projection(
      UUID accountUuid, Category category, RestrictionState state) {
    return new CurrentProjection(
        accountUuid, category, 2L, 2L, UUID.randomUUID(), state, UUID.randomUUID());
  }

  private static void requireLifecycleProjection(DSLContext dsl, CurrentProjection projection) {
    try {
      Method method =
          AccountPlatformRestrictionOperationRepository.class.getDeclaredMethod(
              "requireLifecycleProjection", DSLContext.class, CurrentProjection.class);
      method.setAccessible(true);
      method.invoke(null, dsl, projection);
    } catch (InvocationTargetException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof RuntimeException runtimeFailure) throw runtimeFailure;
      throw new AssertionError("Lifecycle projection check failed unexpectedly", cause);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Lifecycle projection check could not be invoked", failure);
    }
  }

  private static void persistInActiveTransaction(
      AccountPlatformRestrictionOperationRepository repository,
      AccountPlatformRestrictionMutationRequest request) {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      Method method =
          AccountPlatformRestrictionOperationRepository.class.getDeclaredMethod(
              "persistWithoutOwnerProof", AccountPlatformRestrictionMutationRequest.class);
      method.setAccessible(true);
      method.invoke(repository, request);
    } catch (InvocationTargetException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof RuntimeException runtimeFailure) throw runtimeFailure;
      throw new AssertionError("Restriction draft failed unexpectedly", cause);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Restriction draft could not be invoked", failure);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void correlationOnlyCommandRemainsDefaultDeniedBeforeOpeningOwnerStorage() {
    DSLContext dsl = mock(DSLContext.class);
    AccountAuthorityGenerationRepository generations =
        new AccountAuthorityGenerationRepository(dsl);
    AccountAuthorityOutboxRepository outbox = new AccountAuthorityOutboxRepository(dsl);
    AccountAuthoritySourceEvidenceRepository sourceEvidence =
        new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
    var repository =
        new AccountPlatformRestrictionOperationRepository(
            dsl,
            generations,
            outbox,
            sourceEvidence,
            new AccountPlatformRestrictionBirthRepository(dsl));

    assertThatThrownBy(() -> repository.commit(null))
        .isInstanceOf(
            AccountPlatformRestrictionOperationRepository.OwnerAuthorizationUnresolvedException
                .class)
        .hasMessageContaining("owner intent and authentication proof");

    verifyNoInteractions(dsl);
  }
}
