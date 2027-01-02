package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.MoveBatchContract.string;
import static net.firedevops.firemud.common.command.MoveBatchContract.uuid;
import static net.firedevops.firemud.common.command.MoveBatchContract.validOwner;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder;
import net.firedevops.firemud.entitymanagement.v1.ItemMutation;
import net.firedevops.firemud.entitymanagement.v1.SealedItem;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import net.firedevops.firemud.gamesession.v1.RegionOwner;

/** The same immutable manifest for Game Session seal, Entity apply and Entity settle. */
public final class ItemBatchContract {
  private ItemBatchContract() {}

  public static boolean validPick(RegionOwner owner, PickedMove move) {
    return MovePlanChecks.validAction(owner, move) && isItem(move.getAction().getKind());
  }

  static boolean isItem(Kind kind) {
    return switch (kind) {
      case KIND_GET,
          KIND_DROP,
          KIND_PUT,
          KIND_TAKE,
          KIND_WEAR,
          KIND_REMOVE,
          KIND_CREATE,
          KIND_EXAMINE ->
          true;
      default -> false;
    };
  }

  public static boolean validMutation(PlayerAction action, ItemMutation change) {
    var kind = action.getKind();
    if (kind == Kind.KIND_EXAMINE) {
      return change.hasExaminePlayer()
          && change.equals(
              ItemMutation.newBuilder().setExaminePlayer(change.getExaminePlayer()).build())
          && (change.getExaminePlayer().isEmpty()
              || RegionalWords.sameName(change.getExaminePlayer(), action.getItem()));
    }
    if (change.hasExaminePlayer()
        || !change.getUnknownFields().asMap().isEmpty()
        || !uuid(change.getKindId())
        || change.getQuantity() <= 0
        || (action.hasQuantity() && change.getQuantity() != action.getQuantity())) {
      return false;
    }
    if (kind == Kind.KIND_PUT || kind == Kind.KIND_TAKE) {
      if (!uuid(change.getContainerId())
          || change.getContainerId().equals(change.getItemId())
          || !change.hasContainerVersion()
          || change.getContainerVersion() < 0
          || (change.getContainerHolder() != Holder.HOLDER_GROUND
              && change.getContainerHolder() != Holder.HOLDER_CARRIED)) {
        return false;
      }
    } else if (!change.getContainerId().isEmpty()
        || change.hasContainerVersion()
        || change.getContainerHolder() != Holder.HOLDER_UNSPECIFIED) {
      return false;
    }
    if (kind == Kind.KIND_CREATE) {
      return change.getItemId().isEmpty()
          && !change.hasExpectedVersion()
          && change.getExpectedHolder() == Holder.HOLDER_UNSPECIFIED;
    }
    if (!CommandIntake.isV7(change.getItemId())
        || !change.hasExpectedVersion()
        || change.getExpectedVersion() < 0) {
      return false;
    }
    return switch (kind) {
      case KIND_GET -> change.getExpectedHolder() == Holder.HOLDER_GROUND;
      case KIND_TAKE -> change.getExpectedHolder() == Holder.HOLDER_CONTAINER;
      case KIND_DROP, KIND_PUT -> change.getExpectedHolder() == Holder.HOLDER_CARRIED;
      case KIND_REMOVE, KIND_WEAR ->
          change.getExpectedHolder() == Holder.HOLDER_CARRIED && change.getQuantity() == 1;
      default -> false;
    };
  }

  public static boolean valid(ItemBatch batch) {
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
          || !validMutation(move.getAction(), member.getMutation())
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
  public static boolean answersMatch(ItemBatch batch, ItemBatchAnswers stored) {
    if (!valid(batch)
        || !stored.getUnknownFields().asMap().isEmpty()
        || !batch.getBatchId().equals(stored.getBatchId())
        || !batch.getDigest().equals(stored.getDigest())
        || batch.getMembersCount() != stored.getAnswersCount()) {
      return false;
    }
    for (int i = 0; i < batch.getMembersCount(); i++) {
      var member = batch.getMembers(i);
      var answer = stored.getAnswers(i);
      if (!answer.getUnknownFields().asMap().isEmpty()
          || !answer.hasOrdinal()
          || member.getOrdinal() != answer.getOrdinal()
          || !member.getEffectId().equals(answer.getEffectId())
          || !member.getMove().getCommandId().equals(answer.getCommandId())) {
        return false;
      }
      if (!(answer.hasNever()
          || (answer.hasRefusedReason() && !answer.getRefusedReason().isBlank())
          || (answer.hasApplied() && member.getMove().getAction().getKind() != Kind.KIND_EXAMINE)
          || (answer.hasExamination()
              && member.getMove().getAction().getKind() == Kind.KIND_EXAMINE
              && !answer.getExamination().isBlank()
              && answer.getExamination().codePointCount(0, answer.getExamination().length())
                  <= 4000))) {
        return false;
      }
    }
    return true;
  }

  /** SHA-256 of the versioned, big-endian manifest. Never hash a protobuf serialization. */
  public static String digest(ItemBatch batch) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest(batch)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  public static byte[] manifest(ItemBatch batch) {
    try {
      var bytes = new ByteArrayOutputStream();
      var out = new DataOutputStream(bytes);
      var owner = batch.getTurn().getOwner();
      var region = owner.getRegion();
      string(out, "firemud/item-batch/be-v1");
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

  private static void writeMember(DataOutputStream out, SealedItem member) throws IOException {
    var move = member.getMove();
    MoveBatchContract.writePick(out, member.getOrdinal(), member.getEffectId(), move);
    var place = move.getPlace();
    out.writeLong(place.getRoomInstanceId());
    out.writeLong(place.getLocationVersion());
    out.writeLong(place.getLifecycleEpoch());
    var action = move.getAction();
    out.writeInt(action.getKindValue());
    string(out, action.getItem());
    string(out, action.getContainer());
    out.writeInt(action.getQuantity());
    var change = member.getMutation();
    if (action.getKind() == Kind.KIND_EXAMINE) {
      string(out, change.getExaminePlayer());
      return;
    }
    uuid(out, change.getKindId());
    out.writeInt(change.getQuantity());
    out.writeInt(change.getExpectedHolderValue());
    if (change.hasExpectedVersion()) {
      uuid(out, change.getItemId());
      out.writeLong(change.getExpectedVersion());
    }
    out.writeInt(change.getContainerHolderValue());
    if (change.hasContainerVersion()) {
      uuid(out, change.getContainerId());
      out.writeLong(change.getContainerVersion());
    }
  }
}
