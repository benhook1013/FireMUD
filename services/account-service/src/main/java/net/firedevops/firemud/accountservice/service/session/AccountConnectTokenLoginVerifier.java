package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayCanonicalLoginOwner.CredentialVerification;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayCanonicalLoginOwner.CredentialVerifier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The bare LOGIN of a browser socket. The player already signed in to get the connect token, so the
 * committed token stands in for the password, for that Account and for one LOGIN only.
 */
public final class AccountConnectTokenLoginVerifier {
  private final AccountRepository accounts;
  private final AccountConnectTokenIssuanceRepository operations;
  private final AccountServiceImpl primary;
  private final TransactionTemplate reads;

  AccountConnectTokenLoginVerifier(
      AccountRepository accounts,
      AccountConnectTokenIssuanceRepository operations,
      AccountServiceImpl primary,
      PlatformTransactionManager transactions) {
    this.accounts = Objects.requireNonNull(accounts);
    this.operations = Objects.requireNonNull(operations);
    this.primary = Objects.requireNonNull(primary);
    this.reads = new TransactionTemplate(Objects.requireNonNull(transactions));
    this.reads.setReadOnly(true);
  }

  /** The login name the canonical owner needs; it is never sent to the calling service. */
  public Optional<String> email(UUID accountId) {
    return Objects.requireNonNull(
        reads.execute(status -> accounts.findByAccountUuid(accountId).map(Account::getEmail)));
  }

  /** Uses the token up inside the owner's transaction, together with the LOGIN it authorizes. */
  public CredentialVerifier forLogin(UUID loginRequestId, UUID accountId, UUID tokenJti) {
    return new CredentialVerifier() {
      @Override
      public boolean checksPassword() {
        return false;
      }

      @Override
      public void verifyAbsentAccountCredential(String presentedCredential) {
        // Nothing to equalize: only Game Session can ask, and it names an exact Account.
      }

      @Override
      public CredentialVerification verify(Account account, String presentedCredential) {
        if (!accountId.equals(account.getAccountUuid())
            || !tokenJti.toString().equals(presentedCredential)) {
          throw denied();
        }
        primary.requireGameplayLoginEligible(account);
        operations.exchange(accountId, tokenJti, loginRequestId).orElseThrow(this::denied);
        return new CredentialVerification(accountId, null);
      }

      @Override
      public void consumeOneTimeCredential(Account account, CredentialVerification verification) {
        throw new IllegalStateException("A connect LOGIN has no one-time challenge");
      }

      private AuthenticationException denied() {
        return new AuthenticationException(
            AuthenticationErrorCodes.INVALID_CREDENTIALS, "Invalid credentials");
      }
    };
  }
}
