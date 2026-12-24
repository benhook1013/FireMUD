package net.firedevops.firemud.worldmanagement.tenant;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;

/**
 * The explicit first-walk check that World's own consumers run inside their SQL transaction. A
 * consumer composed with this guard accepts only first-walk instances. Retained results are read
 * before this check, so history stays readable after revocation.
 */
public final class WorldFirstWalkConsumerGuard {
  private final WorldFirstWalkInstallationRegistry registry;

  public WorldFirstWalkConsumerGuard(WorldFirstWalkInstallationRegistry registry) {
    this.registry = Objects.requireNonNull(registry, "registry");
  }

  /** Refuses a fresh effect unless the instance's registration stays current through commit. */
  Identity requireCurrentForWrite(UUID canonicalGameInstanceId) {
    return registry.lockCurrentInOwnerTransaction(canonicalGameInstanceId).identity();
  }

  /** The registration that is current for the instance in the caller's owner snapshot. */
  Identity boundIdentityInOwnerSnapshot(UUID canonicalGameInstanceId) {
    return registry.readCurrentInOwnerSnapshot(canonicalGameInstanceId).identity();
  }
}
