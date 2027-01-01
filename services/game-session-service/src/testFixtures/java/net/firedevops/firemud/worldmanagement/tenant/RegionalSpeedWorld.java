package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.ServerServiceDefinition;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.worldmanagement.service.impl.RegionLookRoom;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/** Uses the ordinary World registration guard, SQL routes, receipts and batch answers. */
public final class RegionalSpeedWorld {
  private RegionalSpeedWorld() {}

  public static ServerServiceDefinition bind(
      DSLContext sql, PlatformTransactionManager manager, String artifactJson, List<UUID> instances)
      throws Exception {
    byte[] artifact = Rfc8785CanonicalJson.canonicalizeUtf8(artifactJson);
    var registry =
        new WorldFirstWalkInstallationRegistry(
            sql,
            manager,
            "playable-dev",
            WorldFirstWalkInstallationArtifact.parse(artifact).installation());
    registry.register(artifact);
    for (var instance : instances) registry.withFirstWalkLaunch(instance, () -> true);
    var moves = new RegionMoveRepository(sql, manager, new WorldFirstWalkConsumerGuard(registry));
    var look = new RegionLookRoom(sql, new ObjectMapper());
    return RegionMovesGrpcService.bind("playable-dev", moves, Optional.of(look::read));
  }
}
