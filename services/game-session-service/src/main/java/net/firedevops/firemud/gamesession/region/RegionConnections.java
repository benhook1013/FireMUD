package net.firedevops.firemud.gamesession.region;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Notice;
import net.firedevops.firemud.gamesession.region.RegionCommands.RecipientKind;
import net.firedevops.firemud.gamesession.region.RegionCommands.Result;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook.Arrival;
import net.firedevops.firemud.gamesession.region.RegionPlayerLook.Arriving;
import net.firedevops.firemud.gamesession.v1.ForwardedCommand;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.gamesession.v1.RegionalLine;

/** One process's exact output addresses. A replacement never inherits an older socket's answers. */
public final class RegionConnections implements RegionSessions {
  private final ConcurrentMap<Address, RegionPlayerCommands> live = new ConcurrentHashMap<>();
  private final String server;
  private final Optional<RegionRoster> roster;
  private final Predicate<Address> registered;
  private final Predicate<Address> superseded;
  private final Function<Address, HolderEvidence> missing;
  private final Consumer<Address> teardown;

  public RegionConnections(
      String server, Function<Address, HolderEvidence> missing, Consumer<Address> teardown) {
    this(server, Optional.empty(), ignored -> true, ignored -> false, missing, teardown);
  }

  RegionConnections(
      String server,
      Optional<RegionRoster> roster,
      Predicate<Address> registered,
      Predicate<Address> superseded,
      Function<Address, HolderEvidence> missing,
      Consumer<Address> teardown) {
    this.server = server;
    this.roster = roster;
    this.registered = registered;
    this.superseded = superseded;
    this.missing = missing;
    this.teardown = teardown;
  }

  @Override
  public void installing(RegionCommands.Target target, RegionOwner owner) {
    roster.ifPresent(local -> local.installing(target, owner));
  }

  @Override
  public void installed(RegionCommands.Target target, RegionOwner owner) {
    if (roster.isEmpty() || !roster.get().installed(target, owner)) return;
    // The replacement fence is proven. Retire only the sockets whose PLAY is now stale.
    live.forEach((address, player) -> {
      if (address.region().equals(target.region()) && !local(address)) stop(address, player);
    });
  }

  private long localGeneration(Address address) {
    return roster.isPresent()
        ? roster.get().localGeneration(address)
        : address.holder().getFrontEndGeneration();
  }

  public boolean local(Address address) {
    return server.equals(address.server())
        && localGeneration(address) == address.holder().getFrontEndGeneration();
  }

  public boolean current(Address address) {
    return server.equals(address.server()) && registered.test(address);
  }

  public boolean superseded(Address address) {
    return server.equals(address.server()) && superseded.test(address);
  }

  public void open(RegionPlayerCommands player) {
    var address = player.address();
    if (!current(address) || live.putIfAbsent(address, player) != null) {
      throw new IllegalStateException("Connection already registered or addressed elsewhere");
    }
    // Installation can retire the previous generation between the check and registration.
    if (!local(address)) {
      stop(address, player);
      throw new IllegalStateException("Connection generation changed during registration");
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
    if (player != null) stop(address, player);
  }

  private void stop(Address address, RegionPlayerCommands player) {
    player.stop();
    live.remove(address, player);
  }

  @Override
  public HolderEvidence probe(Address address) {
    // Only the settling scheduler asks this question, after proving its lease and installation.
    if (!server.equals(address.server())) return HolderEvidence.NO_REPLY;
    long generation = localGeneration(address);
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

  private static final class Outputs {
    final ArrayList<Result> own = new ArrayList<>();
    final ArrayList<RegionalLine> others = new ArrayList<>();
  }

  @Override
  public boolean deliver(Notice notice) {
    if (notice.recipientKind() != RecipientKind.CONNECTION || !server.equals(notice.recipient()))
      return false;
    boolean confirmed = true;
    var groups = new LinkedHashMap<Address, Outputs>();
    for (var result : notice.results())
      groups
          .computeIfAbsent(result.address().orElseThrow(), ignored -> new Outputs())
          .own
          .add(result);
    for (var line : notice.observers()) {
      for (var address : line.recipients()) {
        var group = groups.computeIfAbsent(address, ignored -> new Outputs());
        group.others.add(line.line());
      }
    }
    var views = views(groups);
    for (var entry : groups.entrySet()) {
      var address = entry.getKey();
      var outputs = entry.getValue();
      var player = live.get(address);
      try {
        // A settling installation can probe holders but cannot retire their notices.
        if (!current(address)) {
          if (!superseded(address)) confirmed = false;
        } else if (player != null && player.served()) {
          if (notice.source() == null) {
            for (var result : outputs.own)
              if (!player.result(result, views.get(address))) confirmed = false;
          } else if (!player.results(
              outputs.own, notice.source(), outputs.others, views.get(address))) confirmed = false;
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

  /** One shared read, started before any answer is written, shows every mover their new room. */
  private Map<Address, Arriving> views(Map<Address, Outputs> groups) {
    var addresses = new ArrayList<Address>();
    var arrivals = new ArrayList<Arrival>();
    RegionPlayerLook look = null;
    for (var entry : groups.entrySet()) {
      var player = live.get(entry.getKey());
      if (player == null) continue;
      var arrival = player.arrival(entry.getValue().own);
      if (arrival.isEmpty()) continue;
      addresses.add(entry.getKey());
      arrivals.add(arrival.get());
      // Every connection of this process has the same reader.
      look = player.look();
    }
    var views = new HashMap<Address, Arriving>();
    if (look == null) return views;
    var reads = look.arrivals(arrivals);
    for (int i = 0; i < addresses.size(); i++) views.put(addresses.get(i), reads.get(i));
    return views;
  }

  @Override
  public void teardown(Address address) {
    if (!current(address) && !superseded(address))
      throw new IllegalStateException("The installation cannot confirm this holder");
    stopOutput(address);
    teardown.accept(address);
  }
}
