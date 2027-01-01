package net.firedevops.firemud.gamesession.repository;

import io.grpc.Context;
import io.grpc.Deadline;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionBindingBridgeRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Manually composed region lease using the exact full-scope key, registered Lua, and readback. */
final class CanonicalGameplayRegionLeaseRedisOwner {
  private static final String PRINCIPAL = "gamesession_coord_app";
  private static final String SCHEMA = "gs_region_lease/v1";
  private static final String READ_TTL_SCHEMA = "gs_region_lease_read_ttl/v1";
  private static final String DEADLINE_SCHEMA = "gs_region_lease/v2";
  private static final String BOUNDED_ACQUIRE_SCHEMA = "gs_region_lease_acquire_bounded/v1";
  private static final long MAX_EXACT_REDIS_MILLIS = 9_007_199_254_740_991L;
  private static final int MAX_SCRIPT_BYTES = 16 * 1024;
  private static final long COMMAND_TIMEOUT_MILLIS = 5_000L;
  private static final List<String> LEASE_ARGUMENTS =
      List.of("schema", "token", "expectedRegionEpoch", "leaseTtlMs", "absoluteDeadlineMillis");
  private static final List<String> BOUNDED_ACQUIRE_ARGUMENTS =
      List.of(
          "schema",
          "token",
          "expectedRegionEpoch",
          "absoluteExpiryMillis",
          "absoluteDeadlineMillis");
  private static final List<String> READ_ARGUMENTS =
      List.of("schema", "token", "expectedRegionEpoch");
  private static final List<RedisScriptDescriptor.KeySpec> EXPECTED_KEYS =
      List.of(
          new RedisScriptDescriptor.KeySpec(
              "regionLease",
              "tick-executor-lease:",
              RedisScriptDescriptor.HashTagDeclaration.REQUIRED),
          new RedisScriptDescriptor.KeySpec(
              "regionMeta", "tick:", RedisScriptDescriptor.HashTagDeclaration.REQUIRED));
  private static final String TIMELINE_SCHEMA = "gs_region_timeline_init/v5";
  private static final long TIMELINE_ABSENT = 4L;
  private static final long UNFINISHED_START_REPLACEABLE = 5L;
  // Read-only PROBE/VERIFY outside an installation budget pass the largest exact Lua integer.
  private static final String NO_TIMELINE_DEADLINE = "9007199254740991";
  private static final List<String> TIMELINE_ARGUMENTS =
      List.of(
          "schema",
          "action",
          "token",
          "expectedRegionEpoch",
          "initializationOperationId",
          "preparationDigest",
          "leaseTtlMs",
          "minimumCommittedTickId",
          "replacedOperationId",
          "replacedSourceDigest",
          "absoluteLeaseExpiryMillis",
          "mayCreateFromAbsence",
          "absoluteDeadlineMillis");
  private static final String BRIDGE_SCHEMA = "gs_region_binding_bridge/v3";
  private static final List<String> BRIDGE_ARGUMENTS =
      List.of(
          "schema",
          "action",
          "leaseToken",
          "expectedRegionEpoch",
          "sessionId",
          "bindingGeneration",
          "absoluteDeadlineMillis");
  private static final List<RedisScriptDescriptor.KeySpec> BRIDGE_KEYS =
      List.of(
          new RedisScriptDescriptor.KeySpec(
              "regionLease",
              "tick-executor-lease:",
              RedisScriptDescriptor.HashTagDeclaration.REQUIRED),
          new RedisScriptDescriptor.KeySpec(
              "regionMeta", "tick:", RedisScriptDescriptor.HashTagDeclaration.REQUIRED),
          new RedisScriptDescriptor.KeySpec(
              "regionSessionBinding", "tick:", RedisScriptDescriptor.HashTagDeclaration.REQUIRED),
          new RedisScriptDescriptor.KeySpec(
              "retiredSessionBindings",
              "tick:",
              RedisScriptDescriptor.HashTagDeclaration.REQUIRED));

  private static final String MOVEMENT_SCHEMA = "gs_region_movement_pending/v1";
  private static final List<String> MOVEMENT_ARGUMENTS =
      List.of(
          "schema",
          "action",
          "token",
          "expectedRegionEpoch",
          "currentFence",
          "currentTokenCorrelation",
          "initializationOperationId",
          "preparationDigest",
          "lastCommittedTickId",
          "lastCommittedBatchId",
          "durablePhase",
          "batchId",
          "tickId",
          "originalFence",
          "originalTokenCorrelation",
          "effectId",
          "requestDigest",
          "effectCount",
          "lastCommittedOriginalFence",
          "lastCommittedOriginalTokenCorrelation",
          "lastCommittedEffectId",
          "lastCommittedRequestDigest",
          "lastCommittedEffectCount",
          "absoluteDeadlineMillis");
  private static final List<RedisScriptDescriptor.KeySpec> MOVEMENT_KEYS =
      List.of(
          EXPECTED_KEYS.get(0),
          EXPECTED_KEYS.get(1),
          new RedisScriptDescriptor.KeySpec(
              "regionPendingMovement", "tick:", RedisScriptDescriptor.HashTagDeclaration.REQUIRED));

  private final RedisClient redisClient;
  private final HandoffRedisDialer handoffDialer;
  private final RedisURI coordinationUri;
  private final RedisScriptCatalog catalog;
  private final Clock handoffClock;
  private final OperationDeadline handoffDeadline;
  private final CanonicalGameplayOriginalNewCapacityExecutionBudget installationBudget;
  private final HeldConnection heldConnection;

  CanonicalGameplayRegionLeaseRedisOwner(RedisClient redisClient, RedisScriptCatalog catalog) {
    this(redisClient, null, catalog, null, null, null, null, null);
  }

  CanonicalGameplayRegionLeaseRedisOwner(
      RedisClient redisClient, RedisURI coordinationUri, RedisScriptCatalog catalog) {
    this(redisClient, coordinationUri, catalog, null);
  }

  CanonicalGameplayRegionLeaseRedisOwner(
      RedisClient redisClient,
      RedisURI coordinationUri,
      RedisScriptCatalog catalog,
      HandoffRedisDialer handoffDialer) {
    this(
        redisClient,
        Objects.requireNonNull(coordinationUri),
        catalog,
        null,
        null,
        null,
        handoffDialer,
        null);
  }

  private CanonicalGameplayRegionLeaseRedisOwner(
      RedisClient redisClient,
      RedisURI coordinationUri,
      RedisScriptCatalog catalog,
      Clock handoffClock,
      OperationDeadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget installationBudget,
      HandoffRedisDialer handoffDialer,
      HeldConnection heldConnection) {
    this.heldConnection = heldConnection;
    this.handoffDialer = handoffDialer;
    this.installationBudget = installationBudget;
    this.redisClient = Objects.requireNonNull(redisClient, "Configured Coordination Redis client");
    this.coordinationUri = coordinationUri;
    this.catalog = Objects.requireNonNull(catalog, "Installed region lease script catalog");
    this.handoffClock = handoffClock;
    this.handoffDeadline = deadline;
  }

  boolean requiresHeldTransport() {
    return handoffDialer != null;
  }

