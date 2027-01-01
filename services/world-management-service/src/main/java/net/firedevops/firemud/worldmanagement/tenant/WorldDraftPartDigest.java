package net.firedevops.firemud.worldmanagement.tenant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService.WorldDraftDesignDigest;
import net.firedevops.firemud.worldmanagement.tenant.WorldDraftTopologyInputGraph.InboundSourceClosureDeclaration;
import org.jooq.DSLContext;
import tools.jackson.databind.ObjectMapper;

/**
 * Selected schema 4 for fresh content files. Preserve table order, numeric ID order and nested
 * field order byte for byte. The caller holds the freeze lock and has checked that the two
 * unsupported families are empty. The largest page of descriptions fits in a part.
 */
final class WorldDraftPartDigest {
  private static final ObjectMapper JSON = new ObjectMapper();

  private WorldDraftPartDigest() {}

  static WorldDraftDesignDigest compute(
      DSLContext dsl, long tenant, long version, InboundSourceClosureDeclaration closure) {
    WorldDraftTopologyInputGraph.requireEmptyInboundSourceClosure(closure);
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
    append(digest, "{\"regions\":[");
    rows(
        dsl,
        digest,
        tenant,
        version,
        """
        SELECT id, shard_id AS "shardId", name, coalesce(weather,'') AS weather,
            generation_seed AS "generationSeed", coalesce(generator_type,'') AS "generatorType",
            coalesce(generator_params,'') AS "generatorParams", spacing_multiplier::float8 AS "spacingMultiplier"
        FROM region
        """,
        40);
    append(digest, "],\"zones\":[");
    rows(
        dsl,
        digest,
        tenant,
        version,
        """
        SELECT id, region_id AS "regionId", name FROM zone
        """,
        40);
    append(digest, "],\"rooms\":[");
    rows(
        dsl,
        digest,
        tenant,
        version,
        """
        SELECT id, zone_id AS "zoneId", name, coalesce(description,'') AS description,
            coalesce(name_localized_variants_json,'') AS "nameLocalizedVariantsJson",
            coalesce(description_localized_variants_json,'') AS "descriptionLocalizedVariantsJson"
        FROM room
        """,
        12);
    append(digest, "],\"roomExits\":[");
    rows(
        dsl,
        digest,
        tenant,
        version,
        """
        SELECT id, from_room_id AS "fromRoomId", to_room_id AS "toRoomId", direction, cost
        FROM room_exit
        """,
        256);
    append(
        digest,
        "],\"generationRules\":[],\"worldEntitySpawnBindings\":[],\"inboundSourceClosure\":");
    var inbound = new TreeMap<>(closure.content());
    inbound.put(
        "familyCounts",
        closure.familyCounts().stream()
            .map(entry -> {
              var fields = new TreeMap<String, Object>();
              fields.put("family", entry.family().name());
              fields.put("count", entry.count());
              return fields;
            })
            .toList());
    append(digest, JSON.writeValueAsString(inbound));
    append(digest, "}");
    return new WorldDraftDesignDigest(
        Long.toString(tenant),
        Long.toString(version),
        "version:" + version,
        HexFormat.of().formatHex(digest.digest()),
        4);
  }

  private static void rows(
      DSLContext dsl,
      MessageDigest digest,
      long tenant,
      long version,
      String projection,
      int limit) {
    long previous = 0;
    while (true) {
      var page =
          dsl.fetch(
              projection + " WHERE tenant_id=? AND version_id=? AND id>? ORDER BY id LIMIT ?",
              tenant,
              version,
              previous,
              limit);
      for (var row : page) {
        if (previous > 0) append(digest, ",");
        append(digest, JSON.writeValueAsString(new TreeMap<>(row.intoMap())));
        previous = row.get("id", Long.class);
      }
      if (page.size() < limit) return;
    }
  }

  private static void append(MessageDigest digest, String part) {
    digest.update(part.getBytes(StandardCharsets.UTF_8));
  }
}
