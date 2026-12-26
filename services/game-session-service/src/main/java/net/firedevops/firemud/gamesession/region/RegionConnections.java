package net.firedevops.firemud.gamesession.region;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

/** One process's exact output addresses. A replacement never inherits an older socket's answers. */
public final class RegionConnections implements RegionSessions {
  private final ConcurrentMap<Address, RegionPlayerCommands> live = new ConcurrentHashMap<>();
  private final String server;
  private final BiConsumer<RegionCommands.Target, RegionOwner> installation;
  private final ToLongFunction<Address> localGeneration;
  private final Predicate<Address> registered;
  private final Predicate<Address> superseded;
  private final Function<Address, HolderEvidence> missing;
  private final Consumer<Address> teardown;

  public RegionConnections(
      String server, Function<Address, HolderEvidence> missing, Consumer<Address> teardown) {
    this(
        server,
        (target, owner) -> {},
        address -> address.holder().getFrontEndGeneration(),
        ignored -> true,
        ignored -> false,
        missing,
        teardown);
  }

  RegionConnections(
      String server,
      BiConsumer<RegionCommands.Target, RegionOwner> installation,
      ToLongFunction<Address> localGeneration,
      Predicate<Address> registered,
      Predicate<Address> superseded,
      Function<Address, HolderEvidence> missing,
      Consumer<Address> teardown) {
    this.server = server;
    this.installation = installation;
    this.localGeneration = localGeneration;
    this.registered = registered;
    this.superseded = superseded;
    this.missing = missing;
    this.teardown = teardown;
  }

  @Override
  public void installed(RegionCommands.Target target, RegionOwner owner) {
    installation.accept(target, owner);
  }

  public boolean local(Address address) {
    return server.equals(address.server())
        && localGeneration.applyAsLong(address) == address.holder().getFrontEndGeneration();
  }

  public boolean current(Address address) {
    return server.equals(address.server()) && registered.test(address);
  }

  public boolean superseded(Address address) {
    return server.equals(address.server()) && superseded.test(address);
  }

  public void open(RegionPlayerCommands player) {
    if (!current(player.address()) || live.putIfAbsent(player.address(), player) != null) {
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
    return player != null && current(player.address()) && player.serves(command);
  }

  @Override
  public void stopOutput(Address address) {
    var player = live.get(address);
    if (player != null) player.stop();
  }

  @Override
  public HolderEvidence probe(Address address) {
    // Only the settling scheduler asks this question, after proving its lease and installation.
    if (!server.equals(address.server())) return HolderEvidence.NO_REPLY;
    long generation = localGeneration.applyAsLong(address);
    long requested = address.holder().getFrontEndGeneration();
    if (generation > requested) return HolderEvidence.CRASHED;
    if (generation < requested) return HolderEvidence.NO_REPLY;
    return localEvidence(address);
  }

  private HolderEvidence localEvidence(Address address) {
    var player = live.get(address);
    if (player != null && player.served()) return HolderEvidence.SERVED;
    // Output stops before the end or transfer commits. Only the committed binding can prove it.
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
        // A settling installation can probe holders but cannot retire their notices.
        if (!current(address)) {
          if (!superseded(address)) confirmed = false;
        } else if (player != null && player.served()) {
          if (!player.result(result)) confirmed = false;
        } else {
          var status = localEvidence(address);
          if (status != HolderEvidence.GONE && status != HolderEvidence.REPLACED) confirmed = false;
        }
      } catch (RuntimeException failedWrite) {
        confirmed = false;
      }
    }
    return confirmed;
  }

  @Override
  public void teardown(Address address) {
    if (!current(address) && !superseded(address))
      throw new IllegalStateException("The installation cannot confirm this holder");
    stopOutput(address);
    teardown.accept(address);
    live.remove(address);
  }
}
