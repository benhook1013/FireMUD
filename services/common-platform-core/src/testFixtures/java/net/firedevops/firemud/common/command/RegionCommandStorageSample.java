package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.UUID;
import java.util.stream.IntStream;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;

/** Synthetic input for measure-region-command-contract.sql. Run in an empty scratch directory. */
public final class RegionCommandStorageSample {
  private RegionCommandStorageSample() {}

  private static PlayerExecutionContext player() {
    return NORTH.getPlayer().toBuilder()
        .setAccountId(UUID.randomUUID().toString())
        .setCharacterId(UUID.randomUUID().toString())
        .setSessionId(UUID.randomUUID().toString())
        .setPlayableStateNamespaceId(UUID.randomUUID().toString())
        .build();
  }

  // UUIDv7 fixture with a synthetic millisecond clock and a unique counter per tick.
  private static String id(long start, int tick, int counter) {
    return new UUID(
            ((start + 250L * tick) << 16) | 0x7000 | counter,
            UUID.randomUUID().getLeastSignificantBits())
        .toString();
  }

  public static void main(String[] args) throws IOException {
    long start = System.currentTimeMillis() - 250L * 800;
    var players = IntStream.range(0, 500).mapToObj(i -> player()).toList();
    try (var batches =
            Files.newBufferedWriter(Path.of("batches.csv"), StandardOpenOption.CREATE_NEW);
        var commands =
            Files.newBufferedWriter(Path.of("moves.csv"), StandardOpenOption.CREATE_NEW)) {
      for (int tick = 0; tick < 800; tick++) {
        var batch =
            MoveBatch.newBuilder()
                .setBatchId(id(start, tick, 0))
                .setTurn(TURN.toBuilder().setTickId(tick));
        int order = tick / 4 + 1;
        for (int i = 0; i < 125; i++) {
          var player = players.get((tick % 4) * 125 + i);
          var command = id(start, tick, 2 * i + 1);
          var effect = id(start, tick, 2 * i + 2);
          var move = NORTH.toBuilder().setCommandId(command).setActorOrder(order).setPlayer(player);
          var route =
              ROUTE.getRoute().toBuilder()
                  .setFromLocationVersion(order - 1)
                  .setFromRoomInstanceId(100 + order)
                  .setToRoomInstanceId(101 + order)
                  .setExitId(300 + order);
          batch.addMembers(
              SealedMove.newBuilder()
                  .setOrdinal(i)
                  .setEffectId(effect)
                  .setMove(move)
                  .setRoute(route));
          commands.write(
              tick
                  + ","
                  + i
                  + ","
                  + order
                  + ","
                  + command
                  + ","
                  + effect
                  + ","
                  + player.getPlayableStateNamespaceId()
                  + ","
                  + player.getAccountId()
                  + ","
                  + player.getCharacterId()
                  + ","
                  + player.getSessionId()
                  + "\n");
        }
        var sealed = batch.setDigest(MoveBatchContract.digest(batch.build())).build();
        if (!MoveBatchContract.valid(sealed)) {
          throw new IllegalStateException("Invalid sample batch");
        }
        batches.write(
            tick
                + ","
                + sealed.getBatchId()
                + ","
                + REGION.getTenantId()
                + ","
                + REGION.getGameInstanceId()
                + ","
                + REGION.getRegionId()
                + ","
                + HexFormat.of().formatHex(MoveBatchContract.manifest(sealed))
                + ","
                + sealed.getDigest().substring("sha256:".length())
                + "\n");
      }
    }
  }
}
