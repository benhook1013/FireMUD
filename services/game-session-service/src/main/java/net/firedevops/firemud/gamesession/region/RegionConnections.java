package net.firedevops.firemud.gamesession.region;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;

/** One process's exact output addresses. A replacement never inherits an older socket's answers. */
public final class RegionConnections implements RegionSessions {
  private final ConcurrentMap<Address, RegionPlayerCommands> live = new ConcurrentHashMap<>();
  private final String server;
  private final Function<Address, HolderEvidence> missing;
  private final Consumer<Address> teardown;

  public RegionConnections(
      String server, Function<Address, HolderEvidence> missing, Consumer<Address> teardown) {
    this.server = server;
    this.missing = missing;
    this.teardown = teardown;
  }

  public void open(RegionPlayerCommands player) {
    if (!server.equals(player.address().server())
        || live.putIfAbsent(player.address(), player) != null) {
      throw new IllegalStateException("Connection already registered or addressed elsewhere");
    }
  }

  public boolean serves(ForwardedCommand command) {
    var holder =
        net.firedevops.firemud.gamesession.v1.CommandHolder.newBuilder()
            .setBindingGeneration(command.getBindingGeneration())
            .setFrontEndGeneration(command.getFrontEndGeneration())
            .setSessionId(command.getPlayer().getSessionId())
            .build();
    var player = live.get(new Address(command.getExpectedOwner().getRegion(), server, holder));
    return player != null && player.serves(command);
  }

  @Override
  public void stopOutput(Address address) {
    var player = live.get(address);
    if (player != null) player.stop();
  }

  @Override
  public HolderEvidence probe(Address address) {
    var player = live.get(address);
    if (player != null && player.served()) return HolderEvidence.SERVED;
    if (player != null && player.stopped()) return HolderEvidence.GONE;
    return missing.apply(address);
  }

  @Override
  public boolean deliver(Notice notice) {
    if (notice.recipientKind() != RecipientKind.CONNECTION || !server.equals(notice.recipient()))
      return false;
    boolean confirmed = true;
    for (var result : notice.results()) {
      var address = result.address().orElseThrow();
      var player = live.get(address);
      try {
        if (player != null && player.served()) {
          if (!player.result(result)) confirmed = false;
        } else {
          var status = probe(address);
          if (status != HolderEvidence.GONE
              && status != HolderEvidence.REPLACED
              && status != HolderEvidence.CRASHED) confirmed = false;
        }
      } catch (RuntimeException failedWrite) {
        confirmed = false;
      }
    }
    return confirmed;
  }

  @Override
  public void teardown(Address address) {
    stopOutput(address);
    teardown.accept(address);
    live.remove(address);
  }
}
