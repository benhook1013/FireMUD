package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.controller.AuthenticationExceptionHandler;
import net.firedevops.firemud.accountservice.controller.BrowserLogoutController;
import net.firedevops.firemud.accountservice.dto.AccountLogoutRequestDigest;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountIdentityProvenance;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.security.HttpAuthProperties;
import net.firedevops.firemud.common.security.HttpJwtAuthInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * Actual signed JWTs and the configured HTTP interceptor, with controlled transaction
 * collaborators.
 */
class AccountBrowserLogoutRecoveryTest {
  private static final String SECRET = "test-only-secret-for-expired-browser-logout".repeat(2);
  private final UUID accountId = UUID.randomUUID();
  private final UUID requestId = UUID.randomUUID();
  private final AccountRepository accounts = mock(AccountRepository.class);
  private final SessionService sessions = mock(SessionService.class);
  private final DSLContext dsl = mock(DSLContext.class);
  private final JwtUtil jwt = new JwtUtil(SECRET, 300_000);
  private AccountBrowserLogout logout;
  private String bearer;
  private String hash;

  @BeforeEach
  void setUp() {
    var row = new Account();
    row.setId(42L);
    row.setAccountUuid(accountId);
    row.setAccountUuidProvenance(AccountIdentityProvenance.ACCOUNT_REPOSITORY_INSERT);
    row.setAccountUuidSourceNumericId(42L);
    when(accounts.findByAccountUuid(accountId)).thenReturn(Optional.of(row));
    when(accounts.findByAccountUuidForUpdate(accountId)).thenReturn(Optional.of(row));
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    logout =
        new AccountBrowserLogout(
            accounts,
            new AccountPlayerBootstrapCallerVerifier(jwt, accounts, sessions),
            sessions,
            dsl,
            manager);
    bearer = expired(jwt, "player-bootstrap");
    hash = SessionServiceImpl.tokenHash(bearer);
  }

  @Test
  void configuredInterceptorAllowsExactRetainedExpiredRetryAndOwnerProvenAbsence()
      throws Exception {
    var sources =
        new YamlPropertySourceLoader()
            .load("account", new FileSystemResource("src/main/resources/application.yml"));
    var props =
        new Binder(ConfigurationPropertySources.from(sources))
            .bind("firemud.auth.http", Bindable.of(HttpAuthProperties.class))
            .get();
    assertThat(props.isEnabled()).isTrue();
    var web =
        MockMvcBuilders.standaloneSetup(new BrowserLogoutController(logout))
            .addInterceptors(new HttpJwtAuthInterceptor(jwt, props))
            .setControllerAdvice(new AuthenticationExceptionHandler())
            .build();
    // No intent and no surviving cookie: only the expiration outcome is granted.
    web.perform(
            post("/auth/logout")
                .header("Authorization", "Bearer " + bearer)
                .header("Idempotency-Key", requestId.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.ended").value(true))
        .andExpect(jsonPath("$.data.expiredWithoutIntent").value(true));
    verify(accounts).findByAccountUuidForUpdate(accountId);
    verifyNoInteractions(sessions);
    verify(dsl, never()).execute(anyString(), any(Object[].class));

    // The same exact retained request is an actual completed logout instead.
    var owner = mock(Record.class);
    when(owner.get("account_uuid", UUID.class)).thenReturn(accountId);
    when(dsl.fetchOne(
            "SELECT account_uuid FROM browser_bootstrap_logout WHERE token_hash=? AND request_id=?",
            hash,
            requestId))
        .thenReturn(owner);
    var committed = mock(Record.class);
    when(committed.get("committed", Boolean.class)).thenReturn(true);
    when(dsl.fetchOne(
            "SELECT committed_at IS NOT NULL AS committed FROM browser_bootstrap_logout WHERE token_hash=? AND request_id=? AND account_uuid=? AND request_digest=?",
            hash,
            requestId,
            accountId,
            AccountLogoutRequestDigest.tokenLogout(accountId, "player-bootstrap", hash)))
        .thenReturn(committed);
    web.perform(
            post("/auth/logout")
                .header("Authorization", "Bearer " + bearer)
                .header("Idempotency-Key", requestId.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.ended").value(true))
        .andExpect(jsonPath("$.data.expiredWithoutIntent").value(false));
    verifyNoInteractions(sessions);
  }

  @Test
  void expiredNoIntentCannotEndWhileAnExactCookieRemainsAcceptable() {
    when(dsl.fetchOne(
            "SELECT 1 FROM connect_token_issuance_operation WHERE account_uuid=? AND bootstrap_token_hash=? AND status='COMMITTED' AND (browser_accept_until IS NULL OR browser_accept_until>clock_timestamp()) LIMIT 1",
            accountId,
            hash))
        .thenReturn(mock(Record.class))
        .thenReturn(null);
    assertThat(logout.logoutResult(bearer, requestId))
        .isEqualTo(new AccountBrowserLogout.Result(false, false));
    assertThat(logout.logoutResult(bearer, requestId))
        .isEqualTo(new AccountBrowserLogout.Result(true, true));
    verifyNoInteractions(sessions);
    verify(dsl, never()).execute(anyString(), any(Object[].class));
  }

  @Test
  void expiredConflictAndInvalidSignedAuthorityNeverBecomeTerminal() {
    when(dsl.fetchOne(
            "SELECT 1 FROM browser_bootstrap_logout WHERE token_hash=? OR (account_uuid=? AND request_id=?) LIMIT 1",
            hash,
            accountId,
            requestId))
        .thenReturn(mock(Record.class));
    assertThatThrownBy(() -> logout.logoutResult(bearer, requestId))
        .isInstanceOf(AuthenticationException.class);
    assertThatThrownBy(() ->
            logout.logoutResult(
                expired(new JwtUtil("wrong-key".repeat(8), 300_000), "player-bootstrap"),
                requestId))
        .isInstanceOf(AuthenticationException.class);
    assertThatThrownBy(() -> logout.logoutResult(expired(jwt, "gameplay-connect"), requestId))
        .isInstanceOf(AuthenticationException.class);
    assertThatThrownBy(() ->
            new AccountPlayerBootstrapCallerVerifier(jwt, accounts, sessions).requireCaller(bearer))
        .isInstanceOf(AuthenticationException.class);
    verifyNoInteractions(sessions);
    verify(dsl, never()).execute(anyString(), any(Object[].class));
  }

  private String expired(JwtUtil signer, String audience) {
    return signer.generateToken(
        accountId.toString(),
        -60_000,
        Map.of(
            "aud",
            audience,
            "accountId",
            accountId.toString(),
            "jti",
            UUID.randomUUID().toString()));
  }
}
