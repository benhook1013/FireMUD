package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotEvidence;
import net.firedevops.firemud.common.account.authority.AccountIssuerSourceSnapshotGrpcCodec.ReadRequest;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayAccountIssuerStateSource.BudgetedProtectedIssuerRedisSource;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution;
import org.jooq.DSLContext;

/**
 * Installs the initial issuer state of an ordinary {@code playable-dev} installation and opens it
 * once, through the same canonical owner as every other issuer. World's current registration takes
 * the place of the fixture's held coordination; no new signed evidence is involved.
 */
public final class OrdinaryFirstWalkIssuerBootstrap {
  private static final String NAMESPACE = "playable-dev";
  // One observation brackets the Account read with two World, Redis and package checks.
  private static final Duration OBSERVATION_BUDGET = Duration.ofSeconds(15);

  private final DSLContext dsl;
  private final AccountIssuerAuthoritySourceClient account;
  private final OrdinaryFirstWalkIssuerCurrentness currentness;
  private final OrdinaryFirstWalkIssuerLayoutSource layouts;
  private final RedisScriptCatalog scripts =
      RedisScriptCatalog.fromContributions(
          List.of(new CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution()));

  /**
   * @param account Account's issuer source client for the {@code playable-dev} workload
   */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected DSL context owns the issuer transactions; the class is final.")
  public OrdinaryFirstWalkIssuerBootstrap(
      String namespace,
      DSLContext dsl,
      AccountIssuerAuthoritySourceClient account,
      OrdinaryFirstWalkIssuerCurrentness currentness) {
    if (!NAMESPACE.equals(namespace)) {
      throw new IllegalStateException("First-walk issuer bootstrap runs only in playable-dev");
    }
    this.dsl = Objects.requireNonNull(dsl);
    this.account = Objects.requireNonNull(account);
    this.currentness = Objects.requireNonNull(currentness);
    this.layouts = new OrdinaryFirstWalkIssuerLayoutSource(currentness);
  }

  /** The installed issuer; an exact retry returns equal values. */
  public record Open(Identity registration, String anchorDigest, String liveEpoch) {}

  /**
   * Installs and opens the issuer, or reads back the already open one and proves its physical
   * partition again. Call it only after the realm pointer is OPEN and the instance is RUNNING, and
   * call it again with the same registration after any unknown outcome. The legacy disposition must
   * already be VERIFIED: the install tool runs the migration driver for it, and no retry here can.
   */
  public Open ensureOpen(Identity registration) {
    var layout =
        layouts
            .prepare(
                registration,
                Deadline.after(OBSERVATION_BUDGET.toNanos(), TimeUnit.NANOSECONDS),
                null)
            .layout();
    var installed =
        CanonicalGameplayIssuerBootstrapCoverageOwner.installInitialOpenFromCurrentSources(
            dsl, currentness.writer(), scripts, layout, currentSource(registration));
    return new Open(
        registration,
        installed.anchor().exactAnchorDigest(),
        installed.control().liveBarrierEpoch().toString());
  }

  /**
   * The current issuer state for binding, FINAL and movement owners. Each read proves the
   * registration again on both sides of the Account read, within the caller's budget when it has
   * one.
   */
  CanonicalGameplayAccountIssuerStateSource currentSource(Identity registration) {
    Objects.requireNonNull(registration, "registration");
    BudgetedProtectedIssuerRedisSource redis =
        (issuer, deadline, budget) -> {
          if (!AccountIssuerSourceSnapshotEvidence.ISSUER_ID.equals(issuer)) {
            throw new IllegalStateException("Exact first-walk issuer required");
          }
          return layouts
              .prepare(registration, deadline, budget)
              .storage()
              .incarnation("firemud-playable-dev-issuer:" + registration.namespaceUid());
        };
    return new CanonicalGameplayAccountIssuerStateSource(
        account,
        new ReadRequest(
            OrdinaryFirstWalkIssuerLayoutSource.requestId(registration),
            NAMESPACE,
            AccountIssuerSourceSnapshotEvidence.ISSUER_ID,
            Optional.empty()),
        redis,
        OBSERVATION_BUDGET);
  }

  /** The Coordination Redis client whose identity the registration was checked against. */
  PinnedRedisClient writer() {
    return currentness.writer();
  }
}
