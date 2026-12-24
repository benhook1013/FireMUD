package net.firedevops.firemud.accountservice.service.session;

import jakarta.validation.Validation;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionBirthSource.Category;
import net.firedevops.firemud.accountservice.dto.CreateAccountRequest;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentPolicyRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentPolicySource;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.exception.AccountAlreadyExistsException;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Registers the one person of an empty playable-dev installation for its operator. Account's own
 * registration and fresh-enrollment owners decide everything; the enrollment policies come only
 * from the deployment's protected mount.
 */
final class AccountDevFirstHumanOwner {
  private final AccountServiceImpl primary;
  private final AccountFreshEnrollmentPolicyRepository policies;
  private final AccountFreshEnrollmentRepository enrollments;
  private final Supplier<AccountFreshEnrollmentPolicySource> protectedPolicies;
  private final DSLContext dsl;
  private final TransactionTemplate transactions;

  /** The policy mount is read only for a new registration, so nothing else depends on it. */
  AccountDevFirstHumanOwner(
      boolean enabled,
      String namespace,
      AccountServiceImpl primary,
      AccountRepository accounts,
      AccountPlatformRestrictionOperationRepository restrictions,
      Supplier<AccountFreshEnrollmentPolicySource> protectedPolicies,
      DSLContext dsl,
      PlatformTransactionManager manager) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev first registration required");
    }
    this.primary = Objects.requireNonNull(primary);
    this.dsl = Objects.requireNonNull(dsl);
    this.protectedPolicies = Objects.requireNonNull(protectedPolicies);
    policies = new AccountFreshEnrollmentPolicyRepository(dsl);
    enrollments = new AccountFreshEnrollmentRepository(dsl, accounts, policies, restrictions);
    transactions = new TransactionTemplate(manager);
    transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Refuses, before anything is stored, what Account's public registration would also refuse. */
  record Registration(UUID operationId, CreateAccountRequest details) {
    Registration {
      Objects.requireNonNull(operationId);
      Objects.requireNonNull(details);
      try (var rules = Validation.buildDefaultValidatorFactory()) {
        if (!rules.getValidator().validate(details).isEmpty()
            || details.username().isBlank()
            || details.email().isBlank()) {
          throw new IllegalArgumentException("Account registration rules refuse these details");
        }
      }
    }

    @Override
    public String toString() {
      return "FirstHumanRegistration[" + operationId + "]";
    }
  }

  /** Definite: this call changed nothing and the same call never will. */
  static final class NotRegistered extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    NotRegistered() {
      super("Another account or other details already exist");
    }
  }

  UUID register(Registration registration) {
    AccountDevOperatorInvocation.requireCurrent();
    Objects.requireNonNull(registration);
    try {
      return Objects.requireNonNull(
          transactions.execute(status -> {
            // Excludes every other registration, so "the only account" holds until commit.
            dsl.execute("LOCK TABLE accounts IN SHARE ROW EXCLUSIVE MODE");
            if (enrollments.originalAccount(registration.operationId()).isEmpty()) {
              if (!Boolean.FALSE.equals(dsl.fetchValue("SELECT EXISTS (SELECT 1 FROM accounts)"))) {
                throw new NotRegistered();
              }
              installPolicies();
            }
            return primary.registerFreshEnrollment(
                registration.operationId(), registration.details(), enrollments);
          }));
    } catch (AccountAlreadyExistsException
        | AccountAuthorityOutboxRepository.IdempotencyConflictException definite) {
      throw new NotRegistered();
    }
  }

  private void installPolicies() {
    var source = protectedPolicies.get();
    var publications = new ArrayList<AccountFreshEnrollmentPolicySource.VerifiedPublication>();
    for (var category : Category.values()) publications.add(source.read(category));
    publications.forEach(policies::install);
  }
}
