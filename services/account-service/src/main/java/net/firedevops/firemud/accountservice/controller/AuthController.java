package net.firedevops.firemud.accountservice.controller;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import jakarta.validation.Valid;
import java.sql.SQLException;
import java.util.List;
import java.util.function.Supplier;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.dto.AuthenticationResult;
import net.firedevops.firemud.accountservice.dto.BootstrapCharacterDto;
import net.firedevops.firemud.accountservice.dto.BootstrapRealmDto;
import net.firedevops.firemud.accountservice.dto.BootstrapWorldDto;
import net.firedevops.firemud.accountservice.dto.CompletePasswordResetRequest;
import net.firedevops.firemud.accountservice.dto.ConnectTokenRequest;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResponse;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResult;
import net.firedevops.firemud.accountservice.dto.EmailVerificationRequest;
import net.firedevops.firemud.accountservice.dto.JoinPublicProductionRequest;
import net.firedevops.firemud.accountservice.dto.JoinPublicProductionResult;
import net.firedevops.firemud.accountservice.dto.LoginRequest;
import net.firedevops.firemud.accountservice.dto.PasswordResetRequest;
import net.firedevops.firemud.accountservice.dto.PlayerBootstrapRequest;
import net.firedevops.firemud.accountservice.dto.PlayerBootstrapResult;
import net.firedevops.firemud.accountservice.dto.UsernameRecoveryRequest;
import net.firedevops.firemud.accountservice.dto.VerifyEmailRequest;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/auth")
public class AuthController {
  private final AccountService accountService;
  private final AccountPlayerSignInLimits signInLimits;

