package net.firedevops.firemud.gamesession.region;

import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

/** The connection holder owns the output gate and rechecks generation at the actual write. */
public interface RegionSessions {
  /** Remember a proposed fence without granting any right to answer for its sockets. */
  default void installing(RegionCommands.Target target, RegionOwner owner) {}

  default void installed(RegionCommands.Target target, RegionOwner owner) {}

  void stopOutput(Address address);

  /** Ask the governing server, with a bounded wait. A local miss does not prove disconnect. */
  HolderEvidence probe(Address address);

  /**
   * A service must confirm receipt. For connections, check the original binding and deduplicate by
   * command ID. Return true only for confirmed deliveries or proven gone or superseded connections.
   */
  boolean deliver(Notice notice);

  /** Idempotent for an exact generation, including redelivery after a crash. */
  void teardown(Address address);
}
