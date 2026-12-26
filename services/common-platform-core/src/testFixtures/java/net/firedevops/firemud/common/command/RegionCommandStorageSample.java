package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.RegionCommandExamples.*;

import java.io.PrintStream;
import java.util.HexFormat;
import java.util.UUID;
import java.util.stream.IntStream;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandNoticeEntry;
import net.firedevops.firemud.gamesession.v1.TickNoticePayload;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;

/** Synthetic input for measure-region-command-contract.sql. Pipe to psql. */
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

  public static void main(String[] args) {
    int regions = Integer.parseInt(args[0]);
    int ticks = Integer.parseInt(args[1]);
    if ((regions != 1 && regions != 100) || ticks <= 0) {
      throw new IllegalArgumentException("Expected 1 or 100 regions and a positive tick count");
    }
    var players = IntStream.range(0, 500).mapToObj(i -> player()).toList();
    var owners =
        IntStream.range(0, regions)
            .mapToObj(i ->
                SEVEN.toBuilder()
                    .setRegion(REGION.toBuilder().setRegionId(UUID.randomUUID().toString()))
                    .build())
            .toList();
    PrintStream out = System.out;
    long start = System.currentTimeMillis();
    out.println("CALL prepare_run(" + start + "," + ticks + ");");
    for (int tick = 0; tick < ticks && !out.checkError(); tick++) {
      var commands = new StringBuilder();
      var headers = new StringBuilder();
      int order = tick / 4 + 1;
      for (int region = 0; region < regions; region++) {
        var owner = owners.get(region);
        var notice = TickNoticePayload.newBuilder();
        var batch =
            MoveBatch.newBuilder()
                .setBatchId(id(start, tick, 250 + region))
                .setTurn(TURN.toBuilder().setOwner(owner).setTickId(tick));
        for (int i = region; i < 125; i += regions) {
          var player = players.get((tick % 4) * 125 + i);
          var command = id(start, tick, 2 * i);
          var effect = id(start, tick, 2 * i + 1);
          var move = NORTH.toBuilder().setCommandId(command).setActorOrder(order).setPlayer(player);
          var route =
              ROUTE.getRoute().toBuilder()
                  .setFromLocationVersion(order - 1)
                  .setFromRoomInstanceId(100 + order)
                  .setToRoomInstanceId(101 + order)
                  .setExitId(300 + order);
          commands
              .append(
                  String.join(
                      ",",
                      batch.getBatchId(),
                      Integer.toString(batch.getMembersCount()),
                      Long.toString(order),
                      command,
                      effect,
                      player.getPlayableStateNamespaceId(),
                      player.getAccountId(),
                      player.getCharacterId(),
                      player.getSessionId()))
              .append('\n');
          notice.addEntries(
              CommandNoticeEntry.newBuilder()
                  .setCommandId(command)
                  .setHolder(
                      CommandHolder.newBuilder()
                          .setSessionId(player.getSessionId())
                          .setBindingGeneration(move.getBindingGeneration())
                          .setFrontEndGeneration(1))
                  .setState(CommandTransitions.State.APPLIED.name())
                  .setResultVersion(order)
                  .setRoomInstanceId(route.getToRoomInstanceId()));
          batch.addMembers(
              SealedMove.newBuilder()
                  .setOrdinal(batch.getMembersCount())
                  .setEffectId(effect)
                  .setMove(move)
                  .setRoute(route));
        }
        var sealed = batch.setDigest(MoveBatchContract.digest(batch.build())).build();
        if (!MoveBatchContract.valid(sealed)) {
          throw new IllegalStateException("Invalid sample batch");
        }
        headers
            .append(
                String.join(
                    ",",
                    sealed.getBatchId(),
                    REGION.getTenantId(),
                    REGION.getGameInstanceId(),
                    owner.getRegion().getRegionId(),
                    Integer.toString(sealed.getMembersCount()),
                    HexFormat.of().formatHex(MoveBatchContract.manifest(sealed)),
                    sealed.getDigest().substring("sha256:".length()),
                    HexFormat.of().formatHex(notice.build().toByteArray())))
            .append('\n');
      }
      out.println("COPY headers FROM STDIN CSV;");
      out.print(headers);
      out.println("\\.");
      out.println("COPY moves FROM STDIN CSV;");
      out.print(commands);
      out.println("\\.");
      out.println("CALL run_tick(" + tick + ");");
    }
  }
}