  CanonicalGameplayRegionLeaseRedisOwner forHandoffDeadline(Clock clock, long deadline) {
    return forHandoffDeadline(clock, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayRegionLeaseRedisOwner forHandoffDeadline(
      Clock clock, long deadline, Deadline monotonicDeadline) {
    return forHandoffDeadline(
        clock, OperationDeadline.start(clock, deadline).withLimit(monotonicDeadline));
  }

  CanonicalGameplayRegionLeaseRedisOwner forHandoffDeadline(
      Clock clock, OperationDeadline deadline) {
    return new CanonicalGameplayRegionLeaseRedisOwner(
        redisClient,
        Objects.requireNonNull(coordinationUri, "Configured Coordination Redis URI"),
        catalog,
        Objects.requireNonNull(clock),
        Objects.requireNonNull(deadline),
        null,
        handoffDialer,
        null);
  }

  /** Borrow the composed installation's admission and frozen deadline; never reserve again. */
  CanonicalGameplayRegionLeaseRedisOwner forInstallation(
      Clock clock, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    if (coordinationUri == null) return this;
    OperationDeadline deadline = budget.deadline();
    if (handoffDeadline != null) deadline = deadline.withLimit(handoffDeadline);
    return new CanonicalGameplayRegionLeaseRedisOwner(
        redisClient, coordinationUri, catalog, clock, deadline, budget, handoffDialer, null);
  }

  /**
   * Runs one check's commands in order on a single connection, opened by its first command and
   * closed before the result is returned. Each command still verifies its principal and script. A
   * lost connection fails the check, because the client never reconnects.
   */
  <T> T onOneConnection(
      Clock clock,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Function<CanonicalGameplayRegionLeaseRedisOwner, T> check) {
    var scoped = forInstallation(clock, budget);
    if (scoped.installationBudget == null) return check.apply(scoped);
    var held = new HeldConnection();
    RuntimeException primary = null;
    try {
      return check.apply(
          new CanonicalGameplayRegionLeaseRedisOwner(
              redisClient,
              coordinationUri,
              catalog,
              clock,
              scoped.handoffDeadline,
              budget,
              handoffDialer,
              held));
    } catch (RuntimeException failure) {
      primary = failure;
      throw failure;
    } finally {
      if (held.connection != null) scoped.closeAfter(held.connection, budget, primary);
    }
  }

  CanonicalGameplayRegionLeaseRedisOwner forInstallation(Clock clock) {
    if (coordinationUri == null || Context.current().isCancelled()) throw unavailable();
    var deadline =
        OperationDeadline.start(clock, Long.MAX_VALUE)
            .withLimit(Deadline.after(COMMAND_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
    if (handoffDeadline != null) deadline = deadline.withLimit(handoffDeadline);
    if (deadline.isExpired()) throw unavailable();
    return forHandoffDeadline(clock, deadline);
  }

  private <T> T withinHandoff(
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        handoffClock, handoffDeadline, operation, null);
  }

  LeaseGrant acquire(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long regionEpoch,
      Duration leaseTtl,
      RuntimeIdentity identity) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(source, "source");
    requirePositive(regionEpoch, "regionEpoch");
    long ttlMillis = ttlMillis(leaseTtl);
    String ownerService = requireOwnerService(identity);
    String ownerInstance = requireOwnerInstance(identity);
    String token = UUID.randomUUID().toString();
    LeaseGrant grant = new LeaseGrant(source, regionEpoch, token, ownerService, ownerInstance);
    long outcome =
        handoffClock == null
            ? execute(
                CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_ID,
                CanonicalGameplayRegionLeaseRedisScriptContribution.ACQUIRE_PATH,
                LEASE_ARGUMENTS,
                grant,
                ttlMillis,
                true)
            : executeBoundedAcquire(grant, ttlMillis);
    if (outcome == 0L) throw unavailable();
    if (outcome != 1L && outcome != 2L) {
      throw unavailable(new IllegalStateException("Region lease acquire outcome was " + outcome));
    }
    return grant;
  }

  TimelineAbsenceProof requireTimelineAbsent(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(incarnation, "incarnation");
    if (!CanonicalGameplayRegionIncarnationSource.RegionScope.from(source)
        .equals(incarnation.scope())) {
      throw unavailable();
    }
    requireStartable(source, incarnation, null);
    return new TimelineAbsenceProof(source, incarnation, null, StartLineage.NONE);
  }

  /**
   * Proves that a new start may take the place of an unfinished one: no lease is left, and Redis
   * holds either nothing or the untouched baseline of a start in this lineage. Nothing is no proof
   * once PostgreSQL has recorded that a baseline was there.
   */
  TimelineAbsenceProof requireReplaceableStart(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      StartLineage lineage) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(incarnation, "incarnation");
    if (lineage.starts().isEmpty()
        || !CanonicalGameplayRegionIncarnationSource.RegionScope.from(source)
            .equals(incarnation.scope())) {
      throw unavailable();
    }
    var found = lineage.requireKnown(readStart(source));
    requireStartable(source, incarnation, found);
    return new TimelineAbsenceProof(source, incarnation, found, lineage);
  }

  private void requireStartable(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      @Nullable Start replaced) {
    long outcome =
        executeTimeline(
            source,
            1L,
            UUID.randomUUID().toString(),
            "PROBE",
            UUID.randomUUID(),
            incarnation.digest(),
            1L,
            -1L,
            replaced);
    if (outcome != (replaced == null ? TIMELINE_ABSENT : UNFINISHED_START_REPLACEABLE)) {
      throw unavailable();
    }
  }

  private @Nullable Start readStart(CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    if (installationBudget != null) return readStart(source, installationBudget);
    if (handoffClock != null) return withinHandoff(budget -> readStart(source, budget));
    return readStart(source, null);
  }

  private @Nullable Start readStart(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      @Nullable CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var connection = openConnection(budget);
    RuntimeException primary = null;
    try {
      var commands = connection.connection().async();
      requirePrincipal(await(commands::aclWhoami, budget));
      return readStart(
          commands,
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId())),
          budget);
    } catch (RuntimeException failure) {
      primary = unavailable(failure);
      throw primary;
    } finally {
      closeAfter(connection, budget, primary);
    }
  }

  /** Which start wrote the baseline. The script checks it again with everything else. */
  private static @Nullable Start readStart(
      RedisAsyncCommands<byte[], byte[]> commands,
      byte[] metaKey,
      @Nullable CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    byte[] operation =
        await(() -> commands.hget(metaKey, ascii("first_timeline_operation_id")), budget);
    byte[] digest =
        await(() -> commands.hget(metaKey, ascii("first_timeline_source_digest")), budget);
    if (operation == null && digest == null) return null;
    if (operation == null || digest == null) throw unavailable();
    return new Start(
        UUID.fromString(new String(operation, StandardCharsets.US_ASCII)),
        new String(digest, StandardCharsets.US_ASCII));
  }

  PreparedTimelineInitialization prepareTimelineInitialization(
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      Duration leaseTtl,
      RuntimeIdentity identity) {
    return prepareTimelineInitialization(preparation, StartLineage.NONE, leaseTtl, identity);
  }

  /** The lineage names the earlier unfinished starts whose baseline this one may replace. */
  PreparedTimelineInitialization prepareTimelineInitialization(
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      StartLineage lineage,
      Duration leaseTtl,
      RuntimeIdentity identity) {
    if (installationBudget != null) {
      var session =
          prepareTimelineInitialization(
              preparation, lineage, leaseTtl, identity, installationBudget);
      // The connection stays in use until the close starts; see closeBoundedConnection.
      installationBudget.retainUntilAsyncClose(session.disposal, false);
      return session;
    }
    if (handoffClock == null) {
      return forInstallation(Clock.systemUTC())
          .prepareTimelineInitialization(preparation, lineage, leaseTtl, identity);
    }
    requireNoAmbientTransaction();
    Object handoffLock = new Object();
    AtomicReference<PreparedTimelineInitialization> prepared = new AtomicReference<>();
    boolean[] callerAbandoned = {false};
    try {
      return withinHandoff(budget -> {
        PreparedTimelineInitialization session =
            prepareTimelineInitialization(preparation, lineage, leaseTtl, identity, budget);
        budget.retainUntilAsyncClose(session.disposal, false);
        synchronized (handoffLock) {
          prepared.set(session);
          if (!callerAbandoned[0]) return session;
        }
        session.closeBoundedConnection();
        throw unavailable();
      });
    } catch (RuntimeException failure) {
      synchronized (handoffLock) {
        callerAbandoned[0] = true;
        PreparedTimelineInitialization session = prepared.get();
        if (session != null) session.close();
      }
      throw failure;
    }
  }

  private PreparedTimelineInitialization prepareTimelineInitialization(
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      StartLineage lineage,
      Duration leaseTtl,
      RuntimeIdentity identity,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(preparation, "preparation");
    CanonicalGameplayRegionRuntimeStatusRepository.Source source =
        Objects.requireNonNull(preparation.source(), "timeline source");
    UUID operationId = Objects.requireNonNull(preparation.operationId(), "timeline operation id");
    String sourceDigest =
        Objects.requireNonNull(preparation.sourceDigest(), "timeline source digest");
    if (!sourceDigest.matches("[0-9a-f]{64}")) throw unavailable();
    requirePositive(preparation.regionEpoch(), "regionEpoch");
    long ttlMillis = ttlMillis(leaseTtl);
    String ownerService = requireOwnerService(identity);
    String ownerInstance = requireOwnerInstance(identity);
    LeaseGrant grant =
        new LeaseGrant(
            source,
            preparation.regionEpoch(),
            UUID.randomUUID().toString(),
            ownerService,
            ownerInstance);
    RedisScriptDescriptor descriptor = timelineDescriptor();
    byte[] script = scriptSource(descriptor);
    byte[][] keys =
        new byte[][] {
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  source.tenantId(), source.gameInstanceId(), source.regionId())),
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId()))
        };
    byte[][] arguments =
        new byte[][] {
          ascii(TIMELINE_SCHEMA),
          ascii("INITIALIZE"),
          ascii(grant.token),
          ascii(Long.toString(preparation.regionEpoch())),
          ascii(operationId.toString()),
          ascii(sourceDigest),
          ascii(Long.toString(ttlMillis)),
          ascii("-1"),
          ascii(""),
          ascii(""),
          null,
          ascii("0"),
          null
        };

    OwnedConnection connection = null;
    try {
      connection = openConnection(budget);
      requireStableConnection(connection.connection());
      RedisAsyncCommands<byte[], byte[]> commands = connection.connection().async();
      requirePrincipal(await(commands::aclWhoami, budget));
      String loadedSha = await(() -> commands.scriptLoad(script), budget);
      if (!digest("SHA-1", script).equals(loadedSha)) throw unavailable();
      var found = readStart(commands, keys[1], budget);
      var own = new Start(operationId, sourceDigest);
      var replaced = own.equals(found) ? null : lineage.requireKnown(found);
      if (replaced != null) {
        arguments[8] = ascii(replaced.operationId().toString());
        arguments[9] = ascii(replaced.sourceDigest());
      }
      long startable = replaced == null ? TIMELINE_ABSENT : UNFINISHED_START_REPLACEABLE;
      // Keep one translated cutoff across the probe, source rechecks, SQL claim and dispatch.
      // The local claim gate uses the earlier frozen command cutoff or lease expiry,
      // less 1 ms for the discarded TIME fraction, measured from the TIME send instant.
      long timeSentNanos = System.nanoTime();
      long[] cutoff = redisCutoff(commands, budget);
      arguments[arguments.length - 1] = ascii(Long.toString(cutoff[0]));
      // Freeze the lease expiry at the same sampled Redis instant as the command cutoff.
      long leaseExpiry = Math.subtractExact(cutoff[0], Math.max(0L, cutoff[1] - ttlMillis));
      arguments[arguments.length - 3] = ascii(Long.toString(leaseExpiry));
      long gateRemainingMillis = Math.min(cutoff[1], ttlMillis);
      long redisCutoffNanos =
          timeSentNanos + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, gateRemainingMillis - 1L));
      byte[][] probe = arguments.clone();
      probe[1] = ascii("PROBE");
      Long result =
          await(() -> commands.evalsha(loadedSha, ScriptOutputType.INTEGER, keys, probe), budget);
      // A PREPARED row may claim creation only after proving that it can start, with permission.
      if (result == null
          || (result != 0L && result != startable)
          || (result != startable
              && preparation.phase()
                  == CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase
                      .PREPARED)) throw unavailable();
      return new PreparedTimelineInitialization(
          connection,
          commands,
          loadedSha,
          keys,
          arguments,
          grant,
          preparation,
          budget,
          redisCutoffNanos);
    } catch (RuntimeException failure) {
      RuntimeException primary = unavailable(failure);
      if (connection != null) closeAfter(connection, budget, primary);
      throw primary;
    }
  }

  /** Recovers the same live first-owner grant; never acquires or replaces a lease. */
  Optional<LeaseGrant> readRetainedInitialGrant(
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      CanonicalGameplayRegionRuntimeStatus status,
      RuntimeIdentity identity) {
    requireNoAmbientTransaction();
    if (status.paused()
        || status.regionEpoch() != 1L
        || preparation.regionEpoch() != 1L
        || !requireOwnerService(identity).equals(status.ownerService())
        || !requireOwnerInstance(identity).equals(status.ownerInstanceId())
        || !Objects.equals(preparation.leaseTokenCorrelation(), status.leaseTokenCorrelation())) {
      throw unavailable();
    }
    if (installationBudget != null) {
      return readRetainedInitialGrant(preparation, status, installationBudget);
    }
    if (handoffClock != null) {
      return withinHandoff(budget -> readRetainedInitialGrant(preparation, status, budget));
    }
    return readRetainedInitialGrant(
        preparation, status, (CanonicalGameplayOriginalNewCapacityExecutionBudget) null);
  }

  private Optional<LeaseGrant> readRetainedInitialGrant(
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      CanonicalGameplayRegionRuntimeStatus status,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    OwnedConnection connection = null;
    byte[] tokenBytes = null;
    RuntimeException primary = null;
    try {
      connection = openConnection(budget);
      var commands = connection.connection().async();
      requirePrincipal(await(commands::aclWhoami, budget));
      var source = preparation.source();
      byte[] key =
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  source.tenantId(), source.gameInstanceId(), source.regionId()));
      tokenBytes = await(() -> commands.get(key), budget);
      Long ttl = await(() -> commands.pttl(key), budget);
      if (ttl == null) throw unavailable();
      // Redis PTTL -2 proves the scoped key is absent. A zero TTL, or expiry between GET
      // and PTTL, proves this retained grant can no longer be recovered. Inconsistent or
      // persistent-key replies remain unavailable rather than authorizing a fresh acquire.
      if (ttl == -2L || ttl == 0L) return Optional.empty();
      if (tokenBytes == null || tokenBytes.length != 36 || ttl < 0L) throw unavailable();
      String token = new String(tokenBytes, StandardCharsets.US_ASCII);
      UUID parsed = UUID.fromString(token);
      if (!parsed.toString().equals(token) || parsed.equals(new UUID(0L, 0L))) throw unavailable();
      var grant =
          new LeaseGrant(
              source, status.regionEpoch(), token, status.ownerService(), status.ownerInstanceId());
      if (!grant.tokenCorrelation().equals(status.leaseTokenCorrelation())) throw unavailable();
      return Optional.of(grant);
    } catch (RuntimeException failure) {
      primary = unavailable(failure);
      throw primary;
    } finally {
      if (tokenBytes != null) Arrays.fill(tokenBytes, (byte) 0);
      if (connection != null) closeAfter(connection, budget, primary);
    }
  }

  void verifyInitializedTimeline(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation) {
    verifyInitializedTimeline(grant, preparation, -1L);
  }

  void verifyInitializedTimeline(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      long minimumCommittedTickId) {
    requireNoAmbientTransaction();
    if (minimumCommittedTickId < -1L
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameRegionSource(
            grant.source, preparation.source())
        || grant.regionEpoch != preparation.regionEpoch()) {
      throw unavailable();
    }
    long outcome =
        executeTimeline(
            grant.source,
            grant.regionEpoch,
            grant.token,
            "VERIFY",
            preparation.operationId(),
            preparation.sourceDigest(),
            1L,
            minimumCommittedTickId,
            null);
    if (outcome != 3L) throw unavailable();
  }

  void requireGrantScope(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long regionEpoch,
      RuntimeIdentity identity) {
    Objects.requireNonNull(grant, "grant");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(identity, "runtimeIdentity");
    if (!CanonicalGameplayRegionRuntimeStatusRepository.sameRegionSource(grant.source, source)
        || grant.regionEpoch != regionEpoch
        || !grant.ownerService.equals(requireOwnerService(identity))
        || !grant.ownerInstanceId.equals(requireOwnerInstance(identity))) {
      throw unavailable();
    }
  }

  void renew(LeaseGrant grant, Duration leaseTtl) {
    requireNoAmbientTransaction();
    if (!grant.beginRenewal()) {
      // PLAY still checks a serving grant during bridge and FINAL. After handoff it can
      // only prove coverage of its existing bounded operation, never extend the grant.
      if (handoffDeadline == null || handoffDeadline.isExpiredIncludingWallCutoff(handoffClock)) {
        throw unavailable();
      }
      long required = Math.ceilDiv(handoffDeadline.remainingNanos(), 1_000_000L);
      long ttl =
          execute(
              CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID,
              CanonicalGameplayRegionLeaseRedisScriptContribution.READ_PATH,
              READ_ARGUMENTS,
              grant,
              0L,
              false,
              READ_TTL_SCHEMA);
      if (ttl <= required + 1 || handoffDeadline.isExpiredIncludingWallCutoff(handoffClock)) {
        throw unavailable();
      }
      return;
    }
    if (handoffClock != null && installationBudget == null) {
      // The caller may leave before its worker. Release the count with the resources,
      // including refusal before the worker starts. This does not prove a server reply.
      CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
          handoffClock,
          handoffDeadline,
          budget -> {
            forInstallation(handoffClock, budget).executeRenewal(grant, leaseTtl);
            return null;
          },
          grant::endRenewal);
      return;
    }
    try {
      executeRenewal(grant, leaseTtl);
    } finally {
      if (installationBudget == null) {
        grant.endRenewal();
      } else {
        // FINAL may still be using the connection, or its close may outlive this call.
        // Each renewal owns one count until the enclosing operation drains.
        installationBudget.afterResourcesDrained(grant::endRenewal);
      }
    }
  }

  private void executeRenewal(LeaseGrant grant, Duration leaseTtl) {
    long outcome =
        execute(
            CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID,
            CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_PATH,
            LEASE_ARGUMENTS,
            Objects.requireNonNull(grant, "grant"),
            ttlMillis(leaseTtl),
            true);
    if (outcome != 1L) throw unavailable();
  }

  /** Only the bounded frozen transfer needs a real extension for its SQL deadline. */
  void renewForTransfer(LeaseGrant grant, Duration leaseTtl) {
    requireNoAmbientTransaction();
    if (handoffDeadline == null || handoffDeadline.isExpiredIncludingWallCutoff(handoffClock))
      throw unavailable();
    if (grant.lender == null) {
      renew(grant, leaseTtl);
      return;
    }
    long ttl =
        Math.max(
            ttlMillis(leaseTtl),
            CanonicalGameplayRegionLeaseOwner.schedulerRead(
                handoffClock, handoffDeadline, () -> grant.lender.transferTtl(grant)));
    if (execute(
            CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID,
            CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_PATH,
            LEASE_ARGUMENTS,
            grant,
            ttl,
            true)
        != 1L) throw unavailable();
  }

  void renew(LeaseGrant grant, Duration leaseTtl, Clock clock, OperationDeadline freshness) {
    withGrantDeadline(clock, freshness).renew(grant, leaseTtl);
  }

  CanonicalGameplayRegionLeaseRedisOwner withGrantDeadline(
      Clock clock, OperationDeadline freshness) {
    if (coordinationUri == null || freshness.isExpired()) throw unavailable();
    var cutoff = handoffDeadline == null ? freshness : freshness.withLimit(handoffDeadline);
    return new CanonicalGameplayRegionLeaseRedisOwner(
        redisClient,
        coordinationUri,
        catalog,
        clock,
        cutoff,
        installationBudget,
        handoffDialer,
        null);
  }

  void requireCurrent(LeaseGrant grant) {
    if (!isCurrent(grant)) throw unavailable();
  }

  /** False only for an actual negative read; transport and script failures still throw. */
  boolean isCurrent(LeaseGrant grant) {
    requireNoAmbientTransaction();
    long outcome =
        execute(
            CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID,
            CanonicalGameplayRegionLeaseRedisScriptContribution.READ_PATH,
            READ_ARGUMENTS,
            Objects.requireNonNull(grant, "grant"),
            0L,
            false);
    if (outcome < 0L) throw unavailable();
    return outcome == 1L;
  }

  /** Redis's own stale-or-expired answer; an unavailable Redis throws. */
  boolean isLost(LeaseGrant grant) {
    requireNoAmbientTransaction();
    long outcome =
        execute(
            CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID,
            CanonicalGameplayRegionLeaseRedisScriptContribution.READ_PATH,
            READ_ARGUMENTS,
            Objects.requireNonNull(grant, "grant"),
            0L,
            false);
    if (outcome != 0L && outcome != 1L) throw unavailable();
    return outcome == 0L;
  }

  /** Returns a conservative expiry only for the exact live grant on a bounded owner. */
  OperationDeadline requireCurrentDeadline(LeaseGrant grant) {
    requireNoAmbientTransaction();
    if (handoffDeadline == null) throw unavailable();
    // The sample precedes the Redis command. Use the earlier monotonic anchor and
    // inset the integer PTTL by one millisecond to allow for Redis rounding.
    Deadline beforeRead = Deadline.after(0, TimeUnit.NANOSECONDS);
    long ttl =
        execute(
            CanonicalGameplayRegionLeaseRedisScriptContribution.READ_ID,
            CanonicalGameplayRegionLeaseRedisScriptContribution.READ_PATH,
            READ_ARGUMENTS,
            Objects.requireNonNull(grant, "grant"),
            0L,
            false,
            READ_TTL_SCHEMA);
    if (ttl <= 1) throw unavailable();
    long remainingMillis = Math.min(ttl - 1, COMMAND_TIMEOUT_MILLIS);
    OperationDeadline expiry =
        handoffDeadline.withLimit(beforeRead.offset(remainingMillis, TimeUnit.MILLISECONDS));
    if (expiry.isExpiredIncludingWallCutoff(handoffClock)) throw unavailable();
    return expiry;
  }

  /**
   * Holds the one ACL-verified connection across the SQL creation-permission claim and its sole
   * timeline EVALSHA. Closing without initialize leaves the timeline untouched.
   */
  static final class PreparedTimelineInitialization implements AutoCloseable {
    private final OwnedConnection connection;
    private final RedisAsyncCommands<byte[], byte[]> commands;
    private final String loadedSha;
    private final byte[][] keys;
    private final byte[][] arguments;
    private final LeaseGrant grant;
    private final CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation;
    private final CanonicalGameplayOriginalNewCapacityExecutionBudget budget;
    private final long redisCutoffNanos;
    private final CompletableFuture<Void> disposal = new CompletableFuture<>();
    private boolean initialized;
    private boolean closed;
    private boolean retainedWorkInFlight;
    private boolean initializationInFlight;
    private CompletableFuture<Void> boundedClose;

    private PreparedTimelineInitialization(
        OwnedConnection connection,
        RedisAsyncCommands<byte[], byte[]> commands,
        String loadedSha,
        byte[][] keys,
        byte[][] arguments,
        LeaseGrant grant,
        CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
        CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
        long redisCutoffNanos) {
      this.redisCutoffNanos = redisCutoffNanos;
      this.connection = connection;
      this.commands = commands;
      this.loadedSha = loadedSha;
      this.keys = keys;
      this.arguments = arguments;
      this.grant = grant;
      this.preparation = preparation;
      this.budget = budget;
    }

    /**
     * Runs a bounded companion read under this prepared operation's retained background permit. The
     * read uses its own worker and does not use or close the prepared Redis connection.
     */
    <T> T runWithinRetainedPermit(
        Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
      return runWithinRetainedPermit(operation, new CompletableFuture<>());
    }

    /**
     * Completes {@code exitObserver} after the companion finishes its work and releases its owned
     * resources. The observer may complete before the thread terminates. The budget tracks its own
     * lifetime, so a caller completing the observer cannot release it.
     */
    <T> T runWithinRetainedPermit(
        Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation,
        CompletableFuture<Void> exitObserver) {
      Objects.requireNonNull(operation, "operation");
      Objects.requireNonNull(exitObserver, "exitObserver");
      CompletableFuture<Void> workLifetime = new CompletableFuture<>();
      workLifetime.whenCompleteAsync((ignored, failure) -> exitObserver.complete(null));
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget;
      boolean ownsRetainedWork = false;
      try {
        synchronized (this) {
          requireNoAmbientTransaction();
          if (closed || initialized || retainedWorkInFlight) {
            throw unavailable();
          }
          retainedWorkInFlight = true;
          ownsRetainedWork = true;
          retainedBudget = budget;
          retainedBudget.retainUntilCompletion(workLifetime);
        }
      } catch (RuntimeException | Error startupFailure) {
        if (ownsRetainedWork) {
          synchronized (this) {
            retainedWorkInFlight = false;
          }
        }
        workLifetime.complete(null);
        throw startupFailure;
      }

      CompletableFuture<T> result = new CompletableFuture<>();
      CompletableFuture<Void> readyForInitialization = new CompletableFuture<>();
      AtomicReference<Thread> workerReference = new AtomicReference<>();
      Context.CancellationListener listener =
          ignored -> {
            Thread worker = workerReference.get();
            if (worker != null) worker.interrupt();
            retainedBudget.cancel();
            result.completeExceptionally(unavailable());
          };
      Context caller = null;
      boolean listenerRegistered = false;
      boolean workerStarted = false;
      Thread worker = null;
      try {
        caller = Context.current();
        Context workerContext = caller;
        worker =
            Thread.ofVirtual()
                .name("game-session-region-timeline-retained-read")
                .unstarted(() -> {
                  Context previous = null;
                  T value = null;
                  Throwable failure = null;
                  try {
                    previous = workerContext.attach();
                    retainedBudget.check();
                    value = operation.apply(retainedBudget);
                    retainedBudget.check();
                  } catch (RuntimeException | Error operationFailure) {
                    failure = operationFailure;
                  } finally {
                    try {
                      retainedBudget.releaseRetainedWorkConnections();
                    } catch (RuntimeException | Error cleanupFailure) {
                      if (failure == null) failure = cleanupFailure;
                      else if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
                    }
                    // An undelivered claim stays INITIALIZING held; it is never revoked here.
                    if (failure == null) result.complete(value);
                    else result.completeExceptionally(failure);
                    try {
                      if (previous != null) workerContext.detach(previous);
                    } finally {
                      synchronized (PreparedTimelineInitialization.this) {
                        retainedWorkInFlight = false;
                      }
                      // Keep readiness separate from externally registered lifetime callbacks:
                      // a joining caller may otherwise help execute a blocked callback.
                      readyForInitialization.complete(null);
                      workLifetime.complete(null);
                    }
                  }
                });
        workerReference.set(worker);
        caller.addListener(listener, Runnable::run);
        listenerRegistered = true;
        worker.start();
        workerStarted = true;
        T value = result.get(retainedBudget.remainingNanos(), TimeUnit.NANOSECONDS);
        // SQL cleanup already completed before result publication; only context detachment and
        // retained-state notification remain. Initialization must not race that notification,
        // and the wait stays inside the retained deadline. A late claim stays INITIALIZING held.
        readyForInitialization.get(retainedBudget.remainingNanos(), TimeUnit.NANOSECONDS);
        retainedBudget.check();
        return value;
      } catch (InterruptedException interrupted) {
        if (worker != null) worker.interrupt();
        retainedBudget.cancel();
        Thread.currentThread().interrupt();
        throw unavailable();
      } catch (ExecutionException failure) {
        if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
        if (failure.getCause() instanceof Error error) throw error;
        throw unavailable();
      } catch (TimeoutException | RuntimeException expired) {
        if (workerStarted) {
          worker.interrupt();
          retainedBudget.cancel();
        } else {
          synchronized (this) {
            retainedWorkInFlight = false;
          }
          workLifetime.complete(null);
        }
        throw expired instanceof RuntimeException runtime ? runtime : unavailable();
      } catch (Error startupFailure) {
        if (workerStarted) {
          worker.interrupt();
          retainedBudget.cancel();
        } else {
          synchronized (this) {
            retainedWorkInFlight = false;
          }
          workLifetime.complete(null);
        }
        throw unavailable(startupFailure);
      } finally {
        if (listenerRegistered) caller.removeListener(listener);
      }
    }

    /** Refuses a cancelled claim or a claim past the frozen Redis cutoff. */
    void requireBeforeRedisCutoff() {
      if (budget != null) budget.check();
      if (Context.current().isCancelled()
          || Thread.currentThread().isInterrupted()
          || System.nanoTime() - redisCutoffNanos >= 0) throw unavailable();
    }

    LeaseGrant initialize(
        CanonicalGameplayRegionRuntimeStatusRepository.InitialInitializationPermit permit) {
      byte[][] evalArguments;
      synchronized (this) {
        requireNoAmbientTransaction();
        if (closed || initialized || retainedWorkInFlight) throw unavailable();
        boolean mayCreate = permit != null;
        if (mayCreate
            && (!permit.operationId().equals(preparation.operationId())
                || !permit.sourceDigest().equals(preparation.sourceDigest()))) {
          throw unavailable();
        }
        if (mayCreate && !permit.consumeDispatch()) throw unavailable();
        initialized = true;
        evalArguments = arguments.clone();
        evalArguments[TIMELINE_ARGUMENTS.size() - 2] = ascii(mayCreate ? "1" : "0");
        initializationInFlight = true;
      }

      // Preparation already owns the retained background permit through disposal. Do not
      // re-enter runBackground after the durable INITIALIZING claim and request another slot.
      Context caller = Context.current();
      AtomicReference<RedisFuture<Long>> initialization = new AtomicReference<>();
      Context.CancellationListener listener =
          ignored -> {
            RedisFuture<Long> future = initialization.get();
            if (future != null) future.cancel(true);
          };
      caller.addListener(listener, Runnable::run);
      RuntimeException initializationFailure = null;
      Long outcome = null;
      try {
        budget.checkIncludingWallCutoff();
        requireBeforeRedisCutoff();
        RedisFuture<Long> future =
            commands.evalsha(loadedSha, ScriptOutputType.INTEGER, keys, evalArguments);
        initialization.set(future);
        if (caller.isCancelled()) future.cancel(true);
        long timeoutNanos = 0L;
        if (!future.isDone()) {
          try {
            timeoutNanos =
                Math.min(
                    TimeUnit.MILLISECONDS.toNanos(COMMAND_TIMEOUT_MILLIS), budget.remainingNanos());
          } catch (RuntimeException expired) {
            // Keep an outcome that already won the race with cancellation, without waiting again.
            if (future.cancel(true) || !future.isDone()) throw expired;
          }
        }
        outcome = await(future, timeoutNanos, TimeUnit.NANOSECONDS);
      } catch (RuntimeException failure) {
        initializationFailure = failure;
      } finally {
        try {
          caller.removeListener(listener);
          CompletableFuture<Void> closeAttempt = closeBoundedConnection();
          budget.awaitAsyncClose(closeAttempt);
          closeAttempt.join();
        } catch (RuntimeException disposalFailure) {
          if (initializationFailure == null) initializationFailure = disposalFailure;
          else if (initializationFailure != disposalFailure)
            initializationFailure.addSuppressed(disposalFailure);
        }
      }
      // Any refusal after the claim, including a definitive -3/-4, leaves INITIALIZING held.
      if (initializationFailure != null) throw unavailable(initializationFailure);
      if (outcome == null || (outcome != 1L && outcome != 2L)) throw unavailable();
      budget.check();
      return grant;
    }

    @Override
    public synchronized void close() {
      if (!closed) {
        closed = true;
        if (!initializationInFlight) closeBoundedConnection();
      }
    }

    private synchronized CompletableFuture<Void> closeBoundedConnection() {
      initializationInFlight = false;
      closed = true;
      if (boundedClose == null) {
        boundedClose = connection.closeAsync();
        boundedClose.whenComplete((ignored, failure) -> {
          if (failure == null) disposal.complete(null);
          else disposal.completeExceptionally(failure);
        });
        // Only now is the close actually running, so only now can it be reported as late.
        budget.watchAsyncClose(disposal);
      }
      return boundedClose;
    }
  }

  private long executeTimeline(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long regionEpoch,
      String token,
      String action,
      UUID operationId,
      String sourceDigest,
      long ttlMillis,
      long minimumCommittedTickId,
      @Nullable Start replaced) {
    requireNoAmbientTransaction();
    boolean deadlineBound = handoffClock != null;
    RedisScriptDescriptor descriptor = timelineDescriptor();
    byte[] script = scriptSource(descriptor);
    byte[][] keys =
        new byte[][] {
          ascii(
              CanonicalGameplayRegionRedisKeys.lease(
                  source.tenantId(), source.gameInstanceId(), source.regionId())),
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  source.tenantId(), source.gameInstanceId(), source.regionId()))
        };
    byte[][] arguments =
        new byte[][] {
          ascii(TIMELINE_SCHEMA),
          ascii(action),
          ascii(token),
          ascii(Long.toString(regionEpoch)),
          ascii(operationId.toString()),
          ascii(sourceDigest),
          ascii(Long.toString(ttlMillis)),
          ascii(Long.toString(minimumCommittedTickId)),
          ascii(replaced == null ? "" : replaced.operationId().toString()),
          ascii(replaced == null ? "" : replaced.sourceDigest()),
          ascii("0"), // Preliminary PROBE and VERIFY cannot create a lease.
          ascii("0"),
          ascii(NO_TIMELINE_DEADLINE)
        };
    // VERIFY keeps the local operation cutoff and stable connection, but needs no Redis TIME.
    return executeInteger(
        script, keys, arguments, deadlineBound, 0L, !"VERIFY".equals(action), null);
  }

  private RedisScriptDescriptor timelineDescriptor() {
    return requireDescriptor(
        CanonicalGameplayRegionLeaseRedisScriptContribution.TIMELINE_INITIALIZE_ID,
        CanonicalGameplayRegionLeaseRedisScriptContribution.TIMELINE_INITIALIZE_PATH,
        TIMELINE_ARGUMENTS);
  }

  private static String absenceProofDigest(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      @Nullable Start replaced) {
    return digest(
        "SHA-256",
        concat(
            ascii(
                replaced == null
                    ? "firemud.gs.region-timeline-absent/v1"
                    : "firemud.gs.region-start-replaceable/v1/"
                        + replaced.operationId()
                        + "/"
                        + replaced.sourceDigest()),
            incarnation.scopeBytes(),
            incarnation.canonicalBytes(),
            ascii(
                CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                    source.tenantId(), source.gameInstanceId(), source.regionId()))));
  }

  private static byte[] concat(byte[]... values) {
    int length = 0;
    for (byte[] value : values) length = Math.addExact(length, value.length);
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] value : values) {
      System.arraycopy(value, 0, result, offset, value.length);
      offset += value.length;
    }
    return result;
  }

  /** Applies one exact first-NEW tuple under the same acquired grant and durable owner fence. */
  void applySessionBinding(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration) {
    applySessionBinding(grant, durableOwner, runtimeEntityId, sessionId, bindingGeneration, 0L);
  }

  void applySessionBinding(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration,
      long absoluteDeadlineMillis) {
    long outcome =
        executeBinding(
            grant,
            durableOwner,
            runtimeEntityId,
            sessionId,
            bindingGeneration,
            "APPLY",
            absoluteDeadlineMillis);
    if (outcome != 1L && outcome != 2L) throw unavailable();
  }

  void applySessionBindingWithinHandoff(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration) {
    if (handoffDeadline == null) throw unavailable();
    long outcome =
        executeBinding(
            grant, durableOwner, runtimeEntityId, sessionId, bindingGeneration, "APPLY", 0L, true);
    if (outcome != 1L && outcome != 2L) throw unavailable();
  }

  /** Reads and privately binds the exact physical preimage under the live lease and epoch. */
  BindingPreimage probeSessionBinding(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration) {
    long outcome =
        executeBinding(
            grant, durableOwner, runtimeEntityId, sessionId, bindingGeneration, "PROBE", 0L);
    if (outcome != 4L && outcome != 5L) throw unavailable();
    return new BindingPreimage(
        runtimeEntityId,
        sessionId,
        bindingGeneration,
        durableOwner.regionEpoch(),
        durableOwner.executorFence(),
        durableOwner.leaseTokenCorrelation(),
        outcome == 4L ? PreimageState.ABSENT : PreimageState.EXACT);
  }

  /** Independently reads exact region-local state under the same live grant and durable fence. */
  BindingReadback readBackSessionBinding(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration) {
    long outcome =
        executeBinding(
            grant, durableOwner, runtimeEntityId, sessionId, bindingGeneration, "READBACK", 0L);
    if (outcome != 3L) throw unavailable();
    return new BindingReadback(
        runtimeEntityId,
        sessionId,
        bindingGeneration,
        durableOwner.regionEpoch(),
        durableOwner.executorFence(),
        durableOwner.leaseTokenCorrelation(),
        CanonicalGameplayRegionBindingBridgeProofs.redisReadbackDigest(
            durableOwner, runtimeEntityId, sessionId, bindingGeneration.toString()));
  }

  /** Exact atomic Redis observation against an independently retained SQL owner snapshot. */
  enum PendingObservation {
    ABSENT,
    STAGED,
    APPLIED
  }

  PendingObservation readMovementPending(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus status,
      UUID initializationOperationId,
      String preparationDigest,
      CanonicalMovementBatchRepository.Snapshot snapshot) {
    return movementPending(
        "READ", grant, status, initializationOperationId, preparationDigest, snapshot);
  }

  /** SQL PREPARED must already be durable. This operation never dispatches the spatial effect. */
  PendingObservation stageMovementPending(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus status,
      UUID initializationOperationId,
      String preparationDigest,
      CanonicalMovementBatchRepository.Snapshot snapshot) {
    return movementPending(
        "STAGE", grant, status, initializationOperationId, preparationDigest, snapshot);
  }

  /** SQL COMMITTED must already be durable; only the actual live current grant can clear. */
  PendingObservation cleanupCommittedMovement(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus status,
      UUID initializationOperationId,
      String preparationDigest,
      CanonicalMovementBatchRepository.Snapshot snapshot) {
    return movementPending(
        "CLEANUP", grant, status, initializationOperationId, preparationDigest, snapshot);
  }

  private PendingObservation movementPending(
      String action,
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus status,
      UUID initializationOperationId,
      String preparationDigest,
      CanonicalMovementBatchRepository.Snapshot snapshot) {
    requireNoAmbientTransaction();
    // Use the caller's frozen operation budget. Do not make a new per-stage deadline.
    if (handoffClock == null
        || grant == null
        || status == null
        || snapshot == null
        || initializationOperationId == null
        || preparationDigest == null
        || !preparationDigest.matches("[0-9a-f]{64}")
        || status.runOwnedFixture()) {
      throw unavailable();
    }
    requireMovementGrantBackedStatus(grant, status);
    var snapshotOwner = snapshot.owner();
    if (snapshotOwner == null
        || !snapshotOwner.tenantId().equals(status.tenantId())
        || !snapshotOwner.gameInstanceId().equals(status.gameInstanceId())
        || !snapshotOwner.regionId().equals(status.regionId())
        || snapshotOwner.regionEpoch() != status.regionEpoch()
        || !BigInteger.valueOf(snapshotOwner.executorFence()).equals(status.executorFence())
        || !snapshotOwner.leaseTokenCorrelation().equals(status.leaseTokenCorrelation())
        || !snapshotOwner.ownerService().equals(status.ownerService())
        || !snapshotOwner.ownerInstanceId().equals(status.ownerInstanceId())) {
      throw unavailable();
    }
    String floorBatch =
        snapshot.lastCommittedBatchId() == null ? "" : snapshot.lastCommittedBatchId().toString();
    if (snapshot.lastCommittedTickId() != status.lastCommittedTickId()
        || !Objects.equals(
            snapshot.lastCommittedBatchId() == null ? null : floorBatch,
            status.lastCommittedTickBatchId())) {
      throw unavailable();
    }
    var floor = snapshot.lastCommitted();
    if (snapshot.lastCommittedTickId() == -1L) {
      if (floor != null || snapshot.lastCommittedBatchId() != null) throw unavailable();
    } else if (floor == null
        || floor.state() != CanonicalMovementBatchRepository.State.COMMITTED
        || !Objects.equals(floor.batchId(), snapshot.lastCommittedBatchId())
        || floor.tickId() != snapshot.lastCommittedTickId()
        || floor.originalFence() <= 0
        || floor.originalTokenCorrelation() == null
        || floor.effectId() == null
        || floor.requestDigest() == null) {
      throw unavailable();
    }
    var active = snapshot.active();
    if (floor != null
        && floor.cleared()
            != (active == null
                || active.state() != CanonicalMovementBatchRepository.State.COMMITTED)) {
      throw unavailable();
    }
    if (active == null) {
      if (!"READ".equals(action)) throw unavailable();
    } else {
      if (active.cleared()
          || active.batchId() == null
          || active.effectId() == null
          || active.state() == null
          || active.originalFence() <= 0
          || active.originalTokenCorrelation() == null
          || active.requestDigest() == null
          || active.tickId() < 0) throw unavailable();
      int comparison = status.executorFence().compareTo(BigInteger.valueOf(active.originalFence()));
      if (comparison < 0
          || (comparison == 0) != active.originalTokenCorrelation().equals(grant.tokenCorrelation())
          || ("STAGE".equals(action)
              && (active.state() != CanonicalMovementBatchRepository.State.PREPARED
                  || comparison != 0))
          || ("CLEANUP".equals(action)
              && active.state() != CanonicalMovementBatchRepository.State.COMMITTED)) {
        throw unavailable();
      }
    }
    RedisScriptDescriptor descriptor = requireMovementDescriptor();
    byte[][] keys = {
      ascii(grant.key()),
      ascii(
          CanonicalGameplayRegionRedisKeys.meta(
              grant.source.tenantId(), grant.source.gameInstanceId(), grant.source.regionId())),
      ascii(
          CanonicalGameplayRegionRedisKeys.pendingMovement(
              grant.source.tenantId(), grant.source.gameInstanceId(), grant.source.regionId()))
    };
    byte[][] arguments = {
      ascii(MOVEMENT_SCHEMA),
      ascii(action),
      ascii(grant.token),
      ascii(Long.toString(grant.regionEpoch)),
      ascii(status.executorFence().toString()),
      ascii(grant.tokenCorrelation()),
      ascii(initializationOperationId.toString()),
      ascii(preparationDigest),
      ascii(Long.toString(snapshot.lastCommittedTickId())),
      ascii(floorBatch),
      ascii(active == null ? "NONE" : active.state().name()),
      ascii(active == null ? "" : active.batchId().toString()),
      ascii(active == null ? "" : Long.toString(active.tickId())),
      ascii(active == null ? "" : Long.toString(active.originalFence())),
      ascii(active == null ? "" : active.originalTokenCorrelation()),
      ascii(active == null ? "" : active.effectId().toString()),
      ascii(active == null ? "" : active.requestDigest()),
      ascii(active == null ? "" : "1"),
      ascii(floor == null ? "" : Long.toString(floor.originalFence())),
      ascii(floor == null ? "" : floor.originalTokenCorrelation()),
      ascii(floor == null ? "" : floor.effectId().toString()),
      ascii(floor == null ? "" : floor.requestDigest()),
      ascii(floor == null ? "" : "1"),
      ascii("0")
    };
    long result = executeInteger(scriptSource(descriptor), keys, arguments, true);
    if (result == 1L && "READ".equals(action)) return PendingObservation.ABSENT;
    if ((result == 2L && !"CLEANUP".equals(action)) || (result == 4L && "STAGE".equals(action)))
      return PendingObservation.STAGED;
    if ((result == 3L && !"STAGE".equals(action)) || (result == 5L && "CLEANUP".equals(action)))
      return PendingObservation.APPLIED;
    throw unavailable();
  }

  private static void requireMovementGrantBackedStatus(
      LeaseGrant grant, CanonicalGameplayRegionRuntimeStatus status) {
    if (!status.tenantId().equals(grant.source.tenantId())
        || !status.gameInstanceId().equals(grant.source.gameInstanceId())
        || !status.canonicalRegionId().equals(grant.source.canonicalRegionId())
        || !status.regionId().equals(grant.source.regionId())
        || status.lifecycleEpoch() != grant.source.lifecycleEpoch()
        || status.lifecycleRowVersion() != grant.source.lifecycleRowVersion()
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameLifecycleRequestExceptReadRequestId(
            status.lifecycleRequest(), grant.source.lifecycleRequest())
        || !Objects.equals(status.captureId(), grant.source.captureId())
        || !Objects.equals(status.graphSha256(), grant.source.graphSha256())
        || !status.preparationInputDigest().equals(grant.source.preparationInputDigest())
        || !status
            .tenantRegionTag()
            .equals(
                CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                    grant.source.tenantId(),
                    grant.source.gameInstanceId(),
                    grant.source.regionId()))
        || status.regionEpoch() != grant.regionEpoch
        || !status.leaseTokenCorrelation().equals(grant.tokenCorrelation())
        || !status.ownerService().equals(grant.ownerService)
        || !status.ownerInstanceId().equals(grant.ownerInstanceId)
        || status.paused()) {
      throw unavailable();
    }
  }

  private RedisScriptDescriptor requireMovementDescriptor() {
    try {
      RedisScriptDescriptor descriptor =
          catalog.require(CanonicalGameplayRegionLeaseRedisScriptContribution.MOVEMENT_PENDING_ID);
      if (!CanonicalGameplayRegionLeaseRedisScriptContribution.MOVEMENT_PENDING_ID.equals(
              descriptor.scriptId())
          || !CanonicalGameplayRegionLeaseRedisScriptContribution.MOVEMENT_PENDING_PATH.equals(
              descriptor.resourcePath())
          || !"game-session-service".equals(descriptor.owner())
          || !PRINCIPAL.equals(descriptor.principal())
          || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
          || descriptor.category() != RedisScriptDescriptor.ScriptCategory.TICK_LOCK
          || !MOVEMENT_KEYS.equals(descriptor.keys())
          || !MOVEMENT_ARGUMENTS.equals(
              descriptor.arguments().stream()
                  .map(RedisScriptDescriptor.ArgumentSpec::name)
                  .toList())) {
        throw unavailable();
      }
      return descriptor;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private long executeBinding(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration,
      String action,
      long absoluteDeadlineMillis) {
    return executeBinding(
        grant,
        durableOwner,
        runtimeEntityId,
        sessionId,
        bindingGeneration,
        action,
        absoluteDeadlineMillis,
        absoluteDeadlineMillis > 0);
  }

  private long executeBinding(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus durableOwner,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
      String sessionId,
      BigInteger bindingGeneration,
      String action,
      long absoluteDeadlineMillis,
      boolean deadlineBound) {
    requireNoAmbientTransaction();
    if (deadlineBound && handoffClock == null) throw unavailable();
    Objects.requireNonNull(grant, "grant");
    Objects.requireNonNull(durableOwner, "durableOwner");
    Objects.requireNonNull(runtimeEntityId, "runtimeEntityId");
    Objects.requireNonNull(bindingGeneration, "bindingGeneration");
    if (bindingGeneration.signum() <= 0
        || bindingGeneration.toString().length() > 128
        || sessionId == null
        || !sessionId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        || !"APPLY".equals(action) && !"READBACK".equals(action) && !"PROBE".equals(action)) {
      throw unavailable();
    }
    requireGrantBackedStatus(grant, durableOwner, runtimeEntityId);
    RedisScriptDescriptor descriptor = requireBridgeDescriptor();
    byte[] script = scriptSource(descriptor);
    byte[][] keys =
        new byte[][] {
          ascii(grant.key()),
          ascii(
              CanonicalGameplayRegionRedisKeys.meta(
                  grant.source.tenantId(), grant.source.gameInstanceId(), grant.source.regionId())),
          ascii(
              CanonicalGameplayRegionRedisKeys.sessionBinding(
                  grant.source.tenantId(),
                  grant.source.gameInstanceId(),
                  grant.source.regionId(),
                  runtimeEntityId.value())),
          ascii(
              CanonicalGameplayRegionRedisKeys.retiredSessionBindings(
                  grant.source.tenantId(), grant.source.gameInstanceId(), grant.source.regionId()))
        };
    byte[][] arguments =
        new byte[][] {
          ascii(BRIDGE_SCHEMA),
          ascii(action),
          ascii(grant.token),
          ascii(Long.toString(grant.regionEpoch)),
          ascii(sessionId),
          ascii(bindingGeneration.toString()),
          ascii(Long.toString(absoluteDeadlineMillis))
        };
    return executeInteger(script, keys, arguments, deadlineBound);
  }

  private static void requireGrantBackedStatus(
      LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus status,
      net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId) {
    if (!status.tenantId().equals(grant.source.tenantId())
        || !status.gameInstanceId().equals(grant.source.gameInstanceId())
        || !status.canonicalRegionId().equals(grant.source.canonicalRegionId())
        || !status.regionId().equals(grant.source.regionId())
        || status.lifecycleEpoch() != grant.source.lifecycleEpoch()
        || status.lifecycleRowVersion() != grant.source.lifecycleRowVersion()
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameLifecycleRequestExceptReadRequestId(
            status.lifecycleRequest(), grant.source.lifecycleRequest())
        || !Objects.equals(status.captureId(), grant.source.captureId())
        || !Objects.equals(status.graphSha256(), grant.source.graphSha256())
        || !status.preparationInputDigest().equals(grant.source.preparationInputDigest())
        || !status
            .tenantRegionTag()
            .equals(
                CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                    grant.source.tenantId(),
                    grant.source.gameInstanceId(),
                    grant.source.regionId()))
        || status.regionEpoch() != grant.regionEpoch
        || !status.leaseTokenCorrelation().equals(grant.tokenCorrelation())
        || !status.ownerService().equals(grant.ownerService)
        || !status.ownerInstanceId().equals(grant.ownerInstanceId)
        || status.paused()
        || !runtimeEntityId.tenantId().equals(grant.source.tenantId())
        || !runtimeEntityId.gameInstanceId().equals(grant.source.gameInstanceId().toString())) {
      throw unavailable();
    }
  }

  private long execute(
      String scriptId,
      String resourcePath,
      List<String> expectedArguments,
      LeaseGrant grant,
      long ttlMillis,
      boolean includeTtl) {
    return execute(scriptId, resourcePath, expectedArguments, grant, ttlMillis, includeTtl, null);
  }

  private long execute(
      String scriptId,
      String resourcePath,
      List<String> expectedArguments,
      LeaseGrant grant,
      long ttlMillis,
      boolean includeTtl,
      String readSchema) {
    RedisScriptDescriptor descriptor = requireDescriptor(scriptId, resourcePath, expectedArguments);
    byte[] source = scriptSource(descriptor);
    byte[][] arguments = grant.arguments(includeTtl ? ttlMillis : null);
    if (readSchema != null) arguments[0] = ascii(readSchema);
    if (arguments.length != expectedArguments.size()) throw unavailable();
    if (grant.lender != null
        || !CanonicalGameplayRegionLeaseRedisScriptContribution.RENEW_ID.equals(scriptId)) {
      return executeInteger(source, leaseKeys(grant), arguments, includeTtl);
    }
    // Only this invocation's reply can settle its dispatch. A concurrent renewal, a
    // positive read or local connection disposal cannot settle an earlier command.
    var unanswered = new AtomicBoolean();
    try {
      return executeInteger(source, leaseKeys(grant), arguments, includeTtl, 0L, true, unanswered);
    } finally {
      if (unanswered.get()) {
        synchronized (grant) {
          grant.renewalUnconfirmed = true;
        }
      }
    }
  }

  private long executeBoundedAcquire(LeaseGrant grant, long ttlMillis) {
    RedisScriptDescriptor descriptor =
        requireDescriptor(
            CanonicalGameplayRegionLeaseRedisScriptContribution.BOUNDED_ACQUIRE_ID,
            CanonicalGameplayRegionLeaseRedisScriptContribution.BOUNDED_ACQUIRE_PATH,
            BOUNDED_ACQUIRE_ARGUMENTS);
    byte[][] arguments = {
      ascii(BOUNDED_ACQUIRE_SCHEMA),
      ascii(grant.token),
      ascii(Long.toString(grant.regionEpoch)),
      ascii("0"),
      ascii("0")
    };
    return executeInteger(scriptSource(descriptor), leaseKeys(grant), arguments, true, ttlMillis);
  }

  private static byte[][] leaseKeys(LeaseGrant grant) {
    return new byte[][] {
      ascii(grant.key()),
      ascii(
          CanonicalGameplayRegionRedisKeys.meta(
              grant.source.tenantId(), grant.source.gameInstanceId(), grant.source.regionId()))
    };
  }

  private long executeInteger(
      byte[] script, byte[][] keys, byte[][] arguments, boolean hasDeadlineArgument) {
    return executeInteger(script, keys, arguments, hasDeadlineArgument, 0L);
  }

  private long executeInteger(
      byte[] script,
      byte[][] keys,
      byte[][] arguments,
      boolean hasDeadlineArgument,
      long boundedAcquireTtlMillis) {
    return executeInteger(
        script, keys, arguments, hasDeadlineArgument, boundedAcquireTtlMillis, true, null);
  }

  private long executeInteger(
      byte[] script,
      byte[][] keys,
      byte[][] arguments,
      boolean hasDeadlineArgument,
      long boundedAcquireTtlMillis,
      boolean sampleRedisTime,
      AtomicBoolean unansweredRenewal) {
    requireNoAmbientTransaction();
    if (installationBudget != null) {
      return executeInteger(
          script,
          keys,
          arguments,
          hasDeadlineArgument,
          installationBudget,
          boundedAcquireTtlMillis,
          sampleRedisTime,
          unansweredRenewal);
    }
    if (handoffClock != null) {
      return withinHandoff(budget ->
          executeInteger(
              script,
              keys,
              arguments,
              hasDeadlineArgument,
              budget,
              boundedAcquireTtlMillis,
              sampleRedisTime,
              unansweredRenewal));
    }
    if (boundedAcquireTtlMillis != 0L) throw unavailable();
    return executeInteger(
        script, keys, arguments, false, null, 0L, sampleRedisTime, unansweredRenewal);
  }

  private long executeInteger(
      byte[] script,
      byte[][] keys,
      byte[][] arguments,
      boolean hasDeadlineArgument,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      long boundedAcquireTtlMillis,
      boolean sampleRedisTime,
      AtomicBoolean unansweredRenewal) {
    if (budget != null) budget.check();
    OwnedConnection connection =
        heldConnection == null || heldConnection.connection == null
            ? openConnection(budget)
            : heldConnection.connection;
    if (heldConnection != null) heldConnection.connection = connection;
    RuntimeException primary = null;
    try {
      if (hasDeadlineArgument) requireStableConnection(connection.connection());
      RedisAsyncCommands<byte[], byte[]> commands = connection.connection().async();
      requirePrincipal(awaitWithinHandoff(commands::aclWhoami, budget));
      String loadedSha = awaitWithinHandoff(() -> commands.scriptLoad(script), budget);
      if (!digest("SHA-1", script).equals(loadedSha)) throw unavailable();
      OperationDeadline dispatchCutoff;
      if (hasDeadlineArgument && sampleRedisTime) {
        int deadlineIndex = arguments.length - 1;
        long suppliedCutoff =
            Long.parseLong(new String(arguments[deadlineIndex], StandardCharsets.US_ASCII));
        var cutoff = budget.deadline().withLimit(handoffDeadline);
        // The supplied legacy cutoff is a protocol limit, not a new operation budget.
        dispatchCutoff =
            suppliedCutoff == 0 ? cutoff : cutoff.withWallLimit(handoffClock, suppliedCutoff);
        long[] redisNow = new long[1];
        long redisDeadline =
            dispatchCutoff.toRedisCutoffWithBudget(
                handoffClock,
                sampled -> {
                  redisNow[0] =
                      redisTimeMillis(
                          awaitTimeWithinHandoff(commands::time, budget, sampled.toGrpcDeadline()));
                  return redisNow[0];
                });
        arguments[deadlineIndex] = ascii(Long.toString(redisDeadline));
        if (boundedAcquireTtlMillis > 0) {
          if (redisNow[0] <= 0
              || redisDeadline <= redisNow[0]
              || redisDeadline > MAX_EXACT_REDIS_MILLIS) throw unavailable();
          long expiry =
              Math.min(redisDeadline, Math.addExact(redisNow[0], boundedAcquireTtlMillis));
          arguments[deadlineIndex - 1] = ascii(Long.toString(expiry));
        }
      } else {
        dispatchCutoff = hasDeadlineArgument ? budget.deadline().withLimit(handoffDeadline) : null;
      }
      Long result =
          awaitWithinHandoff(
              () -> {
                if (dispatchCutoff != null
                    && dispatchCutoff.isExpiredIncludingWallCutoff(handoffClock)) {
                  throw unavailable();
                }
                if (unansweredRenewal != null) unansweredRenewal.set(true);
                return commands.evalsha(loadedSha, ScriptOutputType.INTEGER, keys, arguments);
              },
              budget,
              // The renewal script has three definite replies. Only 1 is success. Settle before
              // the deadline is checked again: a late operation still fails, but was answered.
              (Long reply) -> {
                if (unansweredRenewal != null
                    && reply != null
                    && (reply == 1L || reply == 0L || reply == -1L)) {
                  unansweredRenewal.set(false);
                }
              });
      if (result == null) throw unavailable();
      return result;
    } catch (RuntimeException failure) {
      primary = unavailable(failure);
      throw primary;
    } finally {
      if (heldConnection == null) closeAfter(connection, budget, primary);
    }
  }

  /**
   * Closes an owned connection after an operation. A disposal failure fails a successful operation
   * (its permit stays retained), but never replaces an operation failure: that stays primary and
   * the disposal failure is attached as suppressed.
   */
  private void closeAfter(
      OwnedConnection connection,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      RuntimeException primary) {
    try {
      if (budget == null) {
        connection.connection().close();
      } else {
        var closeAttempt = connection.closeAsync();
        if (handoffDeadline == null) budget.awaitAsyncClose(closeAttempt);
        else budget.awaitAsyncClose(closeAttempt, handoffDeadline.toGrpcDeadline(handoffClock));
      }
    } catch (RuntimeException disposalFailure) {
      if (primary == null) throw disposalFailure;
      if (primary != disposalFailure) primary.addSuppressed(disposalFailure);
    }
  }

  /** One check's connection. Only that check's worker uses it, one command at a time. */
  private static final class HeldConnection {
    private OwnedConnection connection;
  }

  private record OwnedConnection(
      StatefulRedisConnection<byte[], byte[]> connection, HandoffRedisDialer.Attempt attempt) {
    CompletableFuture<Void> closeAsync() {
      return attempt == null
          ? CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(connection)
          : attempt.close();
    }
  }

  private OwnedConnection openConnection(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    if (budget == null) {
      if (handoffDialer != null) throw unavailable();
      return new OwnedConnection(
          coordinationUri == null
              ? redisClient.connect(ByteArrayCodec.INSTANCE)
              : redisClient.connect(ByteArrayCodec.INSTANCE, coordinationUri),
          null);
    }
    RedisURI uri = Objects.requireNonNull(coordinationUri);
    long timeout = Math.min(uri.getTimeout().toMillis(), remainingHandoffMillis(budget));
    if (timeout < 1) throw unavailable();
    if (handoffDialer != null) {
      var cutoff =
          Deadline.after(timeout, TimeUnit.MILLISECONDS)
              .minimum(budget.deadline().toGrpcDeadline());
      if (handoffDeadline != null) {
        cutoff = cutoff.minimum(handoffDeadline.toGrpcDeadline(handoffClock));
      }
      HandoffRedisDialer.Attempt attempt;
      try {
        attempt = handoffDialer.prepare(uri, cutoff);
        if (cutoff.isExpired()) throw unavailable();
        remainingHandoffMillis(budget);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw unavailable(interrupted);
      } catch (RuntimeException refusal) {
        throw unavailable(refusal);
      }
      // Register custody before the virtual starter can allocate anything. A pending or failed
      // proof cannot release this permit, even if the caller stops waiting.
      var disposal = attempt.disposal();
      budget.retainUntilAsyncClose(disposal, false);
      try {
        attempt.start();
        var waitNanos =
            Math.min(
                cutoff.timeRemaining(TimeUnit.NANOSECONDS),
                TimeUnit.MILLISECONDS.toNanos(remainingHandoffMillis(budget)));
        if (waitNanos <= 0) throw unavailable();
        var connection = attempt.ready().get(waitNanos, TimeUnit.NANOSECONDS);
        if (cutoff.isExpired()) throw unavailable();
        remainingHandoffMillis(budget);
        return new OwnedConnection(connection, attempt);
      } catch (InterruptedException interrupted) {
        attempt.close();
        budget.watchAsyncClose(disposal);
        Thread.currentThread().interrupt();
        throw unavailable(interrupted);
      } catch (TimeoutException | ExecutionException | RuntimeException failure) {
        attempt.close();
        budget.watchAsyncClose(disposal);
        throw unavailable(failure);
      }
    }
    Deadline connectCutoff = Deadline.after(timeout, TimeUnit.MILLISECONDS);
    RedisURI bounded = RedisURI.builder(uri).withTimeout(Duration.ofMillis(timeout)).build();
    var pending = redisClient.connectAsync(ByteArrayCodec.INSTANCE, bounded);
    try {
      long waitNanos;
      try {
        waitNanos =
            Math.min(
                connectCutoff.timeRemaining(TimeUnit.NANOSECONDS),
                TimeUnit.MILLISECONDS.toNanos(remainingHandoffMillis(budget)));
      } catch (RuntimeException expired) {
        retainLateConnectionCleanup(pending, budget);
        throw unavailable(expired);
      }
      if (waitNanos <= 0) throw new TimeoutException("held Redis setup expired");
      var connection = pending.get(waitNanos, TimeUnit.NANOSECONDS);
      if (connectCutoff.isExpired()) throw new TimeoutException("held Redis setup expired");
      try {
        remainingHandoffMillis(budget);
      } catch (RuntimeException expired) {
        retainLateConnectionCleanup(pending, budget);
        throw unavailable(expired);
      }
      return new OwnedConnection(connection, null);
    } catch (InterruptedException interrupted) {
      try {
        retainLateConnectionCleanup(pending, budget);
      } finally {
        Thread.currentThread().interrupt();
      }
      throw unavailable(interrupted);
    } catch (TimeoutException expired) {
      retainLateConnectionCleanup(pending, budget);
      throw unavailable(expired);
    } catch (ExecutionException failure) {
      throw unavailable(failure);
    }
  }

  private static void retainLateConnectionCleanup(
      io.lettuce.core.ConnectionFuture<StatefulRedisConnection<byte[], byte[]>> pending,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var cleanup = new CompletableFuture<Void>();
    budget.retainUntilCompletion(cleanup);
    pending.whenComplete((opened, failure) -> {
      try {
        if (opened != null) {
          budget.retainUntilAsyncClose(
              CanonicalGameplayOriginalNewCapacityExecutionBudget.startRedisClose(opened));
        }
      } finally {
        cleanup.complete(null);
      }
    });
  }

  private long remainingHandoffMillis(CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    long remaining = budget.remainingMillis();
    if (handoffDeadline != null) {
      remaining =
          Math.min(
              remaining,
              handoffDeadline.toGrpcDeadline(handoffClock).timeRemaining(TimeUnit.MILLISECONDS));
      if (remaining <= 0L) throw unavailable();
    }
    return remaining;
  }

  private <T> T awaitWithinHandoff(
      Supplier<RedisFuture<T>> operation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return awaitWithinHandoff(operation, budget, reply -> {});
  }

  /** {@code onReply} sees every reply that arrived, also when the operation is then too late. */
  private <T> T awaitWithinHandoff(
      Supplier<RedisFuture<T>> operation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Consumer<T> onReply) {
    if (budget == null || handoffDeadline == null) return await(operation, budget, onReply);
    long before = Math.min(COMMAND_TIMEOUT_MILLIS, remainingHandoffMillis(budget));
    RedisFuture<T> future = operation.get();
    if (future == null) throw unavailable();
    try {
      T result = await(future, Math.min(before, remainingHandoffMillis(budget)));
      onReply.accept(result);
      remainingHandoffMillis(budget);
      return result;
    } catch (RuntimeException failure) {
      // The authenticated connection stays owned by closeAfter until disposal.
      future.cancel(true);
      throw failure;
    }
  }

  private <T> T awaitTimeWithinHandoff(
      Supplier<RedisFuture<T>> operation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Deadline limit) {
    long before = remainingTimeMillis(budget, limit);
    RedisFuture<T> future = operation.get();
    if (future == null) throw unavailable();
    try {
      T value = await(future, Math.min(before, remainingTimeMillis(budget, limit)));
      remainingTimeMillis(budget, limit);
      return value;
    } catch (RuntimeException failure) {
      // A narrower deadline can elapse after TIME submission but before await starts.
      // The connection remains owned by closeAfter; cancellation is not cleanup proof.
      future.cancel(true);
      throw failure;
    }
  }

  private long remainingTimeMillis(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget, Deadline limit) {
    long remaining =
        Math.min(remainingHandoffMillis(budget), limit.timeRemaining(TimeUnit.MILLISECONDS));
    if (remaining <= 0) throw unavailable();
    return Math.min(COMMAND_TIMEOUT_MILLIS, remaining);
  }

  private RedisScriptDescriptor requireBridgeDescriptor() {
    try {
      RedisScriptDescriptor descriptor =
          catalog.require(CanonicalGameplayRegionBindingBridgeRedisScriptContribution.SCRIPT_ID);
      if (!CanonicalGameplayRegionBindingBridgeRedisScriptContribution.SCRIPT_ID.equals(
              descriptor.scriptId())
          || !CanonicalGameplayRegionBindingBridgeRedisScriptContribution.SCRIPT_PATH.equals(
              descriptor.resourcePath())
          || !"game-session-service".equals(descriptor.owner())
          || !PRINCIPAL.equals(descriptor.principal())
          || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
          || descriptor.category() != RedisScriptDescriptor.ScriptCategory.TICK_LOCK
          || !BRIDGE_KEYS.equals(descriptor.keys())
          || !BRIDGE_ARGUMENTS.equals(
              descriptor.arguments().stream()
                  .map(RedisScriptDescriptor.ArgumentSpec::name)
                  .toList())) {
        throw unavailable();
      }
      return descriptor;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private RedisScriptDescriptor requireDescriptor(
      String id, String resourcePath, List<String> arguments) {
    try {
      RedisScriptDescriptor descriptor = catalog.require(id);
      if (!id.equals(descriptor.scriptId())
          || !resourcePath.equals(descriptor.resourcePath())
          || !"game-session-service".equals(descriptor.owner())
          || !PRINCIPAL.equals(descriptor.principal())
          || descriptor.role() != RedisScriptDescriptor.RedisRole.COORDINATION
          || descriptor.category() != RedisScriptDescriptor.ScriptCategory.TICK_LOCK
          || !EXPECTED_KEYS.equals(descriptor.keys())
          || !arguments.equals(
              descriptor.arguments().stream()
                  .map(RedisScriptDescriptor.ArgumentSpec::name)
                  .toList())) {
        throw unavailable();
      }
      return descriptor;
    } catch (RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private static byte[] scriptSource(RedisScriptDescriptor descriptor) {
    try (InputStream input =
        CanonicalGameplayRegionLeaseRedisOwner.class
            .getClassLoader()
            .getResourceAsStream(descriptor.resourcePath())) {
      if (input == null) throw unavailable();
      byte[] source = input.readNBytes(MAX_SCRIPT_BYTES + 1);
      if (source.length == 0
          || source.length > MAX_SCRIPT_BYTES
          || !descriptor.sha256().equals(digest("SHA-256", source))) {
        throw unavailable();
      }
      return source;
    } catch (IOException | RuntimeException failure) {
      throw unavailable(failure);
    }
  }

  private static long ttlMillis(Duration duration) {
    Objects.requireNonNull(duration, "leaseTtl");
    long millis;
    try {
      millis = duration.toMillis();
    } catch (ArithmeticException overflow) {
      throw unavailable(overflow);
    }
    if (millis <= 0L) throw unavailable();
    return millis;
  }

  private static String requireOwnerService(RuntimeIdentity identity) {
    Objects.requireNonNull(identity, "runtimeIdentity");
    if (!"game-session-service".equals(identity.service())) throw unavailable();
    return identity.service();
  }

  private static String requireOwnerInstance(RuntimeIdentity identity) {
    String value = identity.serviceInstanceId();
    // Same owner-id shape as the capacity execution selected_owner_id, so an installed owner can
    // always be selected for capacity execution.
    if (!isCanonicalOwnerInstance(value)) throw unavailable();
    return value;
  }

  static boolean isCanonicalOwnerInstance(String value) {
    return value != null && value.matches("[A-Za-z0-9._:-]{1,120}");
  }

  private static void requirePrincipal(String principal) {
    if (!PRINCIPAL.equals(principal)) throw unavailable();
  }

  private static void requireStableConnection(StatefulRedisConnection<byte[], byte[]> connection) {
    // The TIME sample and script must address the same physical server connection.
    if (connection.getOptions() == null || connection.getOptions().isAutoReconnect()) {
      throw unavailable();
    }
  }

  /** Returns {Redis cutoff millis, the one remaining-budget millis sample it was built from}. */
  private static long[] redisCutoff(
      RedisAsyncCommands<byte[], byte[]> commands,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    // Read the remaining budget after TIME returns so sampling latency cannot extend it.
    long redisNowMillis = redisTimeMillis(await(commands::time, budget));
    long remainingMillis = TimeUnit.NANOSECONDS.toMillis(budget.remainingNanos());
    if (remainingMillis <= 0) throw unavailable();
    return new long[] {Math.addExact(redisNowMillis, remainingMillis), remainingMillis};
  }

  private static long redisTimeMillis(List<byte[]> reply) {
    if (reply == null || reply.size() != 2 || reply.get(0) == null || reply.get(1) == null) {
      throw unavailable();
    }
    long seconds = Long.parseLong(new String(reply.get(0), StandardCharsets.US_ASCII));
    long microseconds = Long.parseLong(new String(reply.get(1), StandardCharsets.US_ASCII));
    if (seconds <= 0 || microseconds < 0 || microseconds >= 1_000_000L) throw unavailable();
    return Math.addExact(Math.multiplyExact(seconds, 1_000L), microseconds / 1_000L);
  }

  private static <T> T await(
      Supplier<RedisFuture<T>> operation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return await(operation, budget, reply -> {});
  }

  private static <T> T await(
      Supplier<RedisFuture<T>> operation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      Consumer<T> onReply) {
    long timeout =
        budget == null
            ? COMMAND_TIMEOUT_MILLIS
            : Math.min(COMMAND_TIMEOUT_MILLIS, budget.remainingMillis());
    T result = await(operation.get(), timeout);
    onReply.accept(result);
    if (budget != null) budget.check();
    return result;
  }

  private static <T> T await(RedisFuture<T> future, long timeoutMillis) {
    return await(future, timeoutMillis, TimeUnit.MILLISECONDS);
  }

  private static <T> T await(RedisFuture<T> future, long timeout, TimeUnit unit) {
    try {
      return future.get(timeout, unit);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      future.cancel(true);
      throw unavailable(interrupted);
    } catch (ExecutionException | TimeoutException | RuntimeException failure) {
      future.cancel(true);
      throw unavailable(failure);
    }
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static String digest(String algorithm, byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    } catch (Exception impossible) {
      throw unavailable(impossible);
    }
  }

  private static void requireNoAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
  }

  private static void requirePositive(long value, String name) {
    if (value <= 0L) throw new IllegalArgumentException(name + " must be positive");
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Canonical Game Session region lease is unavailable");
  }

  private static IllegalStateException unavailable(Throwable cause) {
    return new IllegalStateException("Canonical Game Session region lease is unavailable", cause);
  }

  /** Ephemeral opaque grant; its token never appears in string form, SQL, or returned evidence. */
  static final class LeaseGrant {
    private final CanonicalGameplayRegionRuntimeStatusRepository.Source source;
    private final long regionEpoch;
    private final String token;
    private final String ownerService;
    private final String ownerInstanceId;
    private final String key;

    // A scheduler loan has fixed custody for its entire lifetime. A PLAY grant may
    // instead transfer once. All mutable handoff fields use this grant's monitor.
    private final RegionalLeaseOwner lender;
    private int renewing;
    // A missing reply retires this grant from renewal and handoff. Custody still
    // needs a confirmed negative read before it can request a replacement.
    private boolean renewalUnconfirmed;
    private RegionalLeaseOwner recipient;
    private boolean accepted;

    static LeaseGrant fromScheduler(
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        long epoch,
        RuntimeIdentity identity,
        RegionalLeaseOwner owner,
        String token) {
      return new LeaseGrant(
          source,
          epoch,
          token,
          requireOwnerService(identity),
          requireOwnerInstance(identity),
          Objects.requireNonNull(owner));
    }

    long regionEpoch() {
      return regionEpoch;
    }

    private synchronized boolean beginRenewal() {
      if (renewalUnconfirmed) throw unavailable();
      if (lender != null || recipient != null) return false;
      renewing++;
      return true;
    }

    private synchronized void endRenewal() {
      renewing--;
    }

    /** Relinquish before publishing. A crash in between leaves the key to expire. */
    synchronized void handoffTo(RegionalLeaseOwner owner) {
      Objects.requireNonNull(owner);
      if (lender == owner) return;
      if (lender != null
          || renewing != 0
          || renewalUnconfirmed
          || (recipient != null && recipient != owner)) throw unavailable();
      if (accepted) return;
      // Pin the recipient before its Redis read. On failure only this exact handoff may retry.
      recipient = owner;
      owner.accept(
          source.tenantId(), source.gameInstanceId(), source.regionId(), regionEpoch, token);
      accepted = true;
    }

    private LeaseGrant(
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        long regionEpoch,
        String token,
        String ownerService,
        String ownerInstanceId) {
      this(source, regionEpoch, token, ownerService, ownerInstanceId, null);
    }

    private LeaseGrant(
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        long regionEpoch,
        String token,
        String ownerService,
        String ownerInstanceId,
        RegionalLeaseOwner lender) {
      this.lender = lender;
      this.source = Objects.requireNonNull(source, "source");
      this.regionEpoch = regionEpoch;
      this.token = Objects.requireNonNull(token, "token");
      this.ownerService = Objects.requireNonNull(ownerService, "ownerService");
      this.ownerInstanceId = Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
      this.key =
          CanonicalGameplayRegionRedisKeys.lease(
              source.tenantId(), source.gameInstanceId(), source.regionId());
    }

    String tokenCorrelation() {
      return digest("SHA-256", ascii(token));
    }

    String ownerService() {
      return ownerService;
    }

    String ownerInstanceId() {
      return ownerInstanceId;
    }

    private byte[][] arguments(Long ttlMillis) {
      if (ttlMillis == null) {
        return new byte[][] {ascii(SCHEMA), ascii(token), ascii(Long.toString(regionEpoch))};
      }
      return new byte[][] {
        ascii(DEADLINE_SCHEMA),
        ascii(token),
        ascii(Long.toString(regionEpoch)),
        ascii(ttlMillis.toString()),
        ascii("0")
      };
    }

    String key() {
      return key;
    }
  }

  /** One start of a region, as its baseline in Redis names it. */
  record Start(UUID operationId, String sourceDigest) {
    Start {
      Objects.requireNonNull(operationId, "operationId");
      if (!sourceDigest.matches("[0-9a-f]{64}")) throw unavailable();
    }
  }

  /**
   * Every start of one region that never got an owner, and whether PostgreSQL ever recorded that
   * one of them reached Redis.
   */
  record StartLineage(Set<Start> starts, boolean acknowledged) {
    static final StartLineage NONE = new StartLineage(Set.of(), false);

    StartLineage {
      starts = Set.copyOf(starts);
    }

    /** Refuses a start of nobody's, and an empty Redis that must have lost one. */
    private @Nullable Start requireKnown(@Nullable Start found) {
      if (found == null ? acknowledged : !starts.contains(found)) throw unavailable();
      return found;
    }
  }

  /**
   * Private result of the probe that found no executor lease and no region meta, or only that of an
   * unfinished start.
   */
  static final class TimelineAbsenceProof {
    private final CanonicalGameplayRegionRuntimeStatusRepository.Source source;
    private final byte[] incarnationScopeBytes;
    private final byte[] incarnationSourceBytes;
    private final @Nullable Start replaced;
    private final StartLineage lineage;
    private final String proofDigest;

    private TimelineAbsenceProof(
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
        @Nullable Start replaced,
        StartLineage lineage) {
      this.source = Objects.requireNonNull(source, "source");
      this.incarnationScopeBytes = incarnation.scopeBytes();
      this.incarnationSourceBytes = incarnation.canonicalBytes();
      this.replaced = replaced;
      this.lineage = lineage;
      this.proofDigest = absenceProofDigest(source, incarnation, replaced);
    }

    /** The unfinished starts that were known when Redis was read. Empty for a first start. */
    StartLineage lineage() {
      return lineage;
    }

    /** What the probe found: nothing, or an unfinished start's baseline. */
    String preimageState() {
      return replaced == null ? "ABSENT" : "STARTED";
    }

    boolean matches(
        CanonicalGameplayRegionRuntimeStatusRepository.Source expectedSource,
        CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation) {
      return source.equals(expectedSource)
          && java.util.Arrays.equals(incarnationScopeBytes, incarnation.scopeBytes())
          && java.util.Arrays.equals(incarnationSourceBytes, incarnation.canonicalBytes())
          && proofDigest.equals(absenceProofDigest(expectedSource, incarnation, replaced));
    }

    String digest() {
      return proofDigest;
    }
  }

  /** Private-construction proof that a second region Lua call read the exact live tuple. */
  static final class BindingReadback {
    private final net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId
        runtimeEntityId;
    private final String sessionId;
    private final BigInteger bindingGeneration;
    private final long regionEpoch;
    private final BigInteger executorFence;
    private final String leaseTokenCorrelation;
    private final String digest;

    private BindingReadback(
        net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
        String sessionId,
        BigInteger bindingGeneration,
        long regionEpoch,
        BigInteger executorFence,
        String leaseTokenCorrelation,
        String digest) {
      this.runtimeEntityId = runtimeEntityId;
      this.sessionId = sessionId;
      this.bindingGeneration = bindingGeneration;
      this.regionEpoch = regionEpoch;
      this.executorFence = executorFence;
      this.leaseTokenCorrelation = leaseTokenCorrelation;
      this.digest = digest;
    }

    net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId() {
      return runtimeEntityId;
    }

    String sessionId() {
      return sessionId;
    }

    BigInteger bindingGeneration() {
      return bindingGeneration;
    }

    long regionEpoch() {
      return regionEpoch;
    }

    BigInteger executorFence() {
      return executorFence;
    }

    String leaseTokenCorrelation() {
      return leaseTokenCorrelation;
    }

    String digest() {
      return digest;
    }
  }

  /** Private-construction result of a lease/epoch-checked read of the exact key preimage. */
  static final class BindingPreimage {
    private final net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId
        runtimeEntityId;
    private final String sessionId;
    private final BigInteger bindingGeneration;
    private final long regionEpoch;
    private final BigInteger executorFence;
    private final String leaseTokenCorrelation;
    private final PreimageState state;

    private BindingPreimage(
        net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId,
        String sessionId,
        BigInteger bindingGeneration,
        long regionEpoch,
        BigInteger executorFence,
        String leaseTokenCorrelation,
        PreimageState state) {
      this.runtimeEntityId = runtimeEntityId;
      this.sessionId = sessionId;
      this.bindingGeneration = bindingGeneration;
      this.regionEpoch = regionEpoch;
      this.executorFence = executorFence;
      this.leaseTokenCorrelation = leaseTokenCorrelation;
      this.state = state;
    }

    net.firedevops.firemud.gamesession.client.CanonicalRuntimeEntityId runtimeEntityId() {
      return runtimeEntityId;
    }

    String sessionId() {
      return sessionId;
    }

    BigInteger bindingGeneration() {
      return bindingGeneration;
    }

    long regionEpoch() {
      return regionEpoch;
    }

    BigInteger executorFence() {
      return executorFence;
    }

    String leaseTokenCorrelation() {
      return leaseTokenCorrelation;
    }

    PreimageState state() {
      return state;
    }
  }

  enum PreimageState {
    ABSENT,
    EXACT
  }
}
