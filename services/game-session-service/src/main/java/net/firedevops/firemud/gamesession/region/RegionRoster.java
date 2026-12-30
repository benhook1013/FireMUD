package net.firedevops.firemud.gamesession.region;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.firedevops.firemud.common.command.CommandTransitions.HolderEvidence;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionCommands.Target;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.RegionalLeaseOwner;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.jooq.DSLContext;
import org.springframework.scheduling.annotation.Scheduled;

/** One logical playable-dev front end. Discovery is a request to acquire, never a lease. */
public final class RegionRoster {
  public static final String CONNECTION_SERVER = "playable-dev";

  private record FrontEnd(RegionOwner owner, long generation) {}

  private record Attempt(Optional<FrontEnd> prior, FrontEnd proposed) {}

  private final Map<CommandRegion, FrontEnd> frontEnds = new ConcurrentHashMap<>();
  private final Map<CommandRegion, Attempt> attempts = new ConcurrentHashMap<>();
  private final Map<CommandRegion, Target> targets = new ConcurrentHashMap<>();
  private final DSLContext db;
  private final String server;
  private final int intervalMs;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Injected recovery database context")
  public RegionRoster(DSLContext db, String server, int intervalMs) {
    this.db = db;
    this.server = server;
    this.intervalMs = intervalMs;
    refresh();
  }

  // The previous Pod can install a region after this Pod starts. This is still one logical
  // server. Discovering its row never grants permission to execute a turn.
  @Scheduled(initialDelay = 5000, fixedDelay = 5000)
  void refresh() {
    for (var row :
        db.fetch(
            """
            select * from gs_command_region where state in ('ACTIVE','SETTLING','CLOSING')
            """)) {
      var owner = CommandSql.owner(row);
      targets.compute(
          owner.getRegion(),
          (region, known) ->
              known != null && known.epoch() >= owner.getRegionEpoch()
                  ? known
                  : new Target(
                      region,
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

  // The install may commit, lose its reply and then lose the lease. Remember the exact fence
  // we proposed. Only a subsequent verified installation can publish its generation.
  void installing(Target target, RegionOwner owner) {
    attempts.compute(
        owner.getRegion(),
        (scope, attempted) -> {
          if (attempted != null && attempted.proposed().owner().equals(owner)) return attempted;
          // A later proposal can fail before commit. Keep the exact predecessor alongside it.
          var previous =
              target
                  .prior()
                  .flatMap(prior -> {
                    var local = frontEnds.get(scope);
                    if (local != null && local.owner().equals(prior)) return Optional.of(local);
                    if (attempted == null) return Optional.empty();
                    if (attempted.proposed().owner().equals(prior))
                      return Optional.of(attempted.proposed());
                    return attempted.prior().filter(front -> front.owner().equals(prior));
                  });
          long generation =
              previous
                  .filter(front -> front.owner().getRegionEpoch() == owner.getRegionEpoch())
                  .map(FrontEnd::generation)
                  .orElse(owner.getOwnerCount());
          return new Attempt(previous, new FrontEnd(owner, generation));
        });
  }

  boolean installed(Target target, RegionOwner owner) {
    var attempt = attempts.get(target.region());
    if (attempt == null || !attempt.proposed().owner().equals(owner))
      throw new IllegalStateException("Unexpected region installation");
    var local = attempt.proposed();
    var previous = frontEnds.put(target.region(), local);
    return previous != null && previous.generation() != local.generation();
  }

  long localGeneration(Address address) {
    var local = frontEnds.get(address.region());
    return local == null ? 0 : local.generation();
  }

  private long generation(RegionOwner owner) {
    var local = frontEnds.get(owner.getRegion());
    return local != null && owner.equals(local.owner())
        ? local.generation()
        : owner.getOwnerCount();
  }

  public Address address(RegionOwner owner, String session, String binding) {
    return new Address(
        owner.getRegion(),
        CONNECTION_SERVER,
        CommandHolder.newBuilder()
            .setSessionId(session)
            .setBindingGeneration(binding)
            .setFrontEndGeneration(generation(owner))
            .build());
  }

  /** PLAY and a definite wrong-owner response are the only times a connection reads its route. */
  public Optional<RegionOwner> owner(CommandRegion region, long epoch) {
    var row =
        CommandSql.transaction(
            db,
            tx ->
                tx.fetchOne(
                    "select * from gs_command_region where "
                        + CommandSql.REGION
                        + " and region_epoch=? and owner_server=? and state='ACTIVE'",
                    region.getTenantId(),
                    region.getGameInstanceId(),
                    region.getRegionId(),
                    epoch,
                    server));
    return Optional.ofNullable(row).map(CommandSql::owner);
  }

  public RegionConnections connections(
      AdmittedGameplayTeardown teardown, RegionalLeaseOwner leases) {
    return new RegionConnections(
        CONNECTION_SERVER,
        Optional.of(this),
        address ->
            leases
                .registered(address.region())
                .filter(owner -> {
                  long requested = address.holder().getFrontEndGeneration();
                  // A later notice is not permission to act for its holder. Recheck our own
                  // registration, withdrawing immediately if another Pod has replaced it.
                  long local = generation(owner);
                  if (requested > local) leases.confirms(owner, server);
                  return requested == local;
                })
                .isPresent(),
        address ->
            leases
                .registered(address.region())
                .filter(owner -> generation(owner) > address.holder().getFrontEndGeneration())
                .filter(owner -> leases.confirms(owner, server))
                .isPresent(),
        this::missing,
        address -> {
          var region = address.region();
          var holder = address.holder();
          UUID transition =
              CommandSql.transaction(
                  db,
                  tx ->
                      tx.fetchSingle(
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
                          .get("transition_id", UUID.class));
          if (teardown.end(transition) != AdmittedGameplayTeardown.Outcome.ENDED)
            throw new IllegalStateException("Admission teardown has not finished");
        });
  }

  /** Includes idle sessions, which would never otherwise be probed during recovery. */
  public List<Address> abandoned() {
    return db
        .fetch(
            """
            select s.*,a.region_id from gs_command_session s join gs_command_actor a
              using(tenant_id,game_instance_id,namespace_id,actor_id)
              join gs_command_region r using(tenant_id,game_instance_id,region_id)
             where s.connection_server=? and s.front_end_generation<r.owner_count and s.end_reason is null
               and r.state='ACTIVE' and r.owner_server=?
               and a.open_binding_generation=s.binding_generation
            """,
            CONNECTION_SERVER,
            server)
        .map(CommandSql::address)
        .stream()
        .filter(address -> localGeneration(address) > address.holder().getFrontEndGeneration())
        .toList();
  }

  private HolderEvidence missing(Address address) {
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
        || !CONNECTION_SERVER.equals(CommandSql.text(row, "connection_server"))
        || holder.getFrontEndGeneration() != CommandSql.number(row, "front_end_generation"))
      return HolderEvidence.REPLACED;
    return HolderEvidence.NOT_SERVED;
  }
}