  @Value("${firemud.first-walk.browser.enabled:false}")
  private boolean browserSignIn;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "AccountService and the sign-in limits are injected and not exposed")
  public AuthController(AccountService accountService, AccountPlayerSignInLimits signInLimits) {
    this.accountService = accountService;
    this.signInLimits = signInLimits;
  }

  @PostMapping("/login")
  public ResponseEntity<ApiResponse<AuthenticationResult>> login(
      @Valid @RequestBody LoginRequest request) {
    AuthenticationResult auth =
        signIn(
            request.username(),
            () -> accountService.authenticate(request.username(), request.password()));
    return ResponseEntity.ok(ApiResponse.success(auth));
  }

  @PostMapping("/player-bootstrap")
  public ResponseEntity<ApiResponse<PlayerBootstrapResult>> playerBootstrap(
      @Valid @RequestBody PlayerBootstrapRequest request) {
    PlayerBootstrapResult bootstrap =
        signIn(
            request.accountIdentifier(),
            () ->
                accountService.issuePlayerBootstrap(request.accountIdentifier(), request.secret()));
    return ResponseEntity.ok(ApiResponse.success(bootstrap));
  }

  @GetMapping("/bootstrap/worlds")
  public ResponseEntity<ApiResponse<List<BootstrapWorldDto>>> listBootstrapWorlds(
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
    String bootstrapToken = extractBearerToken(authorization);
    return ResponseEntity.ok(
        ApiResponse.success(accountService.listBootstrapWorlds(bootstrapToken)));
  }

  @GetMapping("/bootstrap/worlds/{worldSlug}/realms")
  public ResponseEntity<ApiResponse<List<BootstrapRealmDto>>> listBootstrapRealms(
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @PathVariable String worldSlug,
      @RequestParam String tenantSlug) {
    String bootstrapToken = extractBearerToken(authorization);
    return ResponseEntity.ok(
        ApiResponse.success(
            accountService.listBootstrapRealms(bootstrapToken, tenantSlug, worldSlug)));
  }

  @GetMapping("/bootstrap/worlds/{worldSlug}/realms/{realmSlug}/characters")
  public ResponseEntity<ApiResponse<List<BootstrapCharacterDto>>> listBootstrapCharacters(
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @PathVariable String worldSlug,
      @PathVariable String realmSlug,
      @RequestParam String connectScopeId) {
    String bootstrapToken = extractBearerToken(authorization);
    return ResponseEntity.ok(
        ApiResponse.success(
            accountService.listBootstrapCharacters(
                bootstrapToken, worldSlug, realmSlug, connectScopeId)));
  }

  @PostMapping("/bootstrap/join")
  public ResponseEntity<ApiResponse<JoinPublicProductionResult>> joinPublicProduction(
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @Valid @RequestBody JoinPublicProductionRequest request) {
    JoinPublicProductionResult result =
        accountService.joinPublicProduction(extractBearerToken(authorization), request);
    if (!result.success()) {
      throw new AuthenticationException(
          result.outcomeCode(), "JOIN was denied for the selected realm");
    }
    return ResponseEntity.ok(ApiResponse.success(result));
  }

  @PostMapping("/connect-token")
  public ResponseEntity<ApiResponse<ConnectTokenResponse>> connectToken(
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
      @Valid @RequestBody ConnectTokenRequest request) {
    String bootstrapToken = extractBearerToken(authorization);
    ConnectTokenResult result = accountService.issueConnectToken(bootstrapToken, request);
    ResponseCookie cookie =
        ResponseCookie.from("Firemud-Connect-Token", result.connectToken())
            .httpOnly(true)
            .secure(true)
            .sameSite("Strict")
            .path("/ws/game")
            .maxAge(connectTokenMaxAgeSeconds(result))
            .build();
    return ResponseEntity.ok()
        .header(HttpHeaders.SET_COOKIE, cookie.toString())
        .body(ApiResponse.success(ConnectTokenResponse.from(result)));
  }

  private long connectTokenMaxAgeSeconds(ConnectTokenResult result) {
    try {
      java.time.Instant issuedAt = java.time.Instant.parse(result.issuedAt());
      java.time.Instant expiresAt = java.time.Instant.parse(result.expiresAt());
      return Math.max(0L, java.time.Duration.between(issuedAt, expiresAt).getSeconds());
    } catch (RuntimeException ignored) {
      return 30L;
    }
  }

  @PostMapping("/request-password-reset")
  public ResponseEntity<ApiResponse<Void>> requestPasswordReset(
      @Valid @RequestBody PasswordResetRequest request) {
    accountService.requestPasswordReset(request);
    return ResponseEntity.ok(ApiResponse.success(null));
  }

  @PostMapping("/complete-password-reset")
  public ResponseEntity<ApiResponse<Void>> completePasswordReset(
      @Valid @RequestBody CompletePasswordResetRequest request) {
    signInLimits.bounded(() -> {
      accountService.completePasswordReset(request);
      return null;
    });
    return ResponseEntity.ok(ApiResponse.success(null));
  }

  @PostMapping("/request-email-verification")
  public ResponseEntity<ApiResponse<Void>> requestEmailVerification(
      @Valid @RequestBody EmailVerificationRequest request) {
    accountService.requestEmailVerification(request.email());
    return ResponseEntity.ok(ApiResponse.success(null));
  }

  @PostMapping("/verify-email")
  public ResponseEntity<ApiResponse<Void>> verifyEmail(
      @Valid @RequestBody VerifyEmailRequest request) {
    accountService.verifyEmail(request);
    return ResponseEntity.ok(ApiResponse.success(null));
  }

  @PostMapping("/recover-username")
  public ResponseEntity<ApiResponse<Void>> recoverUsername(
      @Valid @RequestBody UsernameRecoveryRequest request) {
    accountService.sendUsernameReminder(request);
    return ResponseEntity.ok(ApiResponse.success(null));
  }

  /** This listener authenticates no Gateway, so it takes no client address from a header. */
  private <T> T signIn(String name, Supplier<T> check) {
    if (browserSignIn) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    try {
      return signInLimits.signIn(null, AccountCredentialAbuseService.Transport.HTTP, name, check);
    } catch (org.jooq.exception.DataAccessException
        | org.springframework.dao.DataAccessException failure) {
      // The transactional service has already rolled back and the password permit was released.
      // PostgreSQL lock contention is not a failed credential verification.
      boolean lockUnavailable =
          failure instanceof org.jooq.exception.DataAccessException jooq
              ? "55P03".equals(jooq.sqlState())
              : failure.getCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState());
      if (lockUnavailable) {
        throw new AuthenticationException(
            AuthenticationErrorCodes.RETRY_LATER, "Authentication must be retried later");
      }
      throw failure;
    }
  }

  private String extractBearerToken(String authorization) {
    if (authorization == null || authorization.isBlank()) {
      return null;
    }
    String prefix = "Bearer ";
    if (authorization.regionMatches(true, 0, prefix, 0, prefix.length())) {
      return authorization.substring(prefix.length()).trim();
    }
    return authorization.trim();
  }
}
