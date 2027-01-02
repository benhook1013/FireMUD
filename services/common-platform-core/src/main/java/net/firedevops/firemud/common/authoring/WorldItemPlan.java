package net.firedevops.firemud.common.authoring;

import com.google.protobuf.ByteString;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsRequest;

/** Game Session sends the launch plan. Entity can check its portable and fixed starts together. */
public final class WorldItemPlan {
  private WorldItemPlan() {}

  public static SetUpWorldItemsRequest request(
      UUID tenant, UUID instance, UUID version, WorldThings things, Function<String, Long> rooms) {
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
                var number = rooms.apply(room);
                if (number == null || number <= 0) {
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
    var population = things.population();
    var starts =
        java.util.stream.Stream.concat(population.people().stream(), population.fixed().stream())
            .map(entry -> entry.room())
            .distinct()
            .toList();
    if (!starts.isEmpty() || population.hasPortableExamine()) {
      request.setPublishedPopulation(ByteString.copyFrom(things.canonicalBytes()));
      var allRooms = new java.util.TreeSet<>(starts);
      things.things().values().forEach(thing -> allRooms.addAll(thing.starts().keySet()));
      for (var key : allRooms) {
        var number = rooms.apply(key);
        if (number == null || number <= 0)
          throw new IllegalStateException("World prepared no room for a published starting place");
        request.putPopulationRooms(key, number);
      }
    }
    return request.build();
  }
}
