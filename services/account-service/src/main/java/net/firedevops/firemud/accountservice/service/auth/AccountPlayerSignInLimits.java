package net.firedevops.firemud.accountservice.service.auth;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.CredentialSourceContext;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Outcome;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.EmailCanonicalization;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The one gate every player password check passes, before any SQL transaction. It bounds how many
 * checks run at once everywhere, and applies the shared attempt limits where they are composed.
 */
@Component
public final class AccountPlayerSignInLimits {
  /** Each check hashes with 64 MB of native memory, outside the Java heap. */
  static final int CONCURRENT_CHECKS = 2;

  private static final Duration CHECK_WAIT = Duration.ofSeconds(2);
  private static final long PERMIT_RETRY_MILLIS = 2_000L;
  private static final int MAX_CANDIDATE = 254;

  /** Stands for every client whose own address did not reach Account. */
  private static final String SHARED_SOURCE = "0.0.0.0";

  private final Semaphore checks = new Semaphore(CONCURRENT_CHECKS, true);
  // Public registration and reset completion can hash before establishing identity. Admit at
  // most one of these operations to the shared gate, including its wait for a password slot.
  private final Semaphore anonymousPasswordWork = new Semaphore(1);
  private final Duration checkWait;
  private final Supplier<Attempts> attempts;

  @Autowired
  public AccountPlayerSignInLimits(ObjectProvider<Attempts> attempts) {
    this(attempts::getIfAvailable, CHECK_WAIT);
  }

  AccountPlayerSignInLimits(Supplier<Attempts> attempts, Duration checkWait) {
    this.attempts = Objects.requireNonNull(attempts);
    this.checkWait = Objects.requireNonNull(checkWait);
  }

  /** Bounds concurrent checks only, for compositions without the shared attempt limits. */
  public static AccountPlayerSignInLimits concurrencyOnly() {
    return new AccountPlayerSignInLimits(() -> null, CHECK_WAIT);
  }

  /**
   * Runs one password check.
   *
   * @param clientAddress the authenticated caller's client address, or null where it has none
   */
  public <T> T signIn(
      String clientAddress, Transport transport, String candidate, Supplier<T> check) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Sign-in limits must be applied outside SQL");
    }
    String name = canonical(candidate);
    // The place is taken first, so waiting attempts cannot all be admitted on the same old count.
    return bounded(() -> {
      var limits = attempts.get();
      if (limits == null) return check.get();
      String address = individualAddress(clientAddress);
      var owner = address == null ? limits.shared() : limits.individual();
      var admission =
          owner.admitPlayer(
              new CredentialSourceContext(address == null ? SHARED_SOURCE : address, transport),
              name);
      if (admission.outcome() == Outcome.RETRY_LATER) {
        var refusal = AccountCredentialAbuseRefusal.from(admission);
        Long retryMillis = refusal.retryAfterMillis();
        if (!refusal.retryLater() || retryMillis == null) throw unavailable();
        throw AuthenticationException.retryLater(retryMillis);
      }
      if (admission.outcome() != Outcome.ADMITTED) throw unavailable();
      try {
        return check.get();
      } catch (AuthenticationException denial) {
        if (AuthenticationErrorCodes.INVALID_CREDENTIALS.equals(denial.getCode())
            && owner.recordFailure(admission.permit()).outcome() != Outcome.FAILURE_RECORDED) {
          throw unavailable();
        }
        throw denial;
      }
    });
  }

  /** Runs public registration or reset completion without consuming both sign-in places. */
  public <T> T boundedAnonymousPasswordWork(Supplier<T> hashing) {
    if (!anonymousPasswordWork.tryAcquire()) {
      throw AuthenticationException.retryLater(PERMIT_RETRY_MILLIS);
    }
    try {
      return bounded(hashing);
    } finally {
      anonymousPasswordWork.release();
    }
  }

  /** The shared password-work budget; external callers use the appropriate admission above. */
  private <T> T bounded(Supplier<T> hashing) {
    try {
      if (!checks.tryAcquire(checkWait.toMillis(), TimeUnit.MILLISECONDS)) {
        throw AuthenticationException.retryLater(PERMIT_RETRY_MILLIS);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unavailable();
    }
    try {
      return hashing.get();
    } finally {
      checks.release();
    }
  }

  private static String canonical(String candidate) {
    try {
      String name = EmailCanonicalization.normalize(candidate);
      if (name.length() <= MAX_CANDIDATE
          && !AccountCredentialAbuseSubjectKeys.hasUnsupportedCandidateEncoding(candidate)) {
        return name;
      }
    } catch (IllegalArgumentException malformed) {
      // No account can have this name, so refusing it at once tells the caller nothing.
    }
    throw new AuthenticationException(
        AuthenticationErrorCodes.INVALID_CREDENTIALS, "Invalid credentials");
  }

  /**
   * The address one client can be limited by: an IPv4 address or an IPv6 /64, which is what one
   * customer gets. Null for an address inside the installation, which many clients may share.
   */
  static String individualAddress(String literal) {
    if (literal == null) return null;
    try {
      var address = InetAddress.ofLiteral(literal);
      byte[] bytes = address.getAddress();
      boolean ipv4 = bytes.length == 4;
      int first = bytes[0] & 0xff;
      if (address.isAnyLocalAddress()
          || address.isLoopbackAddress()
          || address.isLinkLocalAddress()
          || address.isSiteLocalAddress()
          || address.isMulticastAddress()
          || (ipv4 && first == 100 && (bytes[1] & 0xc0) == 64)
          || (!ipv4 && (first & 0xfe) == 0xfc)) {
        return null;
      }
      if (!ipv4) Arrays.fill(bytes, 8, 16, (byte) 0);
      return InetAddress.getByAddress(bytes).getHostAddress();
    } catch (IllegalArgumentException | UnknownHostException malformed) {
      return null;
    }
  }

  private static AuthenticationException unavailable() {
    return new AuthenticationException(
        AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE, "Authentication is unavailable");
  }

  /**
   * The shared attempt limits: {@code individual} for a client known by its own address, {@code
   * shared} for clients that cannot be told apart.
   */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "The two injected counters are only handed on to this class.")
  public record Attempts(
      AccountCredentialAbuseService individual, AccountCredentialAbuseService shared) {
    public Attempts {
      Objects.requireNonNull(individual);
      Objects.requireNonNull(shared);
    }
  }
}
