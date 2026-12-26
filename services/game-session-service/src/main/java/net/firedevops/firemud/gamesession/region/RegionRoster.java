package net.firedevops.firemud.gamesession.region;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.jooq.DSLContext;

/** A playable-dev server has one front end per boot. Restore its regions before the first PLAY. */
public final class RegionRoster {
  private final Map<CommandRegion, Target> targets = new ConcurrentHashMap<>();
  private final DSLContext db;
  private final String server;
  private final long generation = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
  private final int intervalMs;

  public RegionRoster(DSLContext db, String server, int intervalMs) {
    this.db = db;
    this.server = server;
    this.intervalMs = intervalMs;
    for (var row :
        db.fetch(
            """
            select * from gs_command_region where owner_server=? and state in ('ACTIVE','SETTLING')
            """,
            server)) {
      var owner = CommandSql.owner(row);
      targets.put(
          owner.getRegion(),
          new Target(
              owner.getRegion(),
              owner.getRegionEpoch(),
              Optional.of(owner),
              row.get("tick_interval_ms", Integer.class)));
    }
  }

  public void assigned(CommandRegion region, long epoch) {
    targets.compute(
        region,
        (key, old) ->
            old != null && old.epoch() >= epoch
                ? old
                : new Target(key, epoch, Optional.empty(), intervalMs));
  }

  public Collection<Target> targets() {
    return List.copyOf(targets.values());
  }

  public Address address(CommandRegion region, String session, String binding) {
    return new Address(
        region,
        server,
        CommandHolder.newBuilder()
            .setSessionId(session)
            .setBindingGeneration(binding)
            .setFrontEndGeneration(generation)
            .build());
  }

  /** PLAY and a definite wrong-owner response are the only times a connection reads its route. */
  public Optional<RegionOwner> owner(CommandRegion region, long epoch) {
    var row =
        db.fetchOne(
            "select * from gs_command_region where "
                + CommandSql.REGION
                + " and region_epoch=? and owner_server=? and state='ACTIVE'",
            region.getTenantId(),
            region.getGameInstanceId(),
            region.getRegionId(),
            epoch,
            server);
    return Optional.ofNullable(row).map(CommandSql::owner);
  }

  public RegionConnections connections(AdmittedGameplayTeardown teardown) {
    return new RegionConnections(
        server,
        this::missing,
        address -> {
          var region = address.region();
          var holder = address.holder();
          UUID transition =
              db.fetchSingle(
                      """
                      select transition_id from game_session_canonical_gameplay_binding_inventory
                       where (tenant_id,game_instance_id,region_id,session_id,binding_generation)
                             =(?::uuid,?::uuid,?::uuid,?,?::numeric)
                      """,
                      region.getTenantId(),
                      region.getGameInstanceId(),
                      region.getRegionId(),
                      holder.getSessionId(),
                      holder.getBindingGeneration())
                  .get("transition_id", UUID.class);
          if (teardown.end(transition) != AdmittedGameplayTeardown.Outcome.ENDED)
            throw new IllegalStateException("Admission teardown has not finished");
        });
  }

  /** Includes idle sessions, which would never otherwise be probed during recovery. */
  public List<Address> abandoned() {
    return db.fetch(
            """
            select s.*,a.region_id from gs_command_session s join gs_command_actor a
              using(tenant_id,game_instance_id,namespace_id,actor_id)
             where s.connection_server=? and s.front_end_generation<>? and s.end_reason is null
               and a.open_binding_generation=s.binding_generation
            """,
            server,
            generation)
        .map(CommandSql::address);
  }

  private HolderEvidence missing(Address address) {
    if (!server.equals(address.server())) return HolderEvidence.NO_REPLY;
    if (address.holder().getFrontEndGeneration() != generation) return HolderEvidence.CRASHED;
    // An absent in-memory registration alone cannot end an admission. Check this precise
    // generation against committed replacement or teardown evidence.
    var region = address.region();
    var holder = address.holder();
    var row =
        db.fetchOne(
            """
            select end_reason, binding_generation, connection_server, front_end_generation
              from gs_command_session where (tenant_id,game_instance_id,session_id)
                =(?::uuid,?::uuid,?::uuid)
            """,
            region.getTenantId(),
            region.getGameInstanceId(),
            holder.getSessionId());
    if (row == null || row.get("end_reason") != null) return HolderEvidence.GONE;
    if (!holder.getBindingGeneration().equals(CommandSql.text(row, "binding_generation"))
        || !server.equals(CommandSql.text(row, "connection_server"))
        || generation != CommandSql.number(row, "front_end_generation"))
      return HolderEvidence.REPLACED;
    return HolderEvidence.NOT_SERVED;
  }
}
