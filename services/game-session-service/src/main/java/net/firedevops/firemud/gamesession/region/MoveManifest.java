package net.firedevops.firemud.gamesession.region;

import com.google.protobuf.ByteString;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;

/** Decodes the single persisted World subset. Never replan a dispatched move on recovery. */
final class MoveManifest {
  private MoveManifest() {}

  static MoveBatch read(byte[] bytes, byte[] digest) {
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      if (!string(in).equals("firemud/move-batch/be-v1"))
        throw new IOException("Unknown move manifest");
      var scope =
          CommandRegion.newBuilder()
              .setTenantId(id(in))
              .setGameInstanceId(id(in))
              .setRegionId(id(in))
              .build();
      var owner =
          RegionOwner.newBuilder()
              .setRegion(scope)
              .setExecutorFence(string(in))
              .setRegionEpoch(in.readLong())
              .setOwnerCount(in.readLong());
      var turn = CommandTurn.newBuilder().setOwner(owner).setTickId(in.readLong());
      var batch =
          MoveBatch.newBuilder()
              .setTurn(turn)
              .setBatchId(id(in))
              .setDigest("sha256:" + HexFormat.of().formatHex(digest));
      int count = in.readInt();
      for (int i = 0; i < count; i++) {
        var member = SealedMove.newBuilder().setOrdinal(in.readInt()).setEffectId(id(in));
        var move =
            PickedMove.newBuilder()
                .setCommandId(id(in))
                .setContentFingerprint(ByteString.copyFrom(in.readNBytes(32)))
                .setBindingGeneration(string(in))
                .setDirection(string(in));
        var player =
            PlayerExecutionContext.newBuilder()
                .setTenantId(scope.getTenantId())
                .setGameInstanceId(scope.getGameInstanceId())
                .setAccountId(id(in))
                .setPlayableStateNamespaceId(id(in))
                .setPlayableStateScope(in.readUnsignedByte() == 0 ? "SHARED" : "ISOLATED")
                .setCharacterId(id(in))
                .setSessionId(id(in));
        UUID realm = new UUID(in.readLong(), in.readLong());
        if (!realm.equals(new UUID(0, 0))) player.setRealmId(realm.toString());
        move.setPlayer(player).setCommandRevision(in.readLong()).setActorOrder(in.readLong());
        var route =
            MoveRoute.newBuilder()
                .setFromRoomInstanceId(in.readLong())
                .setFromLocationVersion(in.readLong())
                .setExitId(in.readLong())
                .setToRoomInstanceId(in.readLong())
                .setLifecycleEpoch(in.readLong());
        batch.addMembers(member.setMove(move).setRoute(route));
      }
      var result = batch.build();
      if (!MoveBatchContract.valid(result)
          || !Arrays.equals(bytes, MoveBatchContract.manifest(result)))
        throw new IOException("Unverified move manifest");
      return result;
    } catch (IOException invalid) {
      throw new IllegalStateException("Cannot recover sealed moves", invalid);
    }
  }

  private static String id(DataInputStream in) throws IOException {
    return new UUID(in.readLong(), in.readLong()).toString();
  }

  private static String string(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > in.available())
      throw new IOException("Invalid move manifest length");
    return new String(in.readNBytes(length), StandardCharsets.UTF_8);
  }
}
