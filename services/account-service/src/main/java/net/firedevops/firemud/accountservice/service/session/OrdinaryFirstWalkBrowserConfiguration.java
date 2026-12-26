package net.firedevops.firemud.accountservice.service.session;

import java.time.Clock;
import net.firedevops.firemud.account.v1.AccountBrowserSignInServiceGrpc;
import net.firedevops.firemud.accountservice.client.CanonicalGameplayAdmissionDecisionReadClient;
import net.firedevops.firemud.accountservice.config.AccountTokenProperties;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectIssuanceFenceCaptureRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.AccountPublicBootstrapEntitlementOwner;
import net.firedevops.firemud.accountservice.service.AccountPublicBootstrapWorldsOwner;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.impl.AccountBrowserSignInGrpcService;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Account's half of the browser connection: the list of worlds for a signed-in page, issuing
 * connect tokens and accepting the LOGIN each one allows. Default off, and only inside the {@code
 * playable-dev} first walk.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = {FirstWalkWorkload.ENABLED, "firemud.first-walk.browser.enabled"},
    havingValue = "true")
class OrdinaryFirstWalkBrowserConfiguration {

  @Bean
  WorkloadGrpcMethods firstWalkBrowserMethods() {
    return WorkloadGrpcMethods.ofServices(AccountBrowserSignInServiceGrpc.getServiceDescriptor());
  }

  @Bean
  AccountBrowserSignInGrpcService firstWalkBrowserSignIn(
      AccountService accounts, AccountPlayerSignInLimits limits) {
    return new AccountBrowserSignInGrpcService(accounts, limits);
  }

  @Bean
  AccountPlayerBootstrapCallerVerifier firstWalkBrowserCaller(
      @Qualifier("jwtUtil") JwtUtil jwt, AccountRepository accounts, SessionService sessions) {
    return new AccountPlayerBootstrapCallerVerifier(jwt, accounts, sessions);
  }

  @Bean
  AccountBrowserLogout firstWalkBrowserLogout(
      AccountRepository accounts,
      AccountPlayerBootstrapCallerVerifier callers,
      SessionService sessions,
      DSLContext dsl,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountBrowserLogout(accounts, callers, sessions, dsl, transactions);
  }

  @Bean
  AccountPublicBootstrapWorldsOwner firstWalkBootstrapWorlds(
      AccountPlayerBootstrapCallerVerifier callers,
      CanonicalGameplayAdmissionDecisionReadClient targets,
      AccountPublicBootstrapEntitlementOwner entitlements) {
    return new AccountPublicBootstrapWorldsOwner(callers, targets, entitlements, Clock.systemUTC());
  }

  @Bean
  AccountConnectTokenIssuanceRepository firstWalkConnectTokenOperations(DSLContext dsl) {
    return new AccountConnectTokenIssuanceRepository(dsl);
  }

  @Bean
  AccountConnectTokenIssuanceOwner firstWalkConnectTokenIssuer(
      AccountPlayerBootstrapCallerVerifier callers,
      AccountServiceImpl primary,
      AccountRepository accounts,
      AccountConnectTokenIssuanceRepository operations,
      AccountAuthoritySourceEvidenceRepository sources,
      AccountCanonicalRuntimeMembershipSnapshotRepository memberships,
      AccountControlUiSignerOwner firstWalkControlUiSigner,
      @Qualifier("accountResponseEnvelopeCryptography")
          AccountResponseEnvelopeCryptography cryptography,
      LettuceAccountCoordinationPinnedConnectionProvider firstWalkCoordinationConnections,
      AccountTokenProperties tokens,
      DSLContext dsl,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    var issuer =
        new AccountConnectTokenIssuanceOwner(
            callers,
            accounts,
            operations,
            new AccountConnectIssuanceFenceCaptureRepository(dsl),
            sources,
            memberships,
            firstWalkControlUiSigner,
            cryptography,
            new AccountConnectTokenReplayReadiness(firstWalkCoordinationConnections),
            transactions,
            tokens.getConnectTokenExpirationMs(),
            Clock.systemUTC());
    primary.setConnectTokenIssuanceOwner(issuer);
    return issuer;
  }

  @Bean
  AccountConnectTokenLoginVerifier firstWalkConnectTokenLogins(
      AccountRepository accounts,
      AccountConnectTokenIssuanceRepository operations,
      AccountServiceImpl primary,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountConnectTokenLoginVerifier(accounts, operations, primary, transactions);
  }
}
