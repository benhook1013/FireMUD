package net.firedevops.firemud.accountservice.service;

import java.util.UUID;
import net.firedevops.firemud.accountservice.dto.AccountDataExportDto;
import net.firedevops.firemud.accountservice.dto.AccountDto;
import net.firedevops.firemud.accountservice.dto.AccountLoginAuthModesDto;
import net.firedevops.firemud.accountservice.dto.BootstrapCharacterDto;
import net.firedevops.firemud.accountservice.dto.BootstrapRealmDto;
import net.firedevops.firemud.accountservice.dto.BootstrapWorldDto;
import net.firedevops.firemud.accountservice.dto.CompletePasswordResetRequest;
import net.firedevops.firemud.accountservice.dto.ConnectTokenRequest;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResult;
import net.firedevops.firemud.accountservice.dto.CreateAccountRequest;
import net.firedevops.firemud.accountservice.dto.DirectTextCallerContext;
import net.firedevops.firemud.accountservice.dto.DirectTextJoinScope;
import net.firedevops.firemud.accountservice.dto.DirectTextJoinTarget;
import net.firedevops.firemud.accountservice.dto.JoinPublicProductionRequest;
import net.firedevops.firemud.accountservice.dto.JoinPublicProductionResult;
import net.firedevops.firemud.accountservice.dto.PasswordResetRequest;
import net.firedevops.firemud.accountservice.dto.PlayerBootstrapResult;
import net.firedevops.firemud.accountservice.dto.ProfileDto;
import net.firedevops.firemud.accountservice.dto.RealmAccessGrantRequest;
import net.firedevops.firemud.accountservice.dto.RealmAccessGrantResult;
import net.firedevops.firemud.accountservice.dto.RuntimeEntitlementsDto;
import net.firedevops.firemud.accountservice.dto.RuntimeMembershipDto;
import net.firedevops.firemud.accountservice.dto.TenantDataExportDto;
import net.firedevops.firemud.accountservice.dto.UpdateAccountLoginAuthModesRequest;
import net.firedevops.firemud.accountservice.dto.UpdateProfileRequest;
import net.firedevops.firemud.accountservice.entity.ProfilePresenceVisibilityPolicy;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;

public interface AccountService {
  AccountDto createAccount(CreateAccountRequest request);

  /** Public HTTP registration while its caller holds the shared password-work permit. */
  AccountDto createAccountWithBoundedLockWait(CreateAccountRequest request);

  net.firedevops.firemud.accountservice.dto.AuthenticationResult authenticate(
      String username, String password);

  net.firedevops.firemud.accountservice.dto.AuthenticationResult authenticateForGameplay(
      String email, String password);

  void requestEmailLoginOtp(String email);

  net.firedevops.firemud.accountservice.dto.AuthenticationResult verifyEmailLoginOtp(
      String email, String code);

  PlayerBootstrapResult issuePlayerBootstrap(String accountIdentifier, String secret);

  java.util.List<BootstrapWorldDto> listBootstrapWorlds(String bootstrapToken);

  java.util.List<BootstrapRealmDto> listBootstrapRealms(
      String bootstrapToken, String tenantSlug, String worldSlug);

  java.util.List<BootstrapCharacterDto> listBootstrapCharacters(
      String bootstrapToken, String worldSlug, String realmSlug, String connectScopeId);

  ConnectTokenResult issueConnectToken(String bootstrapToken, ConnectTokenRequest request);

  JoinPublicProductionResult joinPublicProduction(
      String bootstrapToken, JoinPublicProductionRequest request);

  DirectTextJoinScope issueDirectTextConnectScope(
      DirectTextCallerContext caller, DirectTextJoinTarget target);

  JoinPublicProductionResult joinPublicProductionFromGameSession(
      DirectTextCallerContext caller, JoinPublicProductionRequest request);

  RuntimeMembershipDto getTenantMembershipForRuntime(
      Long accountId, Long tenantId, String requestId);

  /** Resolves the public Account UUID to its private numeric storage key inside Account only. */
  Long resolveAccountStorageId(UUID accountUuid);

  /** Resolves known, provenance-backed Account UUIDs to private storage keys in one local read. */
  java.util.Map<UUID, Long> resolveAccountStorageIds(java.util.List<UUID> accountUuids);

  RealmAccessGrantResult getRealmAccessGrantForRuntime(
      Long accountId, Long tenantId, String worldSlug, String realmSlug, String requestId);

  RealmAccessGrantResult grantRealmAccess(RealmAccessGrantRequest request);

  void revokeRealmAccess(Long accountId, Long tenantId, String worldSlug, String realmSlug);

  RuntimeEntitlementsDto getTenantEntitlementsForRuntime(UUID tenantId, String requestId);

  ProfileDto getProfile(Long tenantId, Long accountId);

  java.util.Map<Long, ProfilePresenceVisibilityPolicy> listPresenceVisibilityPolicies(
      Long tenantId, java.util.List<Long> accountIds);

  ProfileDto updateProfile(UpdateProfileRequest request);

  AccountLoginAuthModesDto getLoginAuthModes(Long accountId);

  AccountLoginAuthModesDto updateLoginAuthModes(
      Long accountId, UpdateAccountLoginAuthModesRequest request);

  AccountDataExportDto exportAccountData(Long accountId);

  TenantDataExportDto exportTenantData(Long tenantId, Long accountId);

  void deleteAccount(Long accountId);

  void requestPasswordReset(PasswordResetRequest request);

  void completePasswordReset(CompletePasswordResetRequest request);

  /** Apply the shared password gate only to qualified public reset work. */
  void completePublicPasswordReset(
      CompletePasswordResetRequest request, AccountPlayerSignInLimits signInLimits);

  void linkExternalAccount(
      net.firedevops.firemud.accountservice.dto.LinkExternalAccountRequest request);

  void requestEmailVerification(Long accountId);

  void requestEmailVerification(String email);

  void verifyEmail(net.firedevops.firemud.accountservice.dto.VerifyEmailRequest request);

  /** Send the username associated with an email address. */
  void sendUsernameReminder(
      net.firedevops.firemud.accountservice.dto.UsernameRecoveryRequest request);
}
