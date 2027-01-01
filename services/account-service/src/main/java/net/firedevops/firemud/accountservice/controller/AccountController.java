package net.firedevops.firemud.accountservice.controller;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import jakarta.validation.Valid;
import java.util.UUID;
import net.firedevops.firemud.accountservice.dto.AccountDataExportDto;
import net.firedevops.firemud.accountservice.dto.AccountDto;
import net.firedevops.firemud.accountservice.dto.AccountLoginAuthModesDto;
import net.firedevops.firemud.accountservice.dto.CreateAccountRequest;
import net.firedevops.firemud.accountservice.dto.TenantDataExportDto;
import net.firedevops.firemud.accountservice.dto.UpdateAccountLoginAuthModesRequest;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.common.ApiResponse;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.security.SessionContext;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/accounts")
public class AccountController {
  /** Whether anyone may create an account here. An ordinary playable-dev leaves it off. */
  static final String REGISTRATION_ENABLED = "firemud.account.public-registration.enabled";

  private final AccountService accountService;
  private final AccountPlayerSignInLimits signInLimits;
  private final boolean registrationOpen;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "AccountService and the sign-in limits are injected and not exposed")
  public AccountController(
      AccountService accountService,
      AccountPlayerSignInLimits signInLimits,
      Environment environment) {
    this.accountService = accountService;
    this.signInLimits = signInLimits;
    boolean invitedPeopleOnly =
        environment.getProperty(FirstWalkWorkload.ENABLED, Boolean.class, false);
    registrationOpen =
        environment.getProperty(REGISTRATION_ENABLED, Boolean.class, !invitedPeopleOnly);
  }

  @PostMapping
  public ResponseEntity<ApiResponse<AccountDto>> createAccount(
      @Valid @RequestBody CreateAccountRequest request) {
    if (!registrationOpen) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Registration is closed");
    }
    AccountDto dto =
        HttpPasswordWork.retryLockContention(() ->
            signInLimits.boundedAnonymousPasswordWork(
                () -> accountService.createAccountWithBoundedLockWait(request)));
    return ResponseEntity.ok(ApiResponse.success(dto));
  }

  @GetMapping("/{accountId}/login-auth-modes")
  public ResponseEntity<ApiResponse<AccountLoginAuthModesDto>> getLoginAuthModes(
      @PathVariable String accountId) {
    UUID parsedAccountUuid = AccountRequestReaders.requireAccountUuid(accountId);
    requireCurrentAccountOrGlobalPrivilegedRole(parsedAccountUuid);
    long parsedAccountId =
        AccountRequestReaders.resolveAccountStorageId(accountService, parsedAccountUuid);
    return ResponseEntity.ok(
        ApiResponse.success(accountService.getLoginAuthModes(parsedAccountId)));
  }

  @PutMapping("/{accountId}/login-auth-modes")
  // Keep request validation active while factor changes remain gated by the deliberate 501.
  public ResponseEntity<ApiResponse<AccountLoginAuthModesDto>> updateLoginAuthModes(
      @PathVariable String accountId,
      @Valid @RequestBody UpdateAccountLoginAuthModesRequest request) {
    UUID parsedAccountUuid = AccountRequestReaders.requireAccountUuid(accountId);
    requireCurrentAccountOrGlobalPrivilegedRole(parsedAccountUuid);
    AccountRequestReaders.resolveAccountStorageId(accountService, parsedAccountUuid);
    throw new ResponseStatusException(
        HttpStatus.NOT_IMPLEMENTED,
        "Recent ordinary reauthentication for login-factor changes is unavailable; the game-creation evidence owner cannot authorize this mutation");
  }

  @GetMapping("/{accountId}/export")
  public ResponseEntity<ApiResponse<AccountDataExportDto>> exportAccount(
      @PathVariable String accountId) {
    UUID parsedAccountUuid = AccountRequestReaders.requireAccountUuid(accountId);
    requireCurrentAccountOrGlobalPrivilegedRole(parsedAccountUuid);
    long parsedAccountId =
        AccountRequestReaders.resolveAccountStorageId(accountService, parsedAccountUuid);
    AccountDataExportDto data = accountService.exportAccountData(parsedAccountId);
    return ResponseEntity.ok(ApiResponse.success(data));
  }

  @GetMapping("/{accountId}/tenant-export")
  public ResponseEntity<ApiResponse<TenantDataExportDto>> exportTenantData(
      @PathVariable String accountId, @RequestParam String tenantId) {
    UUID parsedAccountUuid = AccountRequestReaders.requireAccountUuid(accountId);
    long parsedTenantId = AccountRequestReaders.requireTenantId(tenantId);
    if (!isCurrentAccount(parsedAccountUuid) && !SessionContext.hasTenantAccess(parsedTenantId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account access required");
    }
    long parsedAccountId =
        AccountRequestReaders.resolveAccountStorageId(accountService, parsedAccountUuid);
    TenantDataExportDto data = accountService.exportTenantData(parsedTenantId, parsedAccountId);
    return ResponseEntity.ok(ApiResponse.success(data));
  }

  @DeleteMapping("/{accountId}")
  public ResponseEntity<ApiResponse<Void>> deleteAccount(@PathVariable String accountId) {
    UUID parsedAccountUuid = AccountRequestReaders.requireAccountUuid(accountId);
    requireCurrentAccountOrGlobalPrivilegedRole(parsedAccountUuid);
    long parsedAccountId =
        AccountRequestReaders.resolveAccountStorageId(accountService, parsedAccountUuid);
    accountService.deleteAccount(parsedAccountId);
    return ResponseEntity.ok(ApiResponse.success(null));
  }

  private void requireCurrentAccountOrGlobalPrivilegedRole(UUID accountUuid) {
    if (isCurrentAccount(accountUuid) || SessionContext.hasGlobalPrivilegedRole()) {
      return;
    }
    throw new ResponseStatusException(
        org.springframework.http.HttpStatus.FORBIDDEN, "Account access required");
  }

  private static boolean isCurrentAccount(UUID accountUuid) {
    return accountUuid.toString().equals(SessionContext.getAccountId());
  }
}
