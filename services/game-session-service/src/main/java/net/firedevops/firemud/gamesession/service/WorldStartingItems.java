package net.firedevops.firemud.gamesession.service;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.WorldManifest;
import net.firedevops.firemud.common.authoring.WorldThings;
import net.firedevops.firemud.common.world.CanonicalWorldInstancePreparationClient;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsRequest;
import net.firedevops.firemud.gamesession.client.GameDesignPublishedRealmPolicyClient;
import net.firedevops.firemud.gamesession.client.WorldItemSetupClient;

/**
 * Places a published version's things in the rooms of a world that is being launched. Every world
 * needs this, also one without things. The published version and the prepared rooms never change,
 * so a launch that resumes asks for exactly the same again.
 */
public final class WorldStartingItems {
  private final GameDesignPublishedRealmPolicyClient published;
  private final CanonicalWorldInstancePreparationClient world;
  private final WorldItemSetupClient entity;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The launch owner manages these shared RPC clients and their channels")
  public WorldStartingItems(
      GameDesignPublishedRealmPolicyClient published,
      CanonicalWorldInstancePreparationClient world,
      WorldItemSetupClient entity) {
    this.published = Objects.requireNonNull(published);
    this.world = Objects.requireNonNull(world);
    this.entity = Objects.requireNonNull(entity);
  }

  /** The caller must have World's proof that it prepared this instance from this version. */
  public void place(UUID tenant, UUID instance, UUID version) {
    var things = published.readPublishedThings(tenant, version);
    boolean anyPlaced =
        things.things().values().stream().anyMatch(thing -> !thing.starts().isEmpty());
    var rooms = anyPlaced ? world.preparedRooms(tenant, instance, version) : Map.<UUID, Long>of();
    entity.setUp(request(tenant, instance, version, things, rooms));
  }

  static SetUpWorldItemsRequest request(
      UUID tenant, UUID instance, UUID version, WorldThings things, Map<UUID, Long> rooms) {
    var request =
        SetUpWorldItemsRequest.newBuilder()
            .setTenantId(tenant.toString())
            .setGameInstanceId(instance.toString())
            .setGameVersionId(version.toString());
    things
        .things()
        .forEach((key, thing) -> {
          int kind = request.getKindsCount();
          request.addKinds(
              ItemKind.newBuilder()
                  .setKindId(WorldThings.kindId(tenant, key).toString())
                  .setGameVersionId(version.toString())
                  .setName(thing.name())
                  .setPlural(thing.plural())
                  .addAllWords(thing.names())
                  .setStacks(thing.stacks())
                  .setCanCarry(true)
                  .setHolds(thing.holds())
                  .setWornWhere(thing.worn()));
          thing
              .starts()
              .forEach((room, quantity) -> {
                var number = rooms.get(WorldManifest.placeId(tenant, "room", room));
                if (number == null) {
                  throw new IllegalStateException(
                      "World prepared no room for a published starting place");
                }
                request
                    .addGroundBuilder()
                    .setRoomInstanceId(number)
                    .setKind(kind)
                    .setQuantity(quantity);
              });
        });
    return request.build();
  }
}
