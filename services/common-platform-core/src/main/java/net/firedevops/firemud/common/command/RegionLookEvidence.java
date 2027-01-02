package net.firedevops.firemud.common.command;

import static net.firedevops.firemud.common.command.MoveBatchContract.uuid;

import io.grpc.Deadline;
import io.grpc.Status;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamesession.v1.LookProof;
import net.firedevops.firemud.gamesession.v1.LookRead;

/** Validation at each boundary of an admitted player's regional presentation read. */
public final class RegionLookEvidence {
  /** The most players one batched read may cover. */
  public static final int MAX_BATCH = 64;

  private RegionLookEvidence() {}

  /** Bound the statement after pool checkout and preparation. Zero would disable the timeout. */
  public static long statementTimeoutMillis(Deadline deadline) {
    if (deadline == null) return 1000;
    long remaining = deadline.timeRemaining(TimeUnit.MILLISECONDS);
    if (remaining <= 0) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    return Math.min(1000, remaining);
  }

  public static void requireRead(LookRead read) {
    var player = read.getPlayer();
    var floor = read.getFloor();
    var region = floor.getRegion();
    var work = read.getWork();
    if (!read.getUnknownFields().asMap().isEmpty()
        || !player.getUnknownFields().asMap().isEmpty()
        || !floor.getUnknownFields().asMap().isEmpty()
        || !region.getUnknownFields().asMap().isEmpty()
        || !work.getUnknownFields().asMap().isEmpty()
        || !uuid(region.getTenantId())
        || !uuid(region.getGameInstanceId())
        || !uuid(region.getRegionId())
        || !region.getTenantId().equals(player.getTenantId())
        || !region.getGameInstanceId().equals(player.getGameInstanceId())
        || !uuid(player.getPlayableStateNamespaceId())
        || !("SHARED".equals(player.getPlayableStateScope())
            || "ISOLATED".equals(player.getPlayableStateScope()))
        || !uuid(player.getAccountId())
        || !uuid(player.getCharacterId())
        || !uuid(player.getRealmId())
        || !uuid(player.getSessionId())
        || floor.getRegionEpoch() <= 0
        || floor.getRoomInstanceId() <= 0
        || !floor.hasCommittedTick()
        || floor.getCommittedTick() < -1
        || !work.hasLastWorkTick()
        || work.getLastWorkTick() < -1
        || work.getLastWorkTick() > floor.getCommittedTick()
        || !work.hasNoLaterWorkThroughTick()
        || work.getNoLaterWorkThroughTick() != floor.getCommittedTick()) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
  }

  /** One batch reads one region at one tick. Only the players and their rooms differ. */
  public static void requireReads(List<LookRead> reads) {
    if (reads.isEmpty() || reads.size() > MAX_BATCH)
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    var first = reads.getFirst();
    for (var read : reads) {
      requireRead(read);
      if (!read.getFloor().getRegion().equals(first.getFloor().getRegion())
          || read.getFloor().getRegionEpoch() != first.getFloor().getRegionEpoch()
          || read.getFloor().getCommittedTick() != first.getFloor().getCommittedTick()
          || !read.getWork().equals(first.getWork())) {
        throw Status.INVALID_ARGUMENT.asRuntimeException();
      }
    }
  }

  /** The applied tick and version come from the same local snapshot as the returned data. */
  public static LookProof proof(LookRead read, long applied, String version) {
    var proof =
        LookProof.newBuilder()
            .setFloor(read.getFloor())
            .setAppliedWorkTick(applied)
            .setServedThroughTick(Math.max(applied, read.getFloor().getCommittedTick()))
            .setComponentVersion(version)
            .build();
    requireProof(read, proof);
    return proof;
  }

  public static void requireProof(LookRead read, LookProof proof) {
    if (!proof.getUnknownFields().asMap().isEmpty()
        || !CommandTransitions.provesFloor(read.getFloor(), read.getWork(), proof)) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
  }
}
