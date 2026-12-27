package net.firedevops.firemud.common.authoring;

import static net.firedevops.firemud.common.authoring.WorldContent.invalid;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision;
import net.firedevops.firemud.worldmanagement.v1.RegionDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RoomTemplateRef;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationOperation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignScopeType;
import net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphDeclaration;
import net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphFamilyCount;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceClosureDeclaration;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceFamily;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceFamilyCount;
import tools.jackson.databind.ObjectMapper;

/**
 * The reviewed first-world header. A part declares fresh aggregate and containing region epochs of
 * zero for its zone (part zero), rooms and source exits. Their order is zone, room key, exit
 * direction. Keys and the tenant alone determine every identity. No place list travels in a
 * receipt.
 */
public record WorldManifest(
    String start,
    Map<String, String> regions,
    List<Part> parts,
    int rooms,
    int exits,
    String topicsDigest,
    int topicsBytes,
    String thingsDigest,
    int thingsBytes,
    String sourceDigest) {
  public static final int MAX_PART_BYTES = 256 * 1024;
  public static final int MAX_HEADER_BYTES = 32 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Comparator<Part> ZONE_ORDER =
      Comparator.comparing(Part::region).thenComparing(Part::zone);

  public record Part(String region, String zone, int number, String digest, int bytes) {
    public Part {
      if (!WorldContent.isKey(region)
          || !WorldContent.isKey(zone)
          || number < 0
          || bytes < 1
          || bytes > MAX_PART_BYTES
          || !digest.matches("sha256:[0-9a-f]{64}")) throw invalid("invalid world part reference");
    }

    public ZonePart verify(byte[] content) {
      if (content.length != bytes || !digest.equals(DevOperatorAction.sha256(content)))
        throw invalid("zone " + zone + ": part digest or size differs");
      try {
        var part = JSON.readValue(content, ZonePart.class);
        if (!region.equals(part.region())
            || !zone.equals(part.zone())
            || number != part.number()
            || !Arrays.equals(content, canonical(part))) throw invalid("part differs");
        WorldContent.name(JSON.valueToTree(part.name()), "zone");
        for (var entry : part.rooms().entrySet()) {
          if (!WorldContent.isKey(entry.getKey())) throw invalid("invalid room key");
          var room = entry.getValue();
          WorldContent.name(JSON.valueToTree(room.name()), "room");
          WorldContent.text(
              JSON.valueToTree(room.description()), "room", WorldContent.MAX_TEXT, true);
          room.exits()
              .forEach((direction, target) -> {
                if (WorldContent.Direction.of(direction).isEmpty()
                    || !WorldContent.isKey(target.room())
                    || !WorldContent.isKey(target.region())) throw invalid("invalid exit");
              });
        }
        return part;
      } catch (RuntimeException malformed) {
        throw invalid("zone " + zone + ": invalid canonical part");
      }
    }
  }

  public record Destination(String region, String room) {}

  public record Room(String name, String description, Map<String, Destination> exits) {
    public Room {
      exits = Map.copyOf(exits);
    }

    @Override
    public String toString() {
      return "Room";
    }
  }

  public record ZonePart(
      String region, String zone, int number, String name, Map<String, Room> rooms) {
    public ZonePart {
      rooms = Map.copyOf(rooms);
    }

    @Override
    public String toString() {
      return "ZonePart[" + zone + "/" + number + "]";
    }
  }

  public WorldManifest {
    regions = java.util.Collections.unmodifiableMap(new TreeMap<>(regions));
    parts = List.copyOf(parts);
    if (!WorldContent.isKey(start)
        || parts.isEmpty()
        || regions.size() > WorldContent.MAX_REGIONS
        || rooms < 1
        || rooms > WorldContent.MAX_ROOMS
        || exits < 0
        || exits > rooms * 6
        || !topicsDigest.matches("sha256:[0-9a-f]{64}")
        || !sourceDigest.matches("sha256:[0-9a-f]{64}")
        || topicsBytes < 1
        || topicsBytes > MAX_PART_BYTES
        || !thingsDigest.matches("sha256:[0-9a-f]{64}")
        || thingsBytes < 1
        || thingsBytes > MAX_PART_BYTES) throw invalid("world header exceeds its limits");
    var seenRegions = new HashSet<String>();
    var zones = new HashSet<String>();
    Part previous = null;
    int next = 0;
    int total = 0;
    for (Part part : parts) {
      if (previous == null || ZONE_ORDER.compare(previous, part) != 0) {
        if ((previous != null && ZONE_ORDER.compare(previous, part) > 0) || !zones.add(part.zone()))
          throw invalid("invalid zone order");
        previous = part;
        next = 0;
      }
      if (part.number() != next++) throw invalid("invalid zone part order");
      seenRegions.add(part.region());
      total = Math.addExact(total, part.bytes());
    }
    if (zones.size() > WorldContent.MAX_ZONES
        || !seenRegions.equals(regions.keySet())
        || total > 2 * WorldContent.MAX_FILE_BYTES)
      throw invalid("world parts exceed their limits");
    regions.forEach((key, name) -> {
      if (!(WorldContent.DEFAULT_REGION.equals(key) && name.isEmpty()))
        WorldContent.name(JSON.valueToTree(name), "region");
    });
  }

  @Override
  public String toString() {
    return "WorldManifest[parts=" + parts.size() + "]";
  }

  public int count(String family) {
    return switch (family) {
      case "REGION" -> regions.size();
      case "ZONE" -> zones();
      case "ROOM" -> rooms;
      case "ROOM_EXIT" -> exits;
      case "GENERATION_RULE", "WORLD_ENTITY_SPAWN_BINDING" -> 0;
      default -> throw invalid("unsupported family");
    };
  }

  public int zones() {
    return (int) parts.stream().filter(part -> part.number() == 0).count();
  }

  public String canonicalJson() {
    return new String(canonical(this), StandardCharsets.UTF_8);
  }

  public static WorldManifest parse(String json) {
    if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_HEADER_BYTES)
      throw invalid("world header is too large");
    try {
      var result = JSON.readValue(json, WorldManifest.class);
      if (result.canonicalJson().equals(json)) return result;
    } catch (RuntimeException malformed) {
      // Never attach a parser diagnostic containing the original input.
    }
    throw invalid("canonical world header required");
  }

  static WorldManifest describe(WorldContent content) {
    var topics = WorldHelpTopics.of(content);
    if (topics.canonicalBytes().length > MAX_PART_BYTES)
      throw invalid("topics: larger than 262144 canonical bytes");
    var regions = new TreeMap<String, String>();
    content.regions().forEach((key, region) -> regions.put(key, region.name()));
    var parts = new ArrayList<Part>();
    split(content, (part, bytes) -> parts.add(part));
    var result =
        new WorldManifest(
            content.start(),
            regions,
            parts,
            content.rooms().size(),
            content.rooms().values().stream().mapToInt(room -> room.exits().size()).sum(),
            topics.digest(),
            topics.canonicalBytes().length,
            content.things().digest(),
            content.things().canonicalBytes().length,
            DevOperatorAction.sha256(content.canonicalJson().getBytes(StandardCharsets.UTF_8)));
    if (canonical(result).length > MAX_HEADER_BYTES) throw invalid("world header is too large");
    return result;
  }

  /**
   * Emits one part at a time. The file reader already established start, reachability and return
   * exits.
   */
  public static void split(WorldContent source, BiConsumer<Part, byte[]> sink) {
    var byZone = new TreeMap<String, String>();
    var groups = new java.util.LinkedHashMap<String, List<String>>();
    source
        .regions()
        .forEach((region, value) ->
            value
                .zones()
                .forEach(zone -> {
                  byZone.put(zone, region);
                  groups.put(zone, new ArrayList<>());
                }));
    source.rooms().forEach((key, room) -> groups.get(room.zone()).add(key));
    groups.forEach((zone, keys) -> {
      String region = byZone.get(zone);
      String name = source.zones().get(zone);
      int number = 0;
      var rooms = new TreeMap<String, Room>();
      int length = canonical(new ZonePart(region, zone, number, name, rooms)).length;
      for (String key : keys) {
        var room = source.rooms().get(key);
        var ways = new TreeMap<String, Destination>();
        room.exits()
            .forEach((direction, to) ->
                ways.put(
                    direction.word(),
                    new Destination(byZone.get(source.rooms().get(to).zone()), to)));
        var row = new Room(room.name(), room.description(), ways);
        int size = canonical(Map.of(key, row)).length - 2;
        if (length + size + 1 > MAX_PART_BYTES && !rooms.isEmpty()) {
          emit(new ZonePart(region, zone, number++, name, rooms), sink);
          rooms.clear();
          length = canonical(new ZonePart(region, zone, number, name, rooms)).length;
        }
        length += size + (rooms.isEmpty() ? 0 : 1);
        rooms.put(key, row);
      }
      emit(new ZonePart(region, zone, number, name, rooms), sink);
    });
  }

  private static void emit(ZonePart part, BiConsumer<Part, byte[]> sink) {
    byte[] bytes = canonical(part);
    sink.accept(
        new Part(
            part.region(),
            part.zone(),
            part.number(),
            DevOperatorAction.sha256(bytes),
            bytes.length),
        bytes);
  }

  private static byte[] canonical(Object value) {
    try {
      return Rfc8785CanonicalJson.canonicalizeStrictUtf8(JSON.writeValueAsString(value));
    } catch (IOException | RuntimeException malformed) {
      throw invalid("world part cannot be encoded");
    }
  }

  public static UUID placeId(UUID tenant, String kind, String key) {
    return derivedId("playable-dev-authored-place/v1", kind, tenant.toString(), key);
  }

  public static UUID derivedId(String... parts) {
    byte[] identity = String.join("\n", parts).getBytes(StandardCharsets.US_ASCII);
    var hash =
        ByteBuffer.wrap(
            HexFormat.of()
                .parseHex(DevOperatorAction.sha256(identity).substring("sha256:".length())));
    return new UUID(
        (hash.getLong() & 0xffffffffffff0fffL) | 0x8000L,
        (hash.getLong() & 0x3fffffffffffffffL) | 0x8000000000000000L);
  }

  /**
   * The typed World prefix of an initial proposal. Region revisions fence the manifest's places.
   */
  public List<WorldDesignMutationRevision> regionHeaders(
      TargetProof target,
      UUID commitId,
      java.util.function.IntFunction<UUID> revisionIds,
      String defaultName) {
    var mutations = new ArrayList<WorldDesignMutationRevision>();
    regions.forEach((key, name) -> {
      String region = placeId(target.canonicalTenantId(), "region", key).toString();
      var element =
          WorldDesignMutationRevision.newBuilder()
              .setCommitId(commitId.toString())
              .setLogicalRevisionId(revisionIds.apply(mutations.size()).toString())
              .setAggregateId(region)
              .setAggregateType(WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION)
              .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
              .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
              .setScopeId(region)
              .setRegion(
                  RegionDesignMutation.newBuilder().setName(name.isEmpty() ? defaultName : name));
      if (mutations.isEmpty()) element.setFreshGraphDeclaration(declaration(target, this));
      mutations.add(element.build());
    });
    return List.copyOf(mutations);
  }

  private static WorldFreshGraphDeclaration declaration(TargetProof target, WorldManifest content) {

    var result =
        WorldFreshGraphDeclaration.newBuilder()
            .setTenantId(target.canonicalTenantId().toString())
            .setVersionId(target.canonicalVersionId().toString())
            .setStartLocation(
                RoomTemplateRef.newBuilder()
                    .setTenantId(target.canonicalTenantId().toString())
                    .setVersionId(target.canonicalVersionId().toString())
                    .setRoomTemplateId(
                        placeId(target.canonicalTenantId(), "room", content.start()).toString()));
    count(
        result,
        WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION,
        content.regions().size());
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE, content.zones());
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM, content.rooms());
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT, content.exits());
    count(result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_GENERATION_RULE, 0);
    count(
        result, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_WORLD_ENTITY_SPAWN_BINDING, 0);
    var inbound = WorldInboundSourceClosureDeclaration.newBuilder().setSchemaVersion(1);
    for (var family :
        List.of(
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ROOT,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ATTACHMENT,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_SELECTION,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_BINDING,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_HOOK,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_SCRIPT_REFERENCE,
            WorldInboundSourceFamily.WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_TARGET_BINDING)) {
      inbound.addFamilyCounts(
          WorldInboundSourceFamilyCount.newBuilder().setFamily(family).setCount(0));
    }
    return result.setInboundSourceClosure(inbound).build();
  }

  private static void count(
      WorldFreshGraphDeclaration.Builder result, WorldDesignAggregateType family, int count) {
    result.addFamilyCounts(
        WorldFreshGraphFamilyCount.newBuilder().setFamily(family).setCount(count));
  }
}
