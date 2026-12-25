package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayRegionCustody.Region;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps this process's one region executor on the grant that region custody holds. An admitted
 * player's committed installation starts it; it is never a reason to obtain a grant, so a region
 * this process does not hold is refused.
 */
final class OrdinaryFirstWalkRegionServing implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(OrdinaryFirstWalkRegionServing.class);

  private final Function<Region, Optional<Installation>> custody;
  private final OrdinaryFirstWalkRegionExecutors executors;
  private Region region;
  private Installation committed;
  private CanonicalPlayableTarget target;
  private LeaseGrant executing;
  private boolean closed;

  /**
   * @param custody the installation whose grant this process still holds for a region, usually
   *     {@link OrdinaryGameplayRegionCustody#serving}
   */
  OrdinaryFirstWalkRegionServing(
      Function<Region, Optional<Installation>> custody,
      OrdinaryFirstWalkRegionExecutors executors) {
    this.custody = Objects.requireNonNull(custody);
    this.executors = Objects.requireNonNull(executors);
  }

  /**
   * Takes over one freshly verified admission's installation. It never fails that admission: while
   * the executor cannot start, MOVE is refused and the next command tries again.
   */
  synchronized void admitted(Installation installation, CanonicalPlayableTarget admittedTarget) {
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(admittedTarget, "target");
    if (closed) return;
    var source = installation.source;
    var admitted = new Region(source.tenantId(), source.gameInstanceId(), source.regionId());
    if (region != null && !region.equals(admitted) && serve()) {
      LOG.warn("First-walk region is not executed: another region is already executing here");
      return;
    }
    // A slow admission may report after its grant was replaced. It must not stop the newer one.
    var held = custody.apply(admitted).orElse(null);
    if (region != null && held != null && held.grant != installation.grant) return;
    region = admitted;
    committed = installation;
    target = admittedTarget;
    serve();
  }

  /** Whether this process executes exactly that region under the grant it holds right now. */
  synchronized boolean serves(UUID regionId) {
    return !closed && region != null && region.regionId().equals(regionId) && serve();
  }

  /** Whether an executor runs here for that region, so that every move in it is the executor's. */
  synchronized boolean executing(Region asked) {
    return asked.equals(region) && executing != null && executors.running();
  }

  private boolean serve() {
    var held = custody.apply(region).orElse(null);
    if (held == null || held.grant != committed.grant) {
      stop();
      return false;
    }
    if (executing == committed.grant && executors.running()) return true;
    stop();
    try {
      executors.start(committed, target);
      executing = committed.grant;
      return true;
    } catch (RuntimeException unavailable) {
      LOG.warn("First-walk region execution did not start; MOVE stays refused", unavailable);
      return false;
    }
  }

  private void stop() {
    executing = null;
    executors.stop();
  }

  /** Stops execution. Its caller lets the region grant go only afterwards. */
  @Override
  public synchronized void close() {
    closed = true;
    stop();
  }
}
