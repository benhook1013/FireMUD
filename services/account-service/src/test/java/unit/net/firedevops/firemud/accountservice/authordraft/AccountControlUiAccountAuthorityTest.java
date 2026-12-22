package net.firedevops.firemud.accountservice.authordraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.accountservice.entity.AccountLifecycleState;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccountControlUiAccountAuthorityTest {
  @Test
  void realAccountOnlySourceHasNoTenantCollaboratorAndPreservesExactCapture() throws Exception {
    var f = new AccountControlUiAuthorityTest.AccountCaptureContext();
    var source =
        new AccountControlUiAccountAuthority(f.accounts, f.upstream, f.restrictions, f.dsl);
    byte[] existing = f.capture().evidence();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      var actual = source.captureAccount(f.id);
      assertThat(actual.evidence()).isEqualTo(existing);
      // Build the expected role source from the fixture independently of either capture path.
      byte[] rolePayload =
          AccountControlUiAuthority.canonical(
              Map.of(
                  "accountId",
                  f.id.toString(),
                  "sourceNumericId",
                  7L,
                  "provenance",
                  "ACCOUNT_REPOSITORY_INSERT",
                  "globalRoleSourceVersion",
                  7L,
                  "globalRoles",
                  List.of()));
      var expectedRoleSource =
          new SourceEvidence(
              SourceKind.GLOBAL_ROLES,
              f.id.toString(),
              "1",
              "7",
              "account:auth-authority:v1:account/" + f.id,
              "0",
              rolePayload);
      assertThat(actual.sources())
          .filteredOn(value -> value.kind() == SourceKind.GLOBAL_ROLES)
          .containsExactly(expectedRoleSource);
      assertThat(new String(actual.evidence(), StandardCharsets.UTF_8))
          .contains(
              "\""
                  + Base64.getEncoder().encodeToString(expectedRoleSource.canonicalBytes())
                  + "\"");
      assertThat(actual.optionalTenantId()).isEmpty();
      assertThat(actual.scopedRoles()).isEmpty();
      assertThat(source).isNotInstanceOf(AccountControlUiAuthority.class);
      verifyNoInteractions(f.drafts);
    } finally {
      TransactionSynchronizationManager.clear();
    }
  }

  @Test
  void knownInactiveAccountIsDeniedButInconsistentOwnerEvidenceIsUnavailable() throws Exception {
    var f = new AccountControlUiAuthorityTest.AccountCaptureContext();
    var source =
        new AccountControlUiAccountAuthority(f.accounts, f.upstream, f.restrictions, f.dsl);
    f.account.setLifecycleState(AccountLifecycleState.SECURITY_LOCKED);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> source.captureAccount(f.id))
          .isExactlyInstanceOf(AccountControlUiAccountAuthority.AccountRestrictionRefused.class);

      f.account.setAccountUuidSourceNumericId(99L);
      assertThatThrownBy(() -> source.captureAccount(f.id))
          .isExactlyInstanceOf(AccountControlUiAccountAuthority.AccountAuthorityUnavailable.class);
      verifyNoInteractions(f.upstream, f.restrictions);
    } finally {
      TransactionSynchronizationManager.clear();
    }
  }

  @Test
  void missingCurrentRoleReadbackIsAnAvailabilityFailure() throws Exception {
    var f = new AccountControlUiAuthorityTest.AccountCaptureContext();
    var source =
        new AccountControlUiAccountAuthority(f.accounts, f.upstream, f.restrictions, f.dsl);
    when(f.dsl.fetchOne(anyString(), eq(f.id))).thenReturn(null);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> source.captureAccount(f.id))
          .isExactlyInstanceOf(AccountControlUiAccountAuthority.AccountAuthorityUnavailable.class);
    } finally {
      TransactionSynchronizationManager.clear();
    }
  }

  @Test
  void standaloneAccountSourcePreservesWritableTransactionRequirement() throws Exception {
    var f = new AccountControlUiAuthorityTest.AccountCaptureContext();
    var source =
        new AccountControlUiAccountAuthority(f.accounts, f.upstream, f.restrictions, f.dsl);
    assertThatThrownBy(() -> source.captureAccount(f.id))
        .isExactlyInstanceOf(AccountControlUiAccountAuthority.AccountAuthorityUnavailable.class);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
    try {
      assertThatThrownBy(() -> source.captureAccount(f.id))
          .isExactlyInstanceOf(AccountControlUiAccountAuthority.AccountAuthorityUnavailable.class);
      verifyNoInteractions(f.accounts, f.upstream, f.restrictions);
    } finally {
      TransactionSynchronizationManager.clear();
    }
  }
}
