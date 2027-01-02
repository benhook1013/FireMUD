package net.firedevops.firemud.common.command;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.UUID;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.MoveRoute;
import net.firedevops.firemud.worldmanagement.v1.SealedMove;

/** The same immutable manifest for Game Session seal, World apply and World settle. */
public final class MoveBatchContract {
  private MoveBatchContract() {}

  public static boolean validOwner(RegionOwner owner) {
    var region = owner.getRegion();
    return owner.getUnknownFields().asMap().isEmpty()
        && region.getUnknownFields().asMap().isEmpty()
        && uuid(region.getTenantId())
        && uuid(region.getGameInstanceId())
        && uuid(region.getRegionId())
        && owner.getRegionEpoch() > 0
        && !owner.getExecutorFence().isBlank()
        && owner.getOwnerCount() > 0;
  }

  /** Whether a regional command identity uses the canonical, nonzero UUID spelling. */
  public static boolean uuid(String value) {
    try {
      var id = UUID.fromString(value);
      return !id.equals(new UUID(0, 0)) && id.toString().equals(value);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  public static boolean validPick(RegionOwner owner, PickedMove move) {
    return validIdentity(owner, move)
        && !move.hasAction()
        && !move.hasPlace()
        && !move.getDirection().isBlank();
  }

  static boolean validIdentity(RegionOwner owner, PickedMove move) {
    var player = move.getPlayer();
    return move.getUnknownFields().asMap().isEmpty()
        && player.getUnknownFields().asMap().isEmpty()
        && player.getTenantId().equals(owner.getRegion().getTenantId())
        && player.getGameInstanceId().equals(owner.getRegion().getGameInstanceId())
        && uuid(player.getPlayableStateNamespaceId())
        && ("SHARED".equals(player.getPlayableStateScope())
            || "ISOLATED".equals(player.getPlayableStateScope()))
        && uuid(player.getAccountId())
        && uuid(player.getCharacterId())
        && uuid(player.getSessionId())
        && (player.getRealmId().isEmpty() || uuid(player.getRealmId()))
        && CommandIntake.isV7(move.getCommandId())
        && move.getCommandRevision() > 0
        && move.getContentFingerprint().size() == 32
        && move.getBindingGeneration().matches("[1-9][0-9]*")
        && move.getActorOrder() > 0;
  }

  static boolean validRoute(MoveRoute route) {
    return route.getUnknownFields().asMap().isEmpty()
        && route.getFromRoomInstanceId() > 0
        && route.hasFromLocationVersion()
        && route.getFromLocationVersion() >= 0
        && route.getFromLocationVersion() < Long.MAX_VALUE
        && route.getExitId() > 0
        && route.getToRoomInstanceId() > 0
        && route.getFromRoomInstanceId() != route.getToRoomInstanceId()
        && route.getLifecycleEpoch() > 0;
  }

  public static boolean valid(MoveBatch batch) {
    var turn = batch.getTurn();
    if (!batch.getUnknownFields().asMap().isEmpty()
        || !turn.getUnknownFields().asMap().isEmpty()
        || !validOwner(turn.getOwner())
        || !turn.hasTickId()
        || turn.getTickId() < 0
        || !uuid(batch.getBatchId())
        || batch.getMembersCount() == 0) {
      return false;
    }
    int last = -1;
    var actors = new HashSet<String>();
    var effects = new HashSet<String>();
    var commands = new HashSet<String>();
    for (var member : batch.getMembersList()) {
      var move = member.getMove();
      if (!member.getUnknownFields().asMap().isEmpty()
          || !member.hasOrdinal()
          || member.getOrdinal() <= last
          || !CommandIntake.isV7(member.getEffectId())
          || !validPick(turn.getOwner(), move)
          || !validRoute(member.getRoute())
          || !actors.add(move.getPlayer().getCharacterId())
          || !effects.add(member.getEffectId())
          || !commands.add(move.getCommandId())) {
        return false;
      }
      last = member.getOrdinal();
    }
    return batch.getDigest().equals(digest(batch));
  }

  /** A transport error, ownership rejection or incomplete list is never result evidence. */
  public static boolean answersMatch(MoveBatch batch, MoveBatchAnswers stored) {
    if (!valid(batch)
        || !batch.getBatchId().equals(stored.getBatchId())
        || !batch.getDigest().equals(stored.getDigest())
        || batch.getMembersCount() != stored.getAnswersCount()) {
      return false;
    }
    for (int i = 0; i < batch.getMembersCount(); i++) {
      var member = batch.getMembers(i);
      var answer = stored.getAnswers(i);
      if (!answer.hasOrdinal()
          || member.getOrdinal() != answer.getOrdinal()
          || !member.getEffectId().equals(answer.getEffectId())
          || !member.getMove().getCommandId().equals(answer.getCommandId())) {
        return false;
      }
      if (!(answer.hasNever()
          || (answer.hasRefusedReason() && !answer.getRefusedReason().isBlank())
          || (answer.hasAppliedVersion()
              && answer.getAppliedVersion() == member.getRoute().getFromLocationVersion() + 1))) {
        return false;
      }
    }
    return true;
  }

  /** SHA-256 of the versioned, big-endian manifest. Never hash a protobuf serialization. */
  public static String digest(MoveBatch batch) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest(batch)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  public static byte[] manifest(MoveBatch batch) {
    try {
      var bytes = new ByteArrayOutputStream();
      var out = new DataOutputStream(bytes);
      var owner = batch.getTurn().getOwner();
      var region = owner.getRegion();
      string(out, "firemud/move-batch/be-v1");
      uuid(out, region.getTenantId());
      uuid(out, region.getGameInstanceId());
      uuid(out, region.getRegionId());
      string(out, owner.getExecutorFence());
      out.writeLong(owner.getRegionEpoch());
      out.writeLong(owner.getOwnerCount());
      out.writeLong(batch.getTurn().getTickId());
      uuid(out, batch.getBatchId());
      out.writeInt(batch.getMembersCount());
      for (var member : batch.getMembersList()) {
        writeMember(out, member);
      }
      return bytes.toByteArray();
    } catch (IOException impossible) {
      throw new UncheckedIOException(impossible);
    }
  }

  private static void writeMember(DataOutputStream out, SealedMove member) throws IOException {
    var move = member.getMove();
    writePick(out, member.getOrdinal(), member.getEffectId(), move);
    var route = member.getRoute();
    out.writeLong(route.getFromRoomInstanceId());
    out.writeLong(route.getFromLocationVersion());
    out.writeLong(route.getExitId());
    out.writeLong(route.getToRoomInstanceId());
    out.writeLong(route.getLifecycleEpoch());
  }

  static void writePick(DataOutputStream out, int ordinal, String effect, PickedMove move)
      throws IOException {
    var player = move.getPlayer();
    out.writeInt(ordinal);
    uuid(out, effect);
    uuid(out, move.getCommandId());
    move.getContentFingerprint().writeTo(out);
    string(out, move.getBindingGeneration());
    string(out, move.getDirection());
    uuid(out, player.getAccountId());
    uuid(out, player.getPlayableStateNamespaceId());
    out.writeByte("SHARED".equals(player.getPlayableStateScope()) ? 0 : 1);
    uuid(out, player.getCharacterId());
    uuid(out, player.getSessionId());
    if (player.getRealmId().isEmpty()) {
      out.writeLong(0);
      out.writeLong(0);
    } else {
      uuid(out, player.getRealmId());
    }
    out.writeLong(move.getCommandRevision());
    out.writeLong(move.getActorOrder());
  }

  static void uuid(DataOutputStream out, String value) throws IOException {
    var id = UUID.fromString(value);
    out.writeLong(id.getMostSignificantBits());
    out.writeLong(id.getLeastSignificantBits());
  }

  static void string(DataOutputStream out, String value) throws IOException {
    byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(utf8.length);
    out.write(utf8);
  }
}
