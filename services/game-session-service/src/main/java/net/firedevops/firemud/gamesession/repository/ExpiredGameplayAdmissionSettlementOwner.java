package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.RedisClient;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.repository.ExpiredGameplayAdmissionSettlementRepository.Work;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Ends an expired PLAY attempt that never reached FINAL, without the LOGIN credential that began
 * it. Every step is resumable by another process from retained rows alone:
 *
 * <ol>
 *   <li>a dispatched FINAL is settled by its own owner first; an admitted attempt is refused here;
 *   <li>Game Session records the settlement and aborts the transition in one transaction, so no
 *       later FINAL can apply;
 *   <li>Account records that the exact lease never commits and returns the capacity it held;
 *   <li>the candidate session, account member, region binding and issuer place are given back;
 *   <li>the character becomes free in one last transaction.
 * </ol>
 */
final class ExpiredGameplayAdmissionSettlementOwner {
  private static final Logger LOG =
      LoggerFactory.getLogger(ExpiredGameplayAdmissionSettlementOwner.class);
  private static final int PAGE = 32;

  /** Returns only when Account durably settled exactly this lease, transition and settlement. */
  @FunctionalInterface
  interface AccountSettlement {
    void settle(AccountGameplayAdmissionLeaseEvidence lease, UUID transitionId, UUID settlementId);
  }

  private final ExpiredGameplayAdmissionSettlementRepository settlements;
  private final CanonicalGameplayAdmittedTeardownRedisOwner physical;
  private final CanonicalGameplayBindingInventoryRepository inventory;
  private final CanonicalGameplayIssuerOriginalMemberSourceRepository originals;
  private final CanonicalGameplayIssuerBindingLocalRedisOwner issuer;
  private final CanonicalGameplayIssuerBindingLocalReleaseOperationRepository releases;
  private final CanonicalGameplayIssuerBindingLocalReleaseRedisOwner releaseRedis;
  private final CanonicalGameplayIssuerBindingLocalRetirementOperationRepository retirements;
  private final CanonicalGameplayIssuerBindingLocalRetirementRedisOwner retirementRedis;
  private final Predicate<UUID> finals;
  private final AccountSettlement account;

  /**
   * @param finals settles a dispatched FINAL: true for an admission, false when none can follow,
   *     and an exception while the outcome is unknown
   */
  ExpiredGameplayAdmissionSettlementOwner(
      String namespace,
      DSLContext dsl,
      RedisClient redis,
      RedisScriptCatalog scripts,
      CanonicalGameplayTenantGameplayTagRepository tags,
      CanonicalGameplayIssuerBootstrapPartitionRedisOwner.CurrentIssuerStateSource issuerSource,
      Predicate<UUID> finals,
      AccountSettlement account) {
    if (!"playable-dev".equals(namespace)) {
      throw new IllegalStateException("Expired attempts are settled only in playable-dev");
    }
    this.settlements = new ExpiredGameplayAdmissionSettlementRepository(dsl);
    this.physical = new CanonicalGameplayAdmittedTeardownRedisOwner(redis, scripts, tags);
    this.inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
    this.originals = new CanonicalGameplayIssuerOriginalMemberSourceRepository(dsl, issuerSource);
    var projections =
        new CanonicalGameplayIssuerBindingLocalProjectionRepository(dsl, issuerSource);
    this.issuer =
        new CanonicalGameplayIssuerBindingLocalRedisOwner(
            redis, scripts, projections, issuerSource);
    this.releases =
        new CanonicalGameplayIssuerBindingLocalReleaseOperationRepository(dsl, issuerSource);
    this.releaseRedis =
        new CanonicalGameplayIssuerBindingLocalReleaseRedisOwner(
            redis, scripts, projections, issuerSource);
    this.retirements =
        new CanonicalGameplayIssuerBindingLocalRetirementOperationRepository(dsl, issuerSource);
    this.retirementRedis =
        new CanonicalGameplayIssuerBindingLocalRetirementRedisOwner(
            redis, scripts, projections, retirements, issuerSource);
    this.finals = Objects.requireNonNull(finals);
    this.account = Objects.requireNonNull(account);
  }

