package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Context;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.worldmanagement.tenant.WorldFirstWalkInstallationArtifact.Installation;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry.RegistryUnavailableException;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * World's first-walk installation registration for {@code playable-dev}. It is separate from {@link
 * WorldRuntimeInstallationRegistry}: neither reads the other's rows.
 *
 * <p>The install tool must revoke before it changes anything, and only a newer registration makes
 * the installation current again. A registration serves only the World Pod it was observed for.
 */
public final class WorldFirstWalkInstallationRegistry {
  private static final String TABLE = "world_first_walk_installation_registration";
  private static final String LOCK = "world-first-walk-registration/playable-dev";
  private final DSLContext dsl;
  private final Installation expected;
  private final TransactionTemplate write;
  private final TransactionTemplate read;

  public WorldFirstWalkInstallationRegistry(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String namespace,
      Installation expected) {
    if (!WorldFirstWalkInstallationArtifact.NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("First-walk registration exists only in playable-dev");
    }
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    this.expected = Objects.requireNonNull(expected, "expected");
    write = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    read = new TransactionTemplate(transactions);
    read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    read.setReadOnly(true);
  }

  /** One retained registration and whether it was revoked. */
  public record Registration(
      long revision, WorldFirstWalkInstallationArtifact artifact, boolean revoked) {
    public Registration {
      if (revision <= 0) throw new IllegalArgumentException("Positive revision required");
      Objects.requireNonNull(artifact, "artifact");
    }

    public Identity identity() {
      return artifact.identity(revision);
    }
  }

  /**
   * Registers exact observed bytes and reads them back independently. The same unrevoked bytes
   * return the original row. Revoked bytes never become current again, and another unrevoked
   * registration must be revoked first. Calls already cancelled or expired when admitted under the
   * serialisation lock are rejected; the deadline alone does not establish the final outcome.
   */
  public Registration register(byte[] exactArtifactBytes) {
    independent();
    var artifact = WorldFirstWalkInstallationArtifact.parse(exactArtifactBytes);
    requireThisProcess(artifact);
    long revision =
        WorldRuntimeInstallationRegistry.registryStorage(() ->
            Objects.requireNonNull(
                write.execute(status -> {
                  serialize();
                  requireCallerStillWaits();
                  var retained = byDigest(artifact.digest());
                  if (retained.isPresent()) {
                    if (retained.orElseThrow().revoked()) {
                      throw unavailable("Revoked first-walk registration cannot be restored");
                    }
                    return retained.orElseThrow().revision();
                  }
                  if (unrevoked().isPresent()) {
                    throw unavailable(
                        "Current first-walk registration must be revoked before a change");
                  }
                  var scope = artifact.installation().scope();
                  return dsl.fetchSingle(
                          "INSERT INTO "
                              + TABLE
                              + " (artifact_id,installation_id,target_namespace,cluster_uid,"
                              + "namespace_uid,artifact_bytes,artifact_digest)"
                              + " VALUES (?,?,?,?,?,?,?) RETURNING revision",
                          artifact.artifactId(),
                          artifact.installationId(),
                          WorldFirstWalkInstallationArtifact.NAMESPACE,
                          scope.clusterUid(),
                          scope.namespaceUid(),
                          artifact.exactBytes(),
                          artifact.digest())
                      .get("revision", Long.class);
                })));
    var committed = current();
    if (committed.revision() != revision
        || !Arrays.equals(committed.artifact().exactBytes(), artifact.exactBytes())) {
      throw unavailable("First-walk registration changed before independent readback");
    }
    return committed;
  }

  /**
   * One-way revocation of exactly this registration. It waits for first-walk writes that already
   * hold the registration, and an exact repeat returns the retained revoked row.
   */
  public Registration revoke(long revision, String digest) {
    independent();
    Objects.requireNonNull(digest, "digest");
    WorldRuntimeInstallationRegistry.registryStorage(() ->
        write.execute(status -> {
          serialize();
          var retained =
              byDigest(digest)
                  .filter(row -> row.revision() == revision)
                  .orElseThrow(() -> unavailable("Exact first-walk registration is absent"));
          if (!retained.revoked()) {
            dsl.execute(
                "UPDATE "
                    + TABLE
                    + " SET revoked_at=clock_timestamp() WHERE revision=? AND artifact_digest=?",
                revision,
                digest);
          }
          return null;
        }));
    return read(digest)
        .filter(row -> row.revision() == revision && row.revoked())
        .orElseThrow(() -> unavailable("First-walk revocation readback is unavailable"));
  }

  /** Exact historical readback by digest, for recovering an unknown register or revoke outcome. */
  public Optional<Registration> read(String digest) {
    independent();
    Objects.requireNonNull(digest, "digest");
    return WorldRuntimeInstallationRegistry.registryStorage(
        () -> read.execute(status -> byDigest(digest)));
  }

  /** The newest registration, current or revoked; empty before the first one. */
  public Optional<Registration> readLatest() {
    independent();
    return WorldRuntimeInstallationRegistry.registryStorage(() ->
        read.execute(status ->
            dsl.fetchOptional("SELECT * FROM " + TABLE + " ORDER BY revision DESC LIMIT 1")
                .map(WorldFirstWalkInstallationRegistry::registration)));
  }

  /** The unrevoked registration for this exact World process, or a refusal. */
  public Registration current() {
    independent();
    return WorldRuntimeInstallationRegistry.registryStorage(
        () -> read.execute(status -> requireThisProcess(unrevoked())));
  }

