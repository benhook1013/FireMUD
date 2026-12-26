package net.firedevops.firemud.worldmanagement.tenant;

import java.util.Objects;
import java.util.function.BiConsumer;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldManifest.Part;
import net.firedevops.firemud.common.authoring.WorldManifest.ZonePart;
import net.firedevops.firemud.worldmanagement.tenant.WorldDesignPublicationFenceRepository.ConflictException;
import org.jooq.DSLContext;

/** Staged bytes grant no visibility. Only an exact World application pins a playable graph. */
final class WorldDraftParts {
  private final DSLContext dsl;

  WorldDraftParts(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  void stage(DraftCommitBinding binding, String digest, byte[] bytes) {
    var world = binding.world().orElseThrow();
    var part =
        world.parts().stream()
            .filter(p -> p.digest().equals(digest))
            .findFirst()
            .orElseThrow(() -> new ConflictException("Unlisted zone part"));
    part.verify(bytes);
    dsl.execute(
        "INSERT INTO world_draft_upload(commit_id,binding_digest) VALUES (?,?) ON CONFLICT DO NOTHING",
        binding.commitId(),
        binding.digest());
    if (dsl.fetchOne(
            "SELECT 1 FROM world_draft_upload WHERE commit_id=? AND binding_digest=?",
            binding.commitId(),
            binding.digest())
        == null) throw new ConflictException("Commit already names another part list");
    dsl.execute(
        "INSERT INTO world_draft_part(digest,content) VALUES (?,?) ON CONFLICT DO NOTHING",
        digest,
        bytes);
    dsl.execute(
        "INSERT INTO world_draft_part_pin(commit_id,region_key,zone_key,part_number,digest) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
        binding.commitId(),
        part.region(),
        part.zone(),
        part.number(),
        digest);
    if (dsl.fetchOne(
            "SELECT 1 FROM world_draft_part_pin r JOIN world_draft_part p USING(digest) WHERE commit_id=? AND region_key=? AND zone_key=? AND part_number=? AND digest=? AND content=?",
            binding.commitId(),
            part.region(),
            part.zone(),
            part.number(),
            digest,
            bytes)
        == null) throw new ConflictException("Stored part differs from original bytes");
  }

  /** No part outside the selected region is fetched, even for an exit into another region. */
  void readRegion(DraftCommitBinding binding, String region, BiConsumer<Part, ZonePart> receiver) {
    var world = binding.world().orElseThrow();
    if (!world.regions().containsKey(region)
        || dsl.fetchOne(
                "SELECT 1 FROM world_topology_draft_commit JOIN world_draft_graph_application USING(commit_id,request_id) WHERE commit_id=? AND binding_digest=?",
                binding.commitId(),
                binding.digest())
            == null) throw new ConflictException("Region is not in the applied graph");
    for (Part part : world.parts()) {
      if (!part.region().equals(region)) continue;
      byte[] bytes =
          dsl.fetchSingle(
                  "SELECT content FROM world_draft_part_pin JOIN world_draft_part USING(digest) WHERE commit_id=? AND region_key=? AND zone_key=? AND part_number=? AND digest=?",
                  binding.commitId(),
                  region,
                  part.zone(),
                  part.number(),
                  part.digest())
              .get(0, byte[].class);
      receiver.accept(part, part.verify(bytes));
    }
  }

  void verify(DraftCommitBinding binding, long tenant, long version) {
    int count =
        dsl.fetchSingle(
                """
                SELECT count(*) FROM world_draft_upload u JOIN world_draft_part_pin p USING(commit_id)
                WHERE commit_id=? AND u.binding_digest=?
                """,
                binding.commitId(),
                binding.digest())
            .get(0, Integer.class);
    // Compare key sets once. An outer join on a just-created version can choose to scan all
    // its epochs once per mapping, before PostgreSQL has any statistics for the new rows.
    if (count != binding.world().orElseThrow().parts().size()
        || dsl.fetchOne(
                """
                SELECT family, private_row_key FROM world_authored_topology_identity
                WHERE tenant_id=? AND version_id=? AND commit_id=?
                EXCEPT
                SELECT aggregate_type, aggregate_id FROM world_design_aggregate_epoch
                WHERE tenant_id=? AND version_id=? AND draft_revision_epoch=1
                LIMIT 1
                """,
                tenant,
                version,
                binding.commitId(),
                tenant,
                version)
            != null) throw new ConflictException("World part coverage or aggregate epoch differs");
  }
}