  /** Refuses an admitted or unexpired attempt; an exact repeat resumes or changes nothing. */
  void settle(UUID transitionId) {
    var work = settlements.read(transitionId);
    if (work == null) {
      if (finals.test(transitionId)) {
        throw new CanonicalGameplayBindingInventoryConflictException(
            "An admitted attempt is ended only by its own teardown");
      }
      work = settlements.decide(transitionId);
    }
    if (work.complete()) return;
    if (!work.accountSettled()) {
      account.settle(
          Objects.requireNonNull(work.candidate()).leaseEvidence(),
          transitionId,
          work.settlementId());
      settlements.recordAccountSettled(work);
    }
    release(work);
    settlements.complete(work);
  }

  private void release(Work work) {
    UUID transitionId = work.transitionId();
    var candidate = work.candidate();
    if (candidate != null) {
      physical.closeSettledCandidate(transitionId, work.settlementId(), candidate);
    }
    String accountMember = work.accountMember();
    if (accountMember != null) {
      physical.retireAccountMember(work.identity().accountId(), accountMember);
    }
    Long runtimeEntityId = work.runtimeEntityId();
    if (runtimeEntityId != null) {
      physical.retireRegionBinding(work.identity(), work.bindingGeneration(), runtimeEntityId);
    }
    var original = originals.read(inventory.readIssuerCleanupSource(transitionId));
    if (original instanceof CanonicalGameplayIssuerOriginalMemberSource.OrdinaryLocal local) {
      CanonicalGameplayIssuerPartitionBusyException.whileBusy(
          () -> issuer.reconcileNeverAdmittedCapacity(local.operation()));
    }
    CanonicalGameplayIssuerPartitionBusyException.whileBusy(() -> {
      var release = releases.prepareOrResume(transitionId);
      releases.completeWithReadback(release, releaseRedis.releaseAndRead(release));
    });
    CanonicalGameplayIssuerPartitionBusyException.whileBusy(
        () -> retirementRedis.retireAndRead(retirements.prepareOrResume(transitionId)));
  }

  /**
   * Called by PLAY before it prepares a new attempt. A failure only leaves the character fenced, so
   * the new attempt is then refused by its own preparation and the sweep tries again.
   */
  void settleExpired(UUID tenantId, UUID namespaceId, UUID characterId) {
    for (UUID transitionId : settlements.dueFor(tenantId, namespaceId, characterId, PAGE)) {
      attempt(transitionId);
    }
  }

  boolean excludesAdmission(UUID transitionId) {
    return settlements.excludesAdmission(transitionId);
  }

  /** Settles at most one page after {@code after} and returns the next start. */
  UUID sweep(UUID after) {
    var page = settlements.due(after, PAGE);
    page.forEach(this::attempt);
    return page.size() < PAGE ? new UUID(0, 0) : page.getLast();
  }

  private void attempt(UUID transitionId) {
    try {
      settle(transitionId);
    } catch (RuntimeException unresolved) {
      LOG.warn("Expired gameplay admission settlement will be retried", unresolved);
    }
  }

  /** One bounded page per run, beside the shared scheduler, so the game tick is never delayed. */
  static final class Sweep {
    private final ExpiredGameplayAdmissionSettlementOwner owner;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile UUID after = new UUID(0, 0);

    Sweep(ExpiredGameplayAdmissionSettlementOwner owner) {
      this.owner = Objects.requireNonNull(owner);
    }

    @Scheduled(fixedDelayString = "${firemud.game-session.admitted-teardown.sweep-ms:15000}")
    void start() {
      if (!running.compareAndSet(false, true)) return;
      Thread.ofVirtual().name("expired-admission-sweep").start(this::run);
    }

    private void run() {
      try {
        after = owner.sweep(after);
      } catch (RuntimeException unavailable) {
        LOG.warn("Expired admission sweep is unavailable and will be repeated", unavailable);
      } finally {
        running.set(false);
      }
    }
  }
}