  /**
   * Read-only refusal before a launch owner acquires durable Account protection. The launch itself
   * is still guarded by {@link #withFirstWalkLaunch} and by the World instance write.
   */
  void preflightFirstWalkLaunch(UUID gameInstanceId) {
    independent();
    requireInstance(gameInstanceId);
    WorldRuntimeInstallationRegistry.registryStorage(() ->
        read.execute(status -> {
          // An instance that another installation started could never use the protection.
          boolean started =
              dsl.fetchExists(
                  dsl.selectOne()
                      .from("world_first_walk_instance_snapshot")
                      .where("canonical_game_instance_id = ?", gameInstanceId));
          requireThisProcess(started ? currentForInstance(gameInstanceId) : unrevoked());
          var mode =
              dsl.fetchOne(
                  "SELECT launch_mode FROM world_runtime_instance_launch_mode"
                      + " WHERE canonical_game_instance_id=?",
                  gameInstanceId);
          if (mode != null && !"FIRST_WALK".equals(mode.get("launch_mode", String.class))) {
            throw unavailable("Instance is retained by the complete installation launch");
          }
          return null;
        }));
  }

  /**
   * Retains the first-walk launch mode for this instance, then runs the existing launch owner. The
   * World instance write in that owner locks the current registration again in its own transaction.
   */
  <T> T withFirstWalkLaunch(UUID gameInstanceId, Supplier<T> launchOwner) {
    independent();
    requireInstance(gameInstanceId);
    Objects.requireNonNull(launchOwner, "launchOwner");
    WorldRuntimeInstallationRegistry.registryStorage(() ->
        write.execute(status -> {
          var registered = requireThisProcess(unrevoked());
          dsl.execute(
              "INSERT INTO world_first_walk_instance_snapshot"
                  + " (canonical_game_instance_id,registration_revision) VALUES (?,?)"
                  + " ON CONFLICT (canonical_game_instance_id) DO NOTHING",
              gameInstanceId,
              registered.revision());
          return lockCurrentInOwnerTransaction(gameInstanceId);
        }));
    return launchOwner.get();
  }

  /** Locks the current registration for one instance until the caller's write commits. */
  Registration lockCurrentInOwnerTransaction(UUID gameInstanceId) {
    requireInstance(gameInstanceId);
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException("First-walk check requires the consumer's own write");
    }
    return requireThisProcess(
        dsl.fetchOptional("SELECT * FROM world_lock_current_first_walk(?)", gameInstanceId)
            .map(WorldFirstWalkInstallationRegistry::registration));
  }

  /** The current registration for one instance in the caller's read-only owner snapshot. */
  Registration readCurrentInOwnerSnapshot(UUID gameInstanceId) {
    requireInstance(gameInstanceId);
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException("First-walk read requires the owner snapshot");
    }
    return requireThisProcess(currentForInstance(gameInstanceId));
  }

  /** The unrevoked registration of the installation that started this instance. */
  private Optional<Registration> currentForInstance(UUID gameInstanceId) {
    return dsl.fetchOptional(
            "SELECT r.* FROM world_first_walk_instance_snapshot s JOIN "
                + TABLE
                + " origin ON origin.revision=s.registration_revision JOIN "
                + TABLE
                + " r ON r.target_namespace=origin.target_namespace"
                + " AND r.installation_id=origin.installation_id"
                + " AND r.cluster_uid=origin.cluster_uid"
                + " AND r.namespace_uid=origin.namespace_uid"
                + " AND r.revision>=origin.revision"
                + " WHERE s.canonical_game_instance_id=? AND r.revoked_at IS NULL",
            gameInstanceId)
        .map(WorldFirstWalkInstallationRegistry::registration);
  }

  private Optional<Registration> unrevoked() {
    return dsl.fetchOptional(
            "SELECT * FROM " + TABLE + " WHERE target_namespace=? AND revoked_at IS NULL",
            WorldFirstWalkInstallationArtifact.NAMESPACE)
        .map(WorldFirstWalkInstallationRegistry::registration);
  }

  private Optional<Registration> byDigest(String digest) {
    return dsl.fetchOptional("SELECT * FROM " + TABLE + " WHERE artifact_digest=?", digest)
        .map(WorldFirstWalkInstallationRegistry::registration);
  }

  private void serialize() {
    dsl.execute("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", LOCK);
  }

  private Registration requireThisProcess(Optional<Registration> row) {
    var registration =
        row.orElseThrow(() -> unavailable("Current first-walk registration is unavailable"));
    requireThisProcess(registration.artifact());
    return registration;
  }

  private void requireThisProcess(WorldFirstWalkInstallationArtifact artifact) {
    if (!expected.equals(artifact.installation())) {
      throw unavailable("First-walk registration belongs to another installed World process");
    }
  }

  private static Registration registration(Record row) {
    var artifact =
        WorldFirstWalkInstallationArtifact.parse(row.get("artifact_bytes", byte[].class));
    if (!artifact.digest().equals(row.get("artifact_digest", String.class))) {
      throw unavailable("Retained first-walk registration digest differs");
    }
    return new Registration(
        row.get("revision", Long.class), artifact, row.get("revoked_at") != null);
  }

  private static void requireInstance(UUID gameInstanceId) {
    if (gameInstanceId == null || gameInstanceId.equals(new UUID(0, 0))) {
      throw new IllegalArgumentException("Non-nil canonical game instance required");
    }
  }

  private static void requireCallerStillWaits() {
    var call = Context.current();
    var deadline = call.getDeadline();
    if (call.isCancelled() || (deadline != null && deadline.isExpired())) {
      throw unavailable("The caller of this first-walk registration no longer waits for it");
    }
  }

  private static void independent() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("First-walk registry requires independent transactions");
    }
  }

  private static RegistryUnavailableException unavailable(String message) {
    return new RegistryUnavailableException(message);
  }
}
