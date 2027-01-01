package net.firedevops.firemud.entitymanagement.items;

import com.google.protobuf.Empty;
import com.google.protobuf.InvalidProtocolBufferException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.command.BatchTransitions;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchResponse;
import net.firedevops.firemud.entitymanagement.v1.ItemAnswer;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Entity serializes apply and takeover on one row. Only settlement can create it. */
public final class RegionItemRepository {
  private static final Empty EMPTY = Empty.getDefaultInstance();
  private static final String KEY = " WHERE tenant_id=? AND game_instance_id=? AND region_id=?";
  private final DSLContext dsl;
  private final TransactionTemplate read;
  private final TransactionTemplate write;
  private final ItemStore store;
  private final ItemStore reads;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected DSLContext is a shared service dependency")
  public RegionItemRepository(
      DSLContext dsl, PlatformTransactionManager transactions, int carryLimit, int groundLimit) {
    this.dsl = dsl;
    store = new ItemStore(dsl, carryLimit, groundLimit);
    reads = new ItemStore(ItemReads.timed(dsl), carryLimit, groundLimit);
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

  ReadItemFactsResponse facts(ReadItemFactsRequest request) {
    return run(read, () -> reads.facts(request));
  }

  ApplyItemBatchResponse apply(ItemBatch batch) {
    if (!ItemBatchContract.valid(batch)) {
      return ApplyItemBatchResponse.newBuilder().setDigestConflict(EMPTY).build();
    }
    return run(
        write,
        () -> {
          var region = batch.getTurn().getOwner().getRegion();
          var row = lock(region);
          var stored = row.flatMap(r -> r.answers(batch.getBatchId()));
          var result = ApplyItemBatchResponse.newBuilder();
          return switch (BatchTransitions.apply(
              row.map(Region::owner), row.map(Region::tick).orElse(-1L), batch, stored)) {
            case RETURN_STORED -> result.setStored(stored.orElseThrow()).build();
            case NOT_OWNER -> result.setNotOwner(EMPTY).build();
            case STALE_TICK -> result.setStaleTick(EMPTY).build();
            case CONFLICT -> result.setDigestConflict(EMPTY).build();
            case CHECK_AND_APPLY -> {
              var answers = store.apply(batch);
              requireMatch(batch, answers);
              requireOne(
                  dsl.execute(
                      "UPDATE entity_item_region SET last_batch_tick=?, latest_batch_id=?,"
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

  RegionItemsServiceSettleRegionResponse settle(RegionItemsServiceSettleRegionRequest request) {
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
                    INSERT INTO entity_item_region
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

  private RegionItemsServiceSettleRegionResponse install(
      Optional<Region> prior, RegionItemsServiceSettleRegionRequest request) {
    var next = request.getInstalling();
    var batch = request.getOpenBatch();
    var stored = prior.flatMap(r -> r.answers(batch.getBatchId()));
    var action = BatchTransitions.settle(prior.map(Region::installation), request, stored);
    long tick =
        BatchTransitions.installedLastTick(
            prior.map(Region::owner), next, prior.map(Region::tick).orElse(-1L));
    Optional<ItemBatchAnswers> settled;
    switch (action) {
      case CONFLICT -> {
        return conflict();
      }
      case STALE -> {
        return RegionItemsServiceSettleRegionResponse.newBuilder().setStaleOwner(EMPTY).build();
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
    var id = settled.map(a -> UUID.fromString(a.getBatchId())).orElse(null);
    var bytes = settled.map(ItemBatchAnswers::toByteArray).orElse(null);
    requireOne(
        dsl.execute(
            """
            UPDATE entity_item_region SET region_epoch=?, executor_fence=?, owner_count=?,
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
    if (count != 1) throw new IllegalStateException("Lost locked Entity region");
  }

  private static void requireMatch(ItemBatch batch, ItemBatchAnswers answers) {
    if (!ItemBatchContract.answersMatch(batch, answers)) {
      throw new IllegalStateException("Incomplete Entity item answers");
    }
  }

  private static RegionItemsServiceSettleRegionResponse conflict() {
    return RegionItemsServiceSettleRegionResponse.newBuilder().setConflictingRequest(EMPTY).build();
  }

  private static RegionItemsServiceSettleRegionResponse result(Optional<ItemBatchAnswers> answers) {
    var response = RegionItemsServiceSettleRegionResponse.newBuilder();
    return answers.isPresent()
        ? response.setSettled(answers.get()).build()
        : response.setInstalledWithoutItems(EMPTY).build();
  }

  private static ItemBatchAnswers never(ItemBatch batch) {
    var answers =
        ItemBatchAnswers.newBuilder().setBatchId(batch.getBatchId()).setDigest(batch.getDigest());
    for (var member : batch.getMembersList()) {
      answers.addAnswers(
          ItemAnswer.newBuilder()
              .setOrdinal(member.getOrdinal())
              .setEffectId(member.getEffectId())
              .setCommandId(member.getMove().getCommandId())
              .setNever(EMPTY));
    }
    return answers.build();
  }

  private Optional<Region> lock(CommandRegion region) {
    return dsl.fetchOptional(
            "SELECT * FROM entity_item_region" + KEY + " FOR UPDATE",
            UUID.fromString(region.getTenantId()),
            UUID.fromString(region.getGameInstanceId()),
            UUID.fromString(region.getRegionId()))
        .map(row -> new Region(region, row));
  }

  private static final class Region {
    private final RegionOwner owner;
    private final long tick;
    private final BatchTransitions.EntityAnswers slots;

    Region(CommandRegion region, Record row) {
      owner =
          RegionOwner.newBuilder()
              .setRegion(region)
              .setRegionEpoch(row.get("region_epoch", Long.class))
              .setExecutorFence(row.get("executor_fence", String.class))
              .setOwnerCount(row.get("owner_count", Long.class))
              .build();
      tick = row.get("last_batch_tick", Long.class);
      slots = new BatchTransitions.EntityAnswers(decode(row, "latest"), decode(row, "settled"));
    }

    RegionOwner owner() {
      return owner;
    }

    long tick() {
      return tick;
    }

    Optional<ItemBatchAnswers> answers(String id) {
      return slots.find(id);
    }

    RegionItemsServiceSettleRegionRequest installation() {
      var request = RegionItemsServiceSettleRegionRequest.newBuilder().setInstalling(owner);
      slots
          .settled()
          .ifPresentOrElse(
              a ->
                  request.setOpenBatch(
                      ItemBatch.newBuilder().setBatchId(a.getBatchId()).setDigest(a.getDigest())),
              () -> request.setNothingForEntity(EMPTY));
      return request.build();
    }

    private static Optional<ItemBatchAnswers> decode(Record row, String slot) {
      byte[] bytes = row.get(slot + "_answers", byte[].class);
      if (bytes == null) return Optional.empty();
      try {
        var answer = ItemBatchAnswers.parseFrom(bytes);
        if (!row.get(slot + "_batch_id", UUID.class).toString().equals(answer.getBatchId())) {
          throw new IllegalStateException("Mismatched Entity answer slot");
        }
        return Optional.of(answer);
      } catch (InvalidProtocolBufferException invalid) {
        throw new IllegalStateException("Unreadable Entity answer slot", invalid);
      }
    }
  }
}
