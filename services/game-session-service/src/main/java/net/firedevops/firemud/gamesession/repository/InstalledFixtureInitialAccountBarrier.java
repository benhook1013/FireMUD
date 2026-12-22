package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Creates and verifies the original initial Account barrier in the isolated installed runtime. */
@SuppressFBWarnings(
    value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
    justification = "The installed fixture pins its initial Account owner to this private mount.")
public final class InstalledFixtureInitialAccountBarrier {
  private static final Logger LOG =
      LoggerFactory.getLogger(InstalledFixtureInitialAccountBarrier.class);
  private static final Path PRIVATE_OWNER =
      Path.of("/run/firemud-kind-coordination/initial-account");

  private final CanonicalGameplayAccountInitialBarrierInitializerRepository sql;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final PinnedRedisClient redis;
  private final RedisScriptCatalog scripts;
  private final Clock clock;
  private final String runId;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "The installation owns the Redis client's lifecycle and shares it with this owner.")
  public InstalledFixtureInitialAccountBarrier(
      DSLContext dsl, PinnedRedisClient redis, String namespace, String runId) {
    if (!"dev".equals(namespace) || !runId.matches("firemud-play-[0-9a-f]{8}")) {
      throw new IllegalArgumentException(
          "An installed fixture Account barrier needs an exact scope");
    }
    this.runId = runId;
    this.redis = Objects.requireNonNull(redis);
    this.clock = Clock.systemUTC();
    this.sql =
        CanonicalGameplayAccountInitialBarrierInitializerRepository.forInstalledFixture(dsl, clock);
    this.tags = new CanonicalGameplayTenantGameplayTagRepository(dsl, namespace, 1);
    this.scripts =
        RedisScriptCatalog.fromContributions(
            List.of(new CanonicalGameplayAccountInitialBarrierRedisScriptContribution()));
  }

  public boolean verifyOrInitialize(
      InitialGameplayLoginAttemptCoordinates original,
      CanonicalGameplayLoginResult login,
      CanonicalPlayableTarget target,
      CanonicalInitialPlayerLocationRequest placement) {
    var actorTarget = placement.getExpectedTarget();
    if (!"dev".equals(target.targetNamespace())
        || placement.getSchemaVersion() != 3
        || !actorTarget.hasFixturePolicySeal()
        || !target.canonicalTenantId().toString().equals(actorTarget.getCanonicalTenantUuid())
        || !target.canonicalGameInstanceId().toString().equals(actorTarget.getGameInstanceId())
        || !target
            .playableStateNamespaceId()
            .toString()
            .equals(actorTarget.getPlayableStateNamespaceUuid())
        || !login.evidence().accountId().toString().equals(placement.getCanonicalAccountUuid())) {
      return false;
    }
    var owner = currentOwner();
    var current =
        owner.verifyCurrentOpenForTarget(
            login.evidence().accountId(),
            target.canonicalTenantId(),
            target.playableStateNamespaceId());
    if (current instanceof CanonicalGameplayAccountInitialOpenProof.Refused refusal
        && refusal.reason()
            == CanonicalGameplayAccountInitialOpenProof.Reason.ORIGINAL_ATTEMPT_MISMATCH) {
      current =
          owner.initializeOnce(
              original, login, target.canonicalTenantId(), target.playableStateNamespaceId());
    }
    if (current instanceof CanonicalGameplayAccountInitialOpenProof.CurrentOpen confirmed) {
      LOG.info(
          "Installed fixture initial Account barrier verified initializer={}",
          confirmed.initializerId());
      return true;
    }
    LOG.warn(
        "Installed fixture initial Account barrier was refused reason={}",
        ((CanonicalGameplayAccountInitialOpenProof.Refused) current).reason());
    return false;
  }

  CanonicalGameplayAccountInitialBarrierRedisOwner currentOwner() {
    var currentness =
        InstalledInitialAccountBarrierObservationSource.compose(
            sql,
            tags,
            PRIVATE_OWNER.resolve("coordination.sock"),
            PRIVATE_OWNER.resolve("trust.json"),
            runId,
            clock);
    return new CanonicalGameplayAccountInitialBarrierRedisOwner(
        redis, scripts, sql, tags, currentness);
  }
}
