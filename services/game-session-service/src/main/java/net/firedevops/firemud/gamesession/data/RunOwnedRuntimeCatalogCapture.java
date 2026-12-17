package net.firedevops.firemud.gamesession.data;

import com.google.protobuf.ByteString;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalog;
import net.firedevops.firemud.common.world.WorldRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.gamesession.client.AutomationRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.EntityRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.SocialRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.client.WorldRuntimeFamilyCatalogClient;
import net.firedevops.firemud.gamesession.repository.GameSessionRuntimeFamilyCatalogRepository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Owner-local source capture for a trusted run-owned fixture installer. Each snapshot states what
 * its owner reported at capture. Installation identity, currentness, replacement and cleanup
 * qualification, and launch authority remain at their respective owners.
 */
public final class RunOwnedRuntimeCatalogCapture {
  private static final String NAMESPACE = "dev";

  private final WorldRuntimeFamilyCatalogClient world;
  private final EntityRuntimeFamilyCatalogClient entity;
  private final AutomationRuntimeFamilyCatalogClient automation;
  private final SocialRuntimeFamilyCatalogClient social;
  private final GameSessionRuntimeFamilyCatalogRepository gameSession;

  public RunOwnedRuntimeCatalogCapture(
      WorldRuntimeFamilyCatalogClient world,
      EntityRuntimeFamilyCatalogClient entity,
      AutomationRuntimeFamilyCatalogClient automation,
      SocialRuntimeFamilyCatalogClient social,
      GameSessionRuntimeFamilyCatalogRepository gameSession) {
    this.world = Objects.requireNonNull(world, "world");
    this.entity = Objects.requireNonNull(entity, "entity");
    this.automation = Objects.requireNonNull(automation, "automation");
    this.social = Objects.requireNonNull(social, "social");
    this.gameSession = Objects.requireNonNull(gameSession, "gameSession");
  }

  /**
   * Captures the complete series using the caller's durable request identity. If any source
   * refuses, the caller gets no series and must retry the same identity to recover exact evidence
   * already retained by an owner.
   */
  public Capture capture(UUID readRequestId) {
    if (readRequestId == null
        || (readRequestId.getMostSignificantBits() == 0
            && readRequestId.getLeastSignificantBits() == 0)) {
      throw new IllegalArgumentException("A durable non-nil catalog read request ID is required");
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Runtime catalog capture requires no ambient transaction");
    }

    var worldRequest = new WorldRuntimeFamilyCatalog.Request(readRequestId, NAMESPACE);
    var worldEvidence =
        requireExactEvidence(
            readAfterPossibleCommit(() -> world.read(worldRequest)),
            worldRequest,
            WorldRuntimeFamilyCatalog.Evidence::request);
    var worldSource =
        new SourceSnapshot<>(
            worldEvidence,
            ByteString.copyFrom(WorldRuntimeFamilyCatalogCodec.evidenceBytes(worldEvidence)),
            worldEvidence.catalog().catalogEpoch(),
            worldEvidence.catalog().digest());

    var entityRequest = new EntityRuntimeFamilyCatalog.Request(readRequestId, NAMESPACE);
    var entityEvidence =
        requireExactEvidence(
            readAfterPossibleCommit(() -> entity.read(entityRequest)),
            entityRequest,
            EntityRuntimeFamilyCatalog.Evidence::request);
    var entitySource =
        new SourceSnapshot<>(
            entityEvidence,
            ByteString.copyFrom(EntityRuntimeFamilyCatalogCodec.evidenceBytes(entityEvidence)),
            entityEvidence.catalog().catalogEpoch(),
            entityEvidence.catalog().digest());

    var automationRequest = new AutomationRuntimeFamilyCatalog.Request(readRequestId, NAMESPACE);
    var automationEvidence =
        requireExactEvidence(
            readAfterPossibleCommit(() -> automation.read(automationRequest)),
            automationRequest,
            AutomationRuntimeFamilyCatalog.Evidence::request);
    var automationSource =
        new SourceSnapshot<>(
            automationEvidence,
            ByteString.copyFrom(
                AutomationRuntimeFamilyCatalogCodec.evidenceBytes(automationEvidence)),
            automationEvidence.catalog().catalogEpoch(),
            automationEvidence.catalog().digest());

    var socialRequest = new SocialRuntimeFamilyCatalog.Request(readRequestId, NAMESPACE);
    var socialEvidence =
        requireExactEvidence(
            readAfterPossibleCommit(() -> social.read(socialRequest)),
            socialRequest,
            SocialRuntimeFamilyCatalog.Evidence::request);
    var socialSource =
        new SourceSnapshot<>(
            socialEvidence,
            ByteString.copyFrom(SocialRuntimeFamilyCatalogCodec.evidenceBytes(socialEvidence)),
            socialEvidence.catalog().catalogEpoch(),
            socialEvidence.catalog().digest());

    var gameSessionRequest = new GameSessionRuntimeFamilyCatalog.Request(readRequestId, NAMESPACE);
    var gameSessionEvidence =
        requireExactEvidence(
            gameSession.capture(gameSessionRequest),
            gameSessionRequest,
            GameSessionRuntimeFamilyCatalog.Evidence::request);
    var gameSessionSource =
        new SourceSnapshot<>(
            gameSessionEvidence,
            ByteString.copyFrom(
                GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(gameSessionEvidence)),
            gameSessionEvidence.catalog().catalogEpoch(),
            gameSessionEvidence.catalog().digest());

    return new Capture(
        worldSource, entitySource, automationSource, socialSource, gameSessionSource);
  }

  private static <E> E readAfterPossibleCommit(Supplier<E> read) {
    boolean deadlineRetried = false;
    long startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    for (; ; ) {
      try {
        return read.get();
      } catch (StatusRuntimeException failure) {
        // An owner can commit just before a deadline. Retry that exact request once.
        if (failure.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED && !deadlineRetried) {
          deadlineRetried = true;
          continue;
        }
        if (failure.getStatus().getCode() != Status.Code.UNAVAILABLE
            || startupDeadline - System.nanoTime() <= 0) {
          throw failure;
        }
        // Marker publication can precede the listener. Do not change the bound identity,
        // and never retry authorization, provenance, or catalog validation refusals.
        try {
          TimeUnit.MILLISECONDS.sleep(250);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw Status.CANCELLED
              .withDescription("Fixture catalog capture interrupted")
              .asRuntimeException();
        }
      }
    }
  }

  private static <E, R> E requireExactEvidence(E evidence, R expected, Function<E, R> request) {
    if (evidence == null || !expected.equals(request.apply(evidence))) {
      throw new IllegalStateException(
          "Missing or mismatched runtime catalog evidence for " + expected);
    }
    return evidence;
  }

  public record Capture(
      SourceSnapshot<WorldRuntimeFamilyCatalog.Evidence> world,
      SourceSnapshot<EntityRuntimeFamilyCatalog.Evidence> entity,
      SourceSnapshot<AutomationRuntimeFamilyCatalog.Evidence> automation,
      SourceSnapshot<SocialRuntimeFamilyCatalog.Evidence> social,
      SourceSnapshot<GameSessionRuntimeFamilyCatalog.Evidence> gameSession) {}

  /**
   * The digest binds the catalog payload. The frame additionally binds the request and snapshot.
   */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification =
          "The frame is stored in an immutable protobuf ByteString created by copyFrom.")
  public record SourceSnapshot<E>(
      E evidence, ByteString exactFrame, long catalogEpoch, String catalogDigest) {}
}
