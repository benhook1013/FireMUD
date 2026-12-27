package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.Empty;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.BatchTransitions;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatch;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** World serializes apply and takeover on one row. Only settlement can create it. */
final class RegionMoveRepository {
  private static final Empty EMPTY = Empty.getDefaultInstance();
  private static final String KEY = " WHERE tenant_id=? AND game_instance_id=? AND region_id=?";
  private final DSLContext dsl;
  private final WorldFirstWalkConsumerGuard registration;
  private final TransactionTemplate read;
  private final TransactionTemplate write;
  private final RegionMoveLocations locations;

  RegionMoveRepository(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldFirstWalkConsumerGuard registration) {
    this.dsl = dsl;
    this.registration = registration;
    locations = new RegionMoveLocations(dsl);
    read = new TransactionTemplate(transactions);
    read.setReadOnly(true);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    write = new TransactionTemplate(transactions);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private <T> T run(TransactionTemplate transaction, Supplier<T> work) {
    return Objects.requireNonNull(
        transaction.execute(status -> {
          dsl.execute("SET LOCAL lock_timeout = '50ms'");
          return work.get();
        }));
  }

  ReadMoveRoutesResponse routes(ReadMoveRoutesRequest request) {
    RegionMoveLocations.validate(request);
    return run(
        read,
        () -> {
          registration.boundIdentityInOwnerSnapshot(
              UUID.fromString(request.getTurn().getOwner().getRegion().getGameInstanceId()));
          return locations.routes(request);
        });
  }

  ApplyMoveBatchResponse apply(MoveBatch batch) {
    if (!MoveBatchContract.valid(batch)) {
      return ApplyMoveBatchResponse.newBuilder().setDigestConflict(EMPTY).build();
    }
    return run(
        write,
        () -> {
          var region = batch.getTurn().getOwner().getRegion();
          var row = lock(region);
          var stored = row.flatMap(r -> r.answers(batch.getBatchId()));
          var result = ApplyMoveBatchResponse.newBuilder();
          return switch (BatchTransitions.apply(
              row.map(Region::owner), row.map(Region::tick).orElse(-1L), batch, stored)) {
            case RETURN_STORED -> result.setStored(stored.orElseThrow()).build();
            case NOT_OWNER -> result.setNotOwner(EMPTY).build();
            case STALE_TICK -> result.setStaleTick(EMPTY).build();
            case CONFLICT -> result.setDigestConflict(EMPTY).build();
            case CHECK_AND_APPLY -> {
              registration.requireCurrentForWrite(UUID.fromString(region.getGameInstanceId()));
              var answers = locations.move(batch);
              requireMatch(batch, answers);
              requireOne(
                  dsl.execute(
                      "UPDATE world_move_region SET last_batch_tick=?, latest_batch_id=?,"
                          + " latest_answers=?"
                          + KEY,
                      batch.getTurn().getTickId(),
                      UUID.fromString(batch.getBatchId()),
                      answers.toByteArray(),
                      UUID.fromString(region.getTenantId()),
                      UUID.fromString(region.getGameInstanceId()),
                      UUID.fromString(region.getRegionId())));
              yield result.setStored(answers).build();
            }
          };
        });
  }

  SettleRegionResponse settle(SettleRegionRequest request) {
    var next = request.getInstalling();
    if (!MoveBatchContract.validOwner(next)
        || next.getExecutorFence().indexOf(0) >= 0
        || !request.getUnknownFields().asMap().isEmpty()) {
      return conflict();
    }
    return run(
        write,
        () -> {
          var region = next.getRegion();
          var prior = lock(region);
          // A missing row cannot be locked. Claim its unique key first. A concurrent installer
          // wins the insert or waits for us, then re-reads our committed decision under lock.
          if (prior.isEmpty()) {
            if (BatchTransitions.settle(Optional.empty(), request, Optional.empty())
                == BatchTransitions.Settle.CONFLICT) {
              return conflict();
            }
            if (dsl.execute(
                    """
                    INSERT INTO world_move_region
                      (tenant_id, game_instance_id, region_id, region_epoch, executor_fence, owner_count)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """,
                    UUID.fromString(region.getTenantId()),
                    UUID.fromString(region.getGameInstanceId()),
                    UUID.fromString(region.getRegionId()),
                    next.getRegionEpoch(),
                    next.getExecutorFence(),
                    next.getOwnerCount())
                == 0) {
              prior = Optional.of(lock(region).orElseThrow());
            }
          }
          return install(prior, request);
        });
  }

  private SettleRegionResponse install(Optional<Region> prior, SettleRegionRequest request) {
    var next = request.getInstalling();
    var batch = request.getOpenBatch();
    var stored = prior.flatMap(r -> r.answers(batch.getBatchId()));
    var action = BatchTransitions.settle(prior.map(Region::installation), request, stored);
    long tick =
        BatchTransitions.installedLastTick(
            prior.map(Region::owner), next, prior.map(Region::tick).orElse(-1L));
    Optional<MoveBatchAnswers> settled;
    switch (action) {
      case CONFLICT -> {
        return conflict();
      }
      case STALE -> {
        return SettleRegionResponse.newBuilder().setStaleOwner(EMPTY).build();
      }
      case REPLAY -> {
        return result(stored);
      }
      case INSTALL_EMPTY -> settled = Optional.empty();
      case KEEP_ANSWERS, RECORD_NEVER -> {
        long openTick = batch.getTurn().getTickId();
        // A displaced answer cannot belong to the open batch. Never manufacture a
        // NEVER for old work, or move the latest slot back to a previous settlement.
        if (openTick < tick || (openTick == tick && stored.isEmpty())) return conflict();
        settled = Optional.of(stored.orElseGet(() -> never(batch)));
        requireMatch(batch, settled.orElseThrow());
        tick = openTick;
      }
      default -> throw new IllegalStateException("Unknown settlement");
    }
    var region = next.getRegion();
    registration.requireCurrentForWrite(UUID.fromString(region.getGameInstanceId()));
    var id = settled.map(a -> UUID.fromString(a.getBatchId())).orElse(null);
    var bytes = settled.map(MoveBatchAnswers::toByteArray).orElse(null);
    requireOne(
        dsl.execute(
            """
            UPDATE world_move_region SET region_epoch=?, executor_fence=?, owner_count=?,
                last_batch_tick=?, settled_batch_id=?, settled_answers=?,
                latest_batch_id=coalesce(?,latest_batch_id), latest_answers=coalesce(?,latest_answers)
            """
                + KEY,
            next.getRegionEpoch(),
            next.getExecutorFence(),
            next.getOwnerCount(),
            tick,
            id,
            bytes,
            id,
            bytes,
            UUID.fromString(region.getTenantId()),
            UUID.fromString(region.getGameInstanceId()),
            UUID.fromString(region.getRegionId())));
    return result(settled);
  }

  private static void requireOne(int count) {
    if (count != 1) throw new IllegalStateException("Lost locked World region");
  }

  private static void requireMatch(MoveBatch batch, MoveBatchAnswers answers) {
    if (!MoveBatchContract.answersMatch(batch, answers)) {
      throw new IllegalStateException("Incomplete World move answers");
    }
  }

  private static SettleRegionResponse conflict() {
    return SettleRegionResponse.newBuilder().setConflictingRequest(EMPTY).build();
  }

  private static SettleRegionResponse result(Optional<MoveBatchAnswers> answers) {
    var response = SettleRegionResponse.newBuilder();
    return answers.isPresent()
        ? response.setSettled(answers.get()).build()
        : response.setInstalledWithoutMoves(EMPTY).build();
  }

  private static MoveBatchAnswers never(MoveBatch batch) {
    var answers =
        MoveBatchAnswers.newBuilder().setBatchId(batch.getBatchId()).setDigest(batch.getDigest());
    for (var member : batch.getMembersList()) {
      answers.addAnswers(
          MoveAnswer.newBuilder()
              .setOrdinal(member.getOrdinal())
              .setEffectId(member.getEffectId())
              .setCommandId(member.getMove().getCommandId())
              .setNever(EMPTY));
    }
    return answers.build();
  }

  private Optional<Region> lock(CommandRegion region) {
    return dsl.fetchOptional(
            "SELECT * FROM world_move_region" + KEY + " FOR UPDATE",
            UUID.fromString(region.getTenantId()),
            UUID.fromString(region.getGameInstanceId()),
            UUID.fromString(region.getRegionId()))
        .map(row -> new Region(region, row));
  }

  private static final class Region {
    private final RegionOwner owner;
    private final long tick;
    private final BatchTransitions.WorldAnswers slots;

    Region(CommandRegion region, Record row) {
      owner =
          RegionOwner.newBuilder()
              .setRegion(region)
              .setRegionEpoch(row.get("region_epoch", Long.class))
              .setExecutorFence(row.get("executor_fence", String.class))
              .setOwnerCount(row.get("owner_count", Long.class))
              .build();
      tick = row.get("last_batch_tick", Long.class);
      slots = new BatchTransitions.WorldAnswers(decode(row, "latest"), decode(row, "settled"));
    }

    RegionOwner owner() {
      return owner;
    }

    long tick() {
      return tick;
    }

    Optional<MoveBatchAnswers> answers(String id) {
      return slots.find(id);
    }

    SettleRegionRequest installation() {
      var request = SettleRegionRequest.newBuilder().setInstalling(owner);
      slots
          .settled()
          .ifPresentOrElse(
              a ->
                  request.setOpenBatch(
                      MoveBatch.newBuilder().setBatchId(a.getBatchId()).setDigest(a.getDigest())),
              () -> request.setNothingForWorld(EMPTY));
      return request.build();
    }

    private static Optional<MoveBatchAnswers> decode(Record row, String slot) {
      byte[] bytes = row.get(slot + "_answers", byte[].class);
      if (bytes == null) return Optional.empty();
      try {
        var answer = MoveBatchAnswers.parseFrom(bytes);
        if (!row.get(slot + "_batch_id", UUID.class).toString().equals(answer.getBatchId())) {
          throw new IllegalStateException("Mismatched World answer slot");
        }
        return Optional.of(answer);
      } catch (InvalidProtocolBufferException invalid) {
        throw new IllegalStateException("Unreadable World answer slot", invalid);
      }
    }
  }
}
