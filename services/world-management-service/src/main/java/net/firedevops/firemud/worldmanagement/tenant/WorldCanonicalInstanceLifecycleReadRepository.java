package net.firedevops.firemud.worldmanagement.tenant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.publication.RecentlyDecoded;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec;
import net.firedevops.firemud.common.world.RoomTemplateRef;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldDraftStartLocationEvidence;
import net.firedevops.firemud.common.world.WorldPublishedStartLocationEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.worldmanagement.data.RunOwnedWorldFixedPresetResources;
import net.firedevops.firemud.worldmanagement.dto.RoomSnapshotDto;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.v1.WorldInboundSourceFamily;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reconstructs a current canonical World lifecycle snapshot from one owner-local MVCC snapshot.
 *
 * <p>This repository is intentionally not registered as a Spring component. A positive result is
 * exact World-owned evidence, not current Account authority, an activation command, or gameplay
 * admission permission.
 */
public final class WorldCanonicalInstanceLifecycleReadRepository {
  private static final Set<String> INPUT_FIELDS_WITHOUT_START_LOCATION =
      Set.of(
          "schemaVersion",
          "identity",
          "gameSessionReadRequest",
          "gameSessionReadEvidence",
          "launchBinding",
          "versionIdentity",
          "sourceIntake",
          "topology");
  private static final Set<String> INPUT_FIELDS_WITH_START_LOCATION =
      java.util.stream.Stream.concat(
              INPUT_FIELDS_WITHOUT_START_LOCATION.stream(),
              java.util.stream.Stream.of("worldStartLocationEvidenceBase64"))
          .collect(java.util.stream.Collectors.toUnmodifiableSet());
  private static final RecentlyDecoded<String, JsonNode> RECENT_INPUTS =
      new RecentlyDecoded<>((json, input) -> json.length());
  private static final RecentlyDecoded<java.lang.Record, String> RECENT_EVIDENCE_JSON =
      new RecentlyDecoded<>((evidence, json) -> json.length());
  private static final JsonMapper CLOSED_JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  // Shared with the physical owner-composition proof so EXPLAIN uses this exact production query.
  static final String OPERATIONAL_REGION_ASSIGNMENTS_SQL =
      "SELECT m.id AS mapping_id,m.world_instance_id AS mapping_world_instance_id,"
          + "m.canonical_game_instance_id AS mapping_game_instance_id,m.family AS mapping_family,"
          + "m.template_id AS mapping_template_id,m.runtime_row_id AS mapping_runtime_row_id,"
          + "m.runtime_identity AS mapping_runtime_identity,ri.id AS region_row_id,"
          + "ri.world_instance_id AS region_world_instance_id,ri.tenant_id AS region_tenant_key,"
          + "ri.game_instance_id AS region_game_instance_key,"
          + "ri.canonical_region_instance_id,ri.operational_region_id "
          + "FROM (SELECT * FROM world_canonical_instance_topology_identity "
          + "WHERE world_instance_id=? AND family='REGION') m "
          + "FULL OUTER JOIN (SELECT * FROM region_instance "
          + "WHERE world_instance_id=? OR (tenant_id=? AND game_instance_id=?)) ri "
          + "ON m.runtime_row_id=ri.id";

  private final DSLContext dsl;
  private final TransactionTemplate transaction;
  private final WorldCanonicalInstanceAssociationRepository associationRepository;

  public WorldCanonicalInstanceLifecycleReadRepository(
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      WorldCanonicalInstanceAssociationRepository associationRepository) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    this.associationRepository =
        Objects.requireNonNull(associationRepository, "associationRepository");
    transaction =
        new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    transaction.setReadOnly(true);
  }

  /**
   * Reads only the exact canonical association requested, then follows its private World row key.
   * Missing association or not-yet-materialized preparation is an ordinary empty read.
   */
  public Optional<WorldCanonicalInstanceLifecycleEvidence> read(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    requireNoActiveTransaction("World canonical lifecycle read");
    return Optional.ofNullable(
        transaction.execute(status -> {
          requireReadOnlyRepeatableReadOwnerTransaction();
          return readInCurrentOwnerTransaction(request, false);
        }));
  }

  /** Every authored room of one prepared instance, with the runtime room made from it. */
  Map<UUID, Long> preparedRooms(UUID tenant, UUID instance, UUID version) {
    requireNoActiveTransaction("World prepared rooms read");
    var rooms = new HashMap<UUID, Long>();
    transaction.executeWithoutResult(status ->
        dsl.fetch(
                """
                SELECT m.template_id, m.runtime_room_instance_id
                FROM world_canonical_preparation_start_location s
                JOIN world_canonical_instance_topology_identity m
                  ON m.world_instance_id=s.world_instance_id AND m.family='ROOM'
                WHERE s.canonical_game_instance_id=? AND s.canonical_tenant_id=?
                  AND s.canonical_version_id=?
                """,
                instance,
                tenant,
                version)
            .forEach(row -> rooms.put(row.get(0, UUID.class), row.get(1, Long.class))));
    return rooms;
  }

  /** Reads one authored lifecycle and its current first-walk registration in one snapshot. */
  Optional<FirstWalkInstanceSourceCodec.Result> readFirstWalk(
      WorldCanonicalInstanceLifecycleEvidence.Request request, WorldFirstWalkConsumerGuard guard) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(guard, "guard");
    requireNoActiveTransaction("World first-walk lifecycle read");
    return Optional.ofNullable(
        transaction.execute(status -> {
          requireReadOnlyRepeatableReadOwnerTransaction();
          var lifecycle = readInCurrentOwnerTransaction(request, false);
          return lifecycle == null
              ? null
              : new FirstWalkInstanceSourceCodec.Result(
                  lifecycle, guard.boundIdentityInOwnerSnapshot(request.canonicalGameInstanceId()));
        }));
  }

  public sealed interface LifecycleVariant {
    record Authored(WorldCanonicalInstanceLifecycleEvidence evidence) implements LifecycleVariant {}

    record Fixture(WorldRunOwnedFixtureLifecycleEvidence evidence) implements LifecycleVariant {}
  }

  /** Selects the stored lifecycle variant in one read-only owner snapshot. */
  public Optional<LifecycleVariant> readLifecycleVariant(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    requireNoActiveTransaction("World canonical lifecycle read");
    return Optional.ofNullable(
        transaction.execute(status -> {
          requireReadOnlyRepeatableReadOwnerTransaction();
          try {
            var selected =
                associationRepository.readOwnerAssociationInOwnerTransaction(
                    request.canonicalGameInstanceId());
            if (selected.isEmpty()) return null;
            var association = selected.orElseThrow();
            if (association.isRunOwnedFixture()) {
              var snapshot = readRunOwnedFixtureSnapshot(request, association);
              return snapshot == null ? null : new LifecycleVariant.Fixture(snapshot.lifecycle());
            }
            var evidence = readAuthoredLifecycle(request, association, false);
            return evidence == null ? null : new LifecycleVariant.Authored(evidence);
          } catch (
              WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException
                  inconsistent) {
            throw new InvalidLifecycleEvidenceException(
                "Canonical World association source evidence is inconsistent", inconsistent);
          }
        }));
  }

  /**
   * Reads the exact run-owned fixture lifecycle. A fixture has no Human release attestation: its
   * request carries the retained fixture descriptor digests and the fixture provenance digest in
   * place of the release attestation. Any other association is an ordinary empty read.
   */
  public Optional<WorldRunOwnedFixtureLifecycleEvidence> readRunOwnedFixture(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    requireNoActiveTransaction("World run-owned fixture lifecycle read");
    return Optional.ofNullable(
        transaction.execute(status -> {
          requireReadOnlyRepeatableReadOwnerTransaction();
          var snapshot = readRunOwnedFixtureSnapshotInCurrentOwnerTransaction(request);
          return snapshot == null ? null : snapshot.lifecycle();
        }));
  }

  /**
   * Reads the actual fixed-preset starter room and exact ACTIVE fixture lifecycle in one owner
   * snapshot. This supplies neither placement nor admission authority and never adopts legacy
   * rooms.
   */
  public Optional<FixtureStartRoom> readRunOwnedFixtureStartRoom(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    requireNoActiveTransaction("World run-owned fixture start-room read");
    return Optional.ofNullable(
        transaction.execute(status -> {
          requireReadOnlyRepeatableReadOwnerTransaction();
          var snapshot = readRunOwnedFixtureSnapshotInCurrentOwnerTransaction(request);
          if (snapshot == null || !"ACTIVE".equals(snapshot.lifecycle().lifecycleStatus())) {
            return null;
          }
          long roomId = requireRunOwnedFixtureStartRoom(snapshot.association());
          return new FixtureStartRoom(snapshot.lifecycle(), "R-" + roomId);
        }));
  }

  public record FixtureStartRoom(WorldRunOwnedFixtureLifecycleEvidence lifecycle, String roomKey) {}

  /**
   * Reads the existing room snapshot only after the exact ACTIVE fixture and its mapped starter
   * room match the requested room key in the same owner snapshot. Private numeric selectors are
   * resolved solely from retained World evidence; inconsistent room readback is refused.
   */
  public Optional<FixtureStartRoomView> readRunOwnedFixtureStartRoomView(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      String expectedRoomKey,
      String preferredLocale,
      RoomService rooms) {
    return readRunOwnedFixtureStartRoomView(request, expectedRoomKey, preferredLocale, rooms, null);
  }

  Optional<FixtureStartRoomView> readRunOwnedFixtureStartRoomView(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      String expectedRoomKey,
      String preferredLocale,
      RoomService rooms,
      CanonicalInitialPlayerLocationGrpcCodec.Selection actor) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(expectedRoomKey, "expectedRoomKey");
    Objects.requireNonNull(rooms, "rooms");
    requireNoActiveTransaction("World run-owned fixture start-room view read");
    return Optional.ofNullable(
        transaction.execute(status -> {
          requireReadOnlyRepeatableReadOwnerTransaction();
          var fixture = readRunOwnedFixtureSnapshotInCurrentOwnerTransaction(request);
          if (fixture == null || !"ACTIVE".equals(fixture.lifecycle().lifecycleStatus())) {
            return null;
          }
          long roomId = requireRunOwnedFixtureStartRoom(fixture.association());
          if (!("R-" + roomId).equals(expectedRoomKey)) {
            return null;
          }
          requireFixtureLookOccupancy(fixture, roomId, actor);
          var keys = fixture.association().runOwnedFixture().worldPrivateKeys();
          RoomSnapshotDto snapshot =
              rooms.getRoomSnapshot(
                  keys.tenantId(), keys.gameInstanceId(), roomId, preferredLocale);
          if (snapshot == null
              || !Long.valueOf(roomId).equals(snapshot.roomInstanceRowId())
              || !Long.valueOf(keys.tenantId()).equals(snapshot.tenantId())
              || !Long.valueOf(keys.gameInstanceId()).equals(snapshot.gameInstanceId())) {
            throw invalid("Run-owned fixture room snapshot differs from its mapped room scope");
          }
          return new FixtureStartRoomView(fixture.lifecycle(), snapshot);
        }));
  }

  private void requireFixtureLookOccupancy(
      RunOwnedFixtureSnapshot fixture,
      long roomId,
      CanonicalInitialPlayerLocationGrpcCodec.Selection actor) {
    var request = fixture.lifecycle().request();
    if (actor == null) {
      if (!Boolean.FALSE.equals(
          dsl.fetchValue(
              "SELECT EXISTS (SELECT 1 FROM character_location"
                  + " WHERE canonical_game_instance_id = ? AND runtime_room_instance_id = ?)",
              request.canonicalGameInstanceId(),
              roomId))) {
        throw invalid("Run-owned starter LOOK does not support populated World occupancy");
      }
      return;
    }
    if (fixture.lifecycle().lifecycleEpoch() != actor.activeLifecycleEpoch()
        || !Boolean.TRUE.equals(
            dsl.fetchValue(
                "SELECT count(*) = 1 AND count(*) FILTER (WHERE canonical_tenant_id = ?"
                    + " AND playable_state_namespace_id = ? AND world_instance_id = ?"
                    + " AND canonical_account_id = ? AND character_id = ?"
                    + " AND initial_location_operation_id = ? AND active_lifecycle_epoch = ?"
                    + " AND initial_runtime_room_instance_id = ?) = 1"
                    + " FROM character_location"
                    + " WHERE canonical_game_instance_id = ? AND runtime_room_instance_id = ?",
                request.canonicalTenantId(),
                request.playableStateNamespaceId(),
                fixture.association().worldInstanceId(),
                actor.canonicalAccountId(),
                actor.characterId(),
                actor.placementOperationId(),
                actor.activeLifecycleEpoch(),
                roomId,
                request.canonicalGameInstanceId(),
                roomId))) {
      throw invalid("Installed starter LOOK requires the one verified fixture occupant");
    }
  }

  public record FixtureStartRoomView(
      WorldRunOwnedFixtureLifecycleEvidence lifecycle, RoomSnapshotDto snapshot) {}

  private record RunOwnedFixtureSnapshot(
      WorldCanonicalInstanceAssociation association,
      WorldRunOwnedFixtureLifecycleEvidence lifecycle) {}

  private RunOwnedFixtureSnapshot readRunOwnedFixtureSnapshotInCurrentOwnerTransaction(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    try {
      Optional<WorldCanonicalInstanceAssociation> maybeAssociation =
          associationRepository.readOwnerAssociationInOwnerTransaction(
              request.canonicalGameInstanceId());
      if (maybeAssociation.isEmpty()) return null;
      WorldCanonicalInstanceAssociation association = maybeAssociation.orElseThrow();
      return readRunOwnedFixtureSnapshot(request, association);
    } catch (org.springframework.dao.DataAccessException | DataAccessException unavailable) {
      throw unavailable;
    } catch (
        WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException
            inconsistent) {
      throw new InvalidLifecycleEvidenceException(
          "Canonical World fixture association source evidence is inconsistent", inconsistent);
    }
  }

  private RunOwnedFixtureSnapshot readRunOwnedFixtureSnapshot(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association) {
    if (!association.isRunOwnedFixture() || !matchesFixtureRequest(request, association)) {
      return null;
    }
    var evidence = readFixtureLifecycleEvidence(request, association);
    return evidence == null ? null : new RunOwnedFixtureSnapshot(association, evidence);
  }

  /** Reads the lifecycle evidence in the caller's existing owner snapshot. */
  WorldRunOwnedFixtureLifecycleEvidence readFixtureLifecycleEvidence(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association) {
    return readFixtureLifecycleEvidence(request, association, false);
  }

  private WorldRunOwnedFixtureLifecycleEvidence readFixtureLifecycleEvidence(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association,
      boolean lockLifecycleRow) {
    Record row =
        dsl.fetchOne(
            "SELECT status,lifecycle_epoch,row_version FROM world_instance WHERE id=?"
                + (lockLifecycleRow ? " FOR UPDATE" : ""),
            association.worldInstanceId());
    if (row == null) return null;
    var fixture = association.runOwnedFixture();
    return new WorldRunOwnedFixtureLifecycleEvidence(
        request,
        fixture.fixtureProvenanceDigest(),
        fixture.preparationInputDigest(),
        required(row, "status", String.class),
        required(row, "lifecycle_epoch", Long.class),
        required(row, "row_version", Long.class));
  }

  private long requireRunOwnedFixtureStartRoom(WorldCanonicalInstanceAssociation association) {
    return required(
        requireRunOwnedFixtureStartRoomMapping(association),
        "runtime_room_instance_id",
        Long.class);
  }

  private Record requireRunOwnedFixtureStartRoomMapping(
      WorldCanonicalInstanceAssociation association) {
    var keys = association.runOwnedFixture().worldPrivateKeys();
    UUID templateId = RunOwnedWorldFixedPresetResources.starterRoomTemplateId();
    Record room =
        dsl.fetchOne(
            "SELECT m.runtime_room_instance_id,m.runtime_row_id,m.template_private_row_key,"
                + "r.id AS room_row_id,r.room_instance_row_id,r.template_room_id,"
                + "ri.canonical_region_instance_id,ri.operational_region_id "
                + "FROM world_canonical_instance_topology_identity m "
                + "JOIN room_instance r ON r.id=m.runtime_row_id "
                + "JOIN region_instance ri ON ri.id=r.region_instance_id "
                + "JOIN zone_instance zi ON zi.id=r.zone_instance_id "
                + "JOIN world_canonical_instance_topology_identity zone_mapping "
                + "ON zone_mapping.world_instance_id=m.world_instance_id "
                + "AND zone_mapping.canonical_game_instance_id=m.canonical_game_instance_id "
                + "AND zone_mapping.family='ZONE' AND zone_mapping.runtime_row_id=zi.id "
                + "AND zone_mapping.runtime_identity=zi.canonical_zone_instance_id "
                + "AND zone_mapping.template_private_row_key=zi.template_zone_id "
                + "JOIN world_canonical_instance_topology_identity region_mapping "
                + "ON region_mapping.world_instance_id=m.world_instance_id "
                + "AND region_mapping.canonical_game_instance_id=m.canonical_game_instance_id "
                + "AND region_mapping.family='REGION' AND region_mapping.runtime_row_id=ri.id "
                + "AND region_mapping.runtime_identity=ri.canonical_region_instance_id "
                + "WHERE m.world_instance_id=? AND m.canonical_game_instance_id=? "
                + "AND m.family='ROOM' AND m.template_id=? "
                + "AND r.tenant_id=? AND r.game_instance_id=? "
                + "AND ri.world_instance_id=? AND ri.tenant_id=? AND ri.game_instance_id=? "
                + "AND zi.tenant_id=? AND zi.game_instance_id=? "
                + "AND zi.region_instance_id=ri.id",
            association.worldInstanceId(),
            association.identity().canonicalGameInstanceId(),
            templateId,
            keys.tenantId(),
            keys.gameInstanceId(),
            association.worldInstanceId(),
            keys.tenantId(),
            keys.gameInstanceId(),
            keys.tenantId(),
            keys.gameInstanceId());
    if (room == null) {
      throw invalid("Active fixture lacks its exact mapped starter room, zone, or region");
    }
    Long roomId = room.get("runtime_room_instance_id", Long.class);
    Long templateRowId = room.get("template_private_row_key", Long.class);
    if (roomId == null
        || roomId <= 0
        || !roomId.equals(room.get("runtime_row_id", Long.class))
        || !roomId.equals(room.get("room_row_id", Long.class))
        || !roomId.equals(room.get("room_instance_row_id", Long.class))
        || templateRowId == null
        || templateRowId <= 0
        || !templateRowId.equals(room.get("template_room_id", Long.class))) {
      throw invalid("Run-owned fixture starter ROOM mapping differs from its actual runtime room");
    }
    return room;
  }

  /**
   * Reads the exact ACTIVE fixture starter topology under the placement owner's existing
   * association and lifecycle lock order.
   */
  public Optional<FixturePlacementTopology> readFixturePlacementTopologyInOwnerTransaction(
      WorldCanonicalInstanceLifecycleEvidence.Request request, long expectedLifecycleEpoch) {
    Objects.requireNonNull(request, "request");
    if (expectedLifecycleEpoch <= 0) {
      throw new IllegalArgumentException("Expected fixture lifecycle epoch must be positive");
    }
    requireWritableOwnerTransaction();
    var association =
        associationRepository
            .readOwnerAssociationInActivationTransaction(request.canonicalGameInstanceId())
            .orElse(null);
    if (association == null
        || !association.isRunOwnedFixture()
        || !matchesFixtureRequest(request, association)) {
      return Optional.empty();
    }
    return fixturePlacementTopology(
        association,
        readFixtureLifecycleEvidence(request, association, true),
        expectedLifecycleEpoch);
  }

  /** Observes the exact fixture placement selectors before the writable owner rechecks them. */
  public Optional<FixturePlacementTopology> readFixturePlacementTopology(
      WorldCanonicalInstanceLifecycleEvidence.Request request, long expectedLifecycleEpoch) {
    Objects.requireNonNull(request, "request");
    if (expectedLifecycleEpoch <= 0) {
      throw new IllegalArgumentException("Expected fixture lifecycle epoch must be positive");
    }
    requireNoActiveTransaction("World fixture placement topology read");
    return Objects.requireNonNull(
        transaction.execute(
            status -> readFixturePlacementTopologyInSnapshot(request, expectedLifecycleEpoch)));
  }

  Optional<FixturePlacementTopology> readFixturePlacementTopologyInSnapshot(
      WorldCanonicalInstanceLifecycleEvidence.Request request, long expectedLifecycleEpoch) {
    requireReadOnlyRepeatableReadOwnerTransaction();
    var snapshot = readRunOwnedFixtureSnapshotInCurrentOwnerTransaction(request);
    return snapshot == null
        ? Optional.empty()
        : fixturePlacementTopology(
            snapshot.association(), snapshot.lifecycle(), expectedLifecycleEpoch);
  }

  private Optional<FixturePlacementTopology> fixturePlacementTopology(
      WorldCanonicalInstanceAssociation association,
      WorldRunOwnedFixtureLifecycleEvidence lifecycle,
      long expectedLifecycleEpoch) {
    if (lifecycle == null
        || !"ACTIVE".equals(lifecycle.lifecycleStatus())
        || expectedLifecycleEpoch != lifecycle.lifecycleEpoch()) {
      return Optional.empty();
    }
    var room = requireRunOwnedFixtureStartRoomMapping(association);
    UUID canonicalRegionId = room.get("canonical_region_instance_id", UUID.class);
    UUID operationalRegionId = room.get("operational_region_id", UUID.class);
    if (canonicalRegionId == null
        || canonicalRegionId.equals(new UUID(0, 0))
        || operationalRegionId == null
        || operationalRegionId.equals(new UUID(0, 0))
        || operationalRegionId.equals(canonicalRegionId)) {
      throw invalid("Run-owned fixture starter region lacks its exact operational assignment");
    }
    return Optional.of(
        new FixturePlacementTopology(
            lifecycle,
            association.worldInstanceId(),
            RunOwnedWorldFixedPresetResources.starterRoomTemplateId(),
            required(room, "room_row_id", Long.class),
            required(room, "runtime_room_instance_id", Long.class),
            canonicalRegionId,
            operationalRegionId));
  }

  public record FixturePlacementTopology(
      WorldRunOwnedFixtureLifecycleEvidence lifecycle,
      long worldInstanceId,
      UUID roomTemplateId,
      long roomRowId,
      long runtimeRoomInstanceId,
      UUID canonicalRegionId,
      UUID operationalRegionId) {
    RoomTemplateRef startLocation() {
      return new RoomTemplateRef(
          lifecycle.request().canonicalTenantId(),
          lifecycle.request().canonicalVersionId(),
          roomTemplateId);
    }
  }

  boolean matchesFixtureRequest(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association) {
    var identity = association.identity();
    Record descriptor =
        dsl.fetchOne(
            "SELECT descriptor_request_digest, descriptor_result_digest "
                + "FROM world_canonical_instance_association "
                + "WHERE canonical_game_instance_id = ? AND canonical_authority_kind = 'RUN_OWNED_FIXTURE'",
            identity.canonicalGameInstanceId());
    return descriptor != null
        && request.canonicalGameInstanceId().equals(identity.canonicalGameInstanceId())
        && request.targetNamespace().equals(identity.targetNamespace())
        && request.canonicalTenantId().equals(identity.canonicalTenantId())
        && request.worldSlug().equals(identity.worldSlug())
        && request.playableStateNamespaceId().equals(identity.playableStateNamespaceId())
        && request.playableStateScope().equals(identity.playableStateScope())
        && request.publicProduction() == identity.publicProduction()
        && request.controlPlaneRequestId().equals(identity.controlPlaneRequestId())
        && request.canonicalVersionId().equals(association.canonicalVersionId())
        && request
            .expectedDescriptorRequestDigest()
            .equals(required(descriptor, "descriptor_request_digest", String.class))
        && request
            .expectedDescriptorResultDigest()
            .equals(required(descriptor, "descriptor_result_digest", String.class))
        && request
            .expectedReleaseAttestationDigest()
            .equals(association.runOwnedFixture().fixtureProvenanceDigest());
  }

  /**
   * Reconstructs the same exact owner evidence while a writable activation transaction holds it.
   */
  Optional<WorldCanonicalInstanceLifecycleEvidence> readForActivationInOwnerTransaction(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    requireWritableOwnerTransaction();
    return Optional.ofNullable(readInCurrentOwnerTransaction(request, true));
  }

  /** Reconstructs current lifecycle evidence inside an existing read-only owner snapshot. */
  Optional<WorldCanonicalInstanceLifecycleEvidence> readForCurrentLocationInOwnerTransaction(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    Objects.requireNonNull(request, "request");
    requireReadOnlyRepeatableReadOwnerTransaction();
    return Optional.ofNullable(readInCurrentOwnerTransaction(request, false));
  }

  private WorldCanonicalInstanceLifecycleEvidence readInCurrentOwnerTransaction(
      WorldCanonicalInstanceLifecycleEvidence.Request request, boolean lockLifecycleRow) {
    try {
      Optional<WorldCanonicalInstanceAssociation> maybeAssociation =
          lockLifecycleRow
              ? associationRepository.readOwnerAssociationInActivationTransaction(
                  request.canonicalGameInstanceId())
              : associationRepository.readOwnerAssociationInOwnerTransaction(
                  request.canonicalGameInstanceId());
      if (maybeAssociation.isEmpty()) return null;
      WorldCanonicalInstanceAssociation association = maybeAssociation.orElseThrow();
      return readAuthoredLifecycle(request, association, lockLifecycleRow);
    } catch (org.springframework.dao.DataAccessException | DataAccessException unavailable) {
      throw unavailable;
    } catch (
        WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException
            inconsistent) {
      throw new InvalidLifecycleEvidenceException(
          "Canonical World association source evidence is inconsistent", inconsistent);
    }
  }

  private WorldCanonicalInstanceLifecycleEvidence readAuthoredLifecycle(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association,
      boolean lockLifecycleRow) {
    // The run-owned fixture has no Human launch binding; it answers readRunOwnedFixture only.
    if (association.isRunOwnedFixture() || !matchesRequest(request, association)) return null;

    Record preparation =
        dsl.fetchOne(
            "SELECT canonical_game_instance_id, capture_id, graph_sha256, input_digest, input_json, "
                + "graph_bytes, world_instance_id, private_game_instance_key, region_count, zone_count, "
                + "room_count, exit_count, storage_status "
                + "FROM world_canonical_instance_preparation WHERE canonical_game_instance_id = ?",
            request.canonicalGameInstanceId());
    if (preparation == null) return null;
    return readMaterialized(request, association, preparation, lockLifecycleRow);
  }

  private WorldCanonicalInstanceLifecycleEvidence readMaterialized(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association,
      Record preparation,
      boolean lockLifecycleRow) {
    try {
      UUID canonicalGameInstanceId = request.canonicalGameInstanceId();
      UUID captureId = required(preparation, "capture_id", UUID.class);
      String graphSha256 = required(preparation, "graph_sha256", String.class);
      String inputDigest = required(preparation, "input_digest", String.class);
      String inputJson = required(preparation, "input_json", String.class);
      byte[] graphBytes = required(preparation, "graph_bytes", byte[].class);
      if (!canonicalGameInstanceId.equals(
              required(preparation, "canonical_game_instance_id", UUID.class))
          || required(preparation, "world_instance_id", Long.class) != association.worldInstanceId()
          || required(preparation, "private_game_instance_key", Long.class)
              != association.worldPrepareFields().privateGameInstanceKey()
          || !"MATERIALIZED_UNVERIFIED"
              .equals(required(preparation, "storage_status", String.class))) {
        throw invalid(
            "Retained World preparation differs from its immutable canonical association");
      }
      String retainedGraphSha = HexFormat.of().formatHex(sha256(graphBytes));
      String retainedInputDigest = digest(inputJson.getBytes(StandardCharsets.UTF_8));
      if (!retainedGraphSha.equals(graphSha256) || !retainedInputDigest.equals(inputDigest)) {
        throw invalid("Retained World preparation bytes differ from their immutable digests");
      }

      JsonNode input = parseInput(inputJson);
      requireInputIdentity(input, request, association, captureId);
      requirePreparationCounts(input, preparation);
      var release = association.completeLaunchBinding().evidence().releaseAttestation();
      Set<UUID> expectedRegionTemplates =
          requireFrozenGraphIdentity(
              input,
              preparation,
              graphBytes,
              graphSha256,
              expectedFrozenGraphSchemaVersion(release));
      Map<UUID, UUID> operationalRegionAssignments =
          readOperationalRegionAssignments(association, preparation, expectedRegionTemplates);

      if (!net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence
              .requiresWorldStartLocationEvidence(release.schemaVersion())
          || release.worldStartLocationEvidence() == null) {
        throw invalid("Receipt-less retained V1 preparation cannot produce lifecycle evidence");
      }
      WorldPublishedStartLocationEvidence selector = release.worldStartLocationEvidence();
      byte[] selectorBytes = selector.canonicalBytes();
      if (!input.has("worldStartLocationEvidenceBase64")
          || !java.util.Base64.getEncoder()
              .encodeToString(selectorBytes)
              .equals(input.get("worldStartLocationEvidenceBase64").textValue())) {
        throw invalid(
            "Retained V2 preparation selector differs from its complete release evidence");
      }
      WorldDraftStartLocationEvidence receipt =
          WorldDraftStartLocationEvidence.fromStored(selector.selectorReceiptBytes());
      RoomTemplateRef startLocation = receipt.startLocation();
      if (!request.canonicalTenantId().equals(startLocation.tenantId())
          || !request.canonicalVersionId().equals(startLocation.versionId())) {
        throw invalid("Original World ROOM selector differs from the requested canonical Version");
      }
      requireOriginalSelector(selector, receipt, graphBytes);
      long runtimeRoomInstanceId = requireMappedRoom(association, startLocation, selectorBytes);
      Record lifecycle = readLifecycleRow(association, request, lockLifecycleRow);

      return new WorldCanonicalInstanceLifecycleEvidence(
          request,
          association.completeLaunchBinding().evidence(),
          startLocation,
          runtimeRoomInstanceId,
          required(lifecycle, "status", String.class),
          required(lifecycle, "lifecycle_epoch", Long.class),
          required(lifecycle, "row_version", Long.class),
          captureId,
          graphSha256,
          inputDigest,
          operationalRegionAssignments);
    } catch (InvalidLifecycleEvidenceException invalid) {
      throw invalid;
    } catch (org.springframework.dao.DataAccessException | DataAccessException unavailable) {
      throw unavailable;
    } catch (RuntimeException invalid) {
      throw new InvalidLifecycleEvidenceException(
          "Retained canonical World lifecycle source evidence is inconsistent", invalid);
    }
  }

  private void requireInputIdentity(
      JsonNode input,
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association,
      UUID captureId) {
    JsonNode identity = requiredObject(input, "identity");
    requireText(identity, "canonicalGameInstanceId", request.canonicalGameInstanceId().toString());
    requireText(identity, "targetNamespace", request.targetNamespace());
    requireText(identity, "canonicalTenantId", request.canonicalTenantId().toString());
    requireText(identity, "worldSlug", request.worldSlug());
    requireText(
        identity, "playableStateNamespaceId", request.playableStateNamespaceId().toString());
    requireText(identity, "playableStateScope", request.playableStateScope());
    requireBoolean(identity, "publicProduction", request.publicProduction());
    requireText(identity, "canonicalRealmId", association.identity().canonicalRealmId().toString());
    requireInteger(identity, "catalogRevision", association.identity().catalogRevision());
    requireText(identity, "controlPlaneRequestId", request.controlPlaneRequestId());

    JsonNode gsRequest = requiredObject(input, "gameSessionReadRequest");
    requireText(gsRequest, "targetNamespace", request.targetNamespace());
    requireText(gsRequest, "canonicalTenantId", request.canonicalTenantId().toString());
    requireText(gsRequest, "worldSlug", request.worldSlug());
    requireText(gsRequest, "canonicalGameInstanceId", request.canonicalGameInstanceId().toString());
    requireText(gsRequest, "controlPlaneRequestId", request.controlPlaneRequestId());
    requireText(
        gsRequest, "expectedDescriptorRequestDigest", request.expectedDescriptorRequestDigest());
    requireText(
        gsRequest, "expectedDescriptorResultDigest", request.expectedDescriptorResultDigest());
    requireText(
        gsRequest,
        "expectedReleaseAttestationEvidenceDigest",
        request.expectedReleaseAttestationDigest());
    var descriptor = association.completeLaunchBinding().descriptor();
    requireText(gsRequest, "launchDescriptorId", descriptor.launchDescriptorId());

    JsonNode gsEvidence = requiredObject(input, "gameSessionReadEvidence");
    requireText(gsEvidence, "targetNamespace", request.targetNamespace());
    requireText(gsEvidence, "canonicalTenantId", request.canonicalTenantId().toString());
    requireText(gsEvidence, "worldSlug", request.worldSlug());
    requireText(
        gsEvidence, "canonicalGameInstanceId", request.canonicalGameInstanceId().toString());
    requireText(gsEvidence, "controlPlaneRequestId", request.controlPlaneRequestId());
    requireText(
        gsEvidence, "playableStateNamespaceId", request.playableStateNamespaceId().toString());
    requireText(gsEvidence, "playableStateScope", request.playableStateScope());
    requireBoolean(gsEvidence, "publicProduction", request.publicProduction());
    requireText(
        gsEvidence, "canonicalRealmId", association.identity().canonicalRealmId().toString());
    requireInteger(gsEvidence, "catalogRevision", association.identity().catalogRevision());
    requireText(gsEvidence, "descriptorRequestDigest", request.expectedDescriptorRequestDigest());
    requireText(gsEvidence, "descriptorResultDigest", request.expectedDescriptorResultDigest());
    requireText(
        gsEvidence, "releaseAttestationEvidenceDigest", request.expectedReleaseAttestationDigest());
    requireText(gsEvidence, "launchDescriptorId", descriptor.launchDescriptorId());
    requireText(gsEvidence, "descriptorJson", writeClosedEvidenceJson(descriptor));
    requireText(
        gsEvidence,
        "releaseAttestationJson",
        writeClosedEvidenceJson(
            association.completeLaunchBinding().evidence().releaseAttestation()));

    var binding = association.completeLaunchBinding();
    JsonNode launch = requiredObject(input, "launchBinding");
    requireInteger(launch, "schemaVersion", binding.schemaVersion());
    requireText(launch, "operationId", binding.operationId().toString());
    requireText(launch, "targetNamespace", request.targetNamespace());
    requireText(launch, "canonicalTenantId", request.canonicalTenantId().toString());
    requireText(launch, "worldSlug", request.worldSlug());
    requireText(launch, "controlPlaneRequestId", request.controlPlaneRequestId());
    requireText(launch, "descriptorRequestDigest", request.expectedDescriptorRequestDigest());
    requireText(launch, "descriptorResultDigest", request.expectedDescriptorResultDigest());
    requireText(launch, "releaseAttestationDigest", request.expectedReleaseAttestationDigest());
    requireText(launch, "canonicalVersionId", request.canonicalVersionId().toString());
    requireText(
        launch, "intakeRequestId", binding.sourceIntakeReceipt().intakeRequestId().toString());
    requireInteger(launch, "localTenantKey", binding.sourceIntakeReceipt().localTenantKey());
    requireText(
        launch, "intakeOperationId", binding.sourceIntakeReceipt().operationId().toString());
    requireText(
        launch, "sourceOperationId", binding.sourceIntakeReceipt().sourceOperationId().toString());
    requireText(
        launch, "sourceEvidenceDigest", binding.sourceIntakeReceipt().sourceEvidenceDigest());
    requireText(launch, "intakeRequestDigest", binding.sourceIntakeReceipt().requestDigest());
    requireText(launch, "intakeReceiptDigest", binding.sourceIntakeReceipt().receiptDigest());

    var version = association.versionIdentity();
    JsonNode versionJson = requiredObject(input, "versionIdentity");
    requireInteger(versionJson, "schemaVersion", version.schemaVersion());
    requireText(versionJson, "operationId", version.operationId().toString());
    requireText(versionJson, "canonicalVersionId", request.canonicalVersionId().toString());
    requireInteger(versionJson, "localVersionKey", version.localVersionKey());
    requireInteger(versionJson, "gameDesignVersionId", version.gameDesignVersionId());
    requireInteger(
        versionJson, "versionStateEpoch", version.versionStateEvidence().versionStateEpoch());
    requireText(versionJson, "versionState", version.versionStateEvidence().versionState().name());
    requireText(versionJson, "evidenceDigest", version.versionStateEvidence().evidenceDigest());

    JsonNode source = requiredObject(input, "sourceIntake");
    requireInteger(source, "schemaVersion", binding.sourceIntakeReceipt().schemaVersion());
    requireText(source, "targetNamespace", request.targetNamespace());
    requireText(
        source, "intakeRequestId", binding.sourceIntakeReceipt().intakeRequestId().toString());
    requireText(source, "operationId", binding.sourceIntakeReceipt().operationId().toString());
    requireText(source, "canonicalTenantId", request.canonicalTenantId().toString());
    requireText(source, "worldSlug", request.worldSlug());
    requireText(
        source, "sourceOperationId", binding.sourceIntakeReceipt().sourceOperationId().toString());
    requireText(
        source, "sourceEvidenceDigest", binding.sourceIntakeReceipt().sourceEvidenceDigest());
    requireText(source, "receiptDigest", binding.sourceIntakeReceipt().receiptDigest());
    requireText(source, "requestDigest", binding.sourceIntakeReceipt().requestDigest());
    requireInteger(source, "localTenantKey", binding.sourceIntakeReceipt().localTenantKey());
    requireSourceEvidenceObject(source, binding.sourceIntakeReceipt().source());

    JsonNode topology = requiredObject(input, "topology");
    requireText(topology, "captureId", captureId.toString());
    requireText(topology, "targetNamespace", request.targetNamespace());
    requireText(topology, "canonicalTenantId", request.canonicalTenantId().toString());
    requireText(topology, "canonicalVersionId", request.canonicalVersionId().toString());
    requireText(topology, "versionIdentityOperationId", version.operationId().toString());
  }

  private void requirePreparationCounts(JsonNode input, Record preparation) {
    JsonNode topology = requiredObject(input, "topology");
    requireInteger(topology, "regionCount", required(preparation, "region_count", Integer.class));
    requireInteger(topology, "zoneCount", required(preparation, "zone_count", Integer.class));
    requireInteger(topology, "roomCount", required(preparation, "room_count", Integer.class));
    requireInteger(topology, "exitCount", required(preparation, "exit_count", Integer.class));
    if (required(preparation, "region_count", Integer.class) <= 0
        || required(preparation, "zone_count", Integer.class) < 0
        || required(preparation, "room_count", Integer.class) < 0
        || required(preparation, "exit_count", Integer.class) < 0) {
      throw invalid("Retained World preparation topology counts are invalid");
    }
  }

  /** Proves the preparation graph is the immutable graph retained by the exact frozen capture. */
  private Set<UUID> requireFrozenGraphIdentity(
      JsonNode input,
      Record preparation,
      byte[] graphBytes,
      String graphSha256,
      int expectedGraphSchemaVersion) {
    JsonNode topology = requiredObject(input, "topology");
    UUID captureId = required(preparation, "capture_id", UUID.class);
    Record frozen =
        dsl.fetchOne(
            "SELECT capture_id,request_id,commit_id,version_identity_operation_id,publication_fence,"
                + "graph_bytes,graph_sha256,capture_status FROM world_canonical_frozen_topology "
                + "WHERE capture_id=?",
            captureId);
    if (frozen == null
        || !captureId.equals(required(frozen, "capture_id", UUID.class))
        || !"CAPTURED_UNVERIFIED".equals(required(frozen, "capture_status", String.class))
        || !Arrays.equals(graphBytes, required(frozen, "graph_bytes", byte[].class))
        || !graphSha256.equals(required(frozen, "graph_sha256", String.class))
        || !HexFormat.of().formatHex(sha256(graphBytes)).equals(graphSha256)) {
      throw invalid("Canonical preparation graph differs from its exact frozen capture");
    }
    requireText(topology, "requestId", required(frozen, "request_id", UUID.class).toString());
    requireText(topology, "commitId", required(frozen, "commit_id", UUID.class).toString());
    requireText(
        topology,
        "versionIdentityOperationId",
        required(frozen, "version_identity_operation_id", UUID.class).toString());
    requireText(
        topology, "publicationFence", required(frozen, "publication_fence", UUID.class).toString());

    try {
      JsonNode graph = CLOSED_JSON.readTree(graphBytes);
      requireFrozenGraphProfile(graph, expectedGraphSchemaVersion);
      // A world in parts keeps only its regions here. Its commit's digest covers every other place.
      boolean inParts = graph.has("worldDigest");
      if (inParts) {
        requireText(graph, "worldDigest", text(topology, "planDigest"));
      }
      requireText(
          graph, "canonicalTenantId", text(requiredObject(input, "identity"), "canonicalTenantId"));
      requireText(graph, "canonicalVersionId", text(topology, "canonicalVersionId"));
      JsonNode rows = graph.get("rows");
      if (rows == null || !rows.isArray()) {
        throw invalid("Frozen canonical graph rows must be an array");
      }
      Map<String, Integer> expectedCounts =
          Map.of(
              "REGION", intValue(topology, "regionCount"),
              "ZONE", intValue(topology, "zoneCount"),
              "ROOM", intValue(topology, "roomCount"),
              "ROOM_EXIT", intValue(topology, "exitCount"),
              "GENERATION_RULE", intValue(topology, "generationRuleCount"),
              "WORLD_ENTITY_SPAWN_BINDING", intValue(topology, "spawnBindingCount"));
      Map<String, Integer> actualCounts = new java.util.HashMap<>();
      Set<String> graphIdentities = new HashSet<>();
      Set<UUID> expectedRegionTemplates = new HashSet<>();
      for (JsonNode row : rows) {
        JsonNode mapping = requiredObject(row, "mapping");
        String family = text(mapping, "family");
        String templateText = text(mapping, "template_id");
        UUID templateId = parseCanonicalUuid(templateText, "Frozen graph template_id");
        if (!expectedCounts.containsKey(family)
            || (inParts && !"REGION".equals(family))
            || !graphIdentities.add(family + ":" + templateId)) {
          throw invalid("Frozen canonical graph has an unsupported or duplicate identity");
        }
        actualCounts.merge(family, 1, Integer::sum);
        if ("REGION".equals(family) && !expectedRegionTemplates.add(templateId)) {
          throw invalid("Frozen canonical graph repeats a REGION template identity");
        }
      }
      if (expectedCounts.entrySet().stream()
              .filter(entry -> !inParts || "REGION".equals(entry.getKey()))
              .anyMatch(entry ->
                  actualCounts.getOrDefault(entry.getKey(), 0).intValue()
                      != entry.getValue().intValue())
          || rows.size() != actualCounts.values().stream().mapToInt(Integer::intValue).sum()
          || expectedRegionTemplates.size()
              != required(preparation, "region_count", Integer.class)) {
        throw invalid("Frozen canonical graph family counts differ from exact preparation input");
      }
      return Set.copyOf(expectedRegionTemplates);
    } catch (tools.jackson.core.JacksonException malformed) {
      throw new InvalidLifecycleEvidenceException("Frozen canonical graph is invalid", malformed);
    }
  }

  private static int expectedFrozenGraphSchemaVersion(
      AuthoredWorldReleaseAttestationEvidence release) {
    int expectedWorldDigestSchema =
        switch (release.schemaVersion()) {
          case AuthoredWorldReleaseAttestationEvidence.SELECTOR_SCHEMA_VERSION -> 3;
          case AuthoredWorldReleaseAttestationEvidence.CLOSURE_SELECTOR_SCHEMA_VERSION,
              AuthoredWorldReleaseAttestationEvidence.SELECTED_FULL_SCHEMA_VERSION ->
              4;
          default ->
              throw invalid("Retained release has no supported selected World graph profile");
        };
    var worldParticipants =
        release.participantDigests().stream()
            .filter(participant -> "WORLD_MANAGEMENT".equals(participant.participantKey()))
            .toList();
    if (worldParticipants.size() != 1
        || worldParticipants.getFirst().digestSchemaVersion() != expectedWorldDigestSchema) {
      throw invalid("Retained release World participant differs from its selected graph profile");
    }
    return switch (expectedWorldDigestSchema) {
      case 3 -> 2;
      case 4 -> 3;
      default -> throw invalid("Retained release has an unsupported selected World digest schema");
    };
  }

  private static void requireFrozenGraphProfile(JsonNode graph, int expectedSchemaVersion) {
    Set<String> expectedFields =
        switch (expectedSchemaVersion) {
          case 2 -> Set.of("schemaVersion", "canonicalTenantId", "canonicalVersionId", "rows");
          case 3 -> {
            var fields =
                new HashSet<>(
                    Set.of(
                        "schemaVersion",
                        "canonicalTenantId",
                        "canonicalVersionId",
                        "inboundSourceClosure",
                        "rows"));
            if (graph.has("worldDigest")) {
              fields.add("worldDigest");
            }
            yield fields;
          }
          default -> throw invalid("Frozen canonical graph has an unsupported schema profile");
        };
    requireFields(graph, expectedFields, "Frozen canonical graph");
    requireText(graph, "schemaVersion", Integer.toString(expectedSchemaVersion));
    if (expectedSchemaVersion == 3) {
      requireFrozenGraphInboundClosure(graph);
    }
  }

  private static void requireFrozenGraphInboundClosure(JsonNode graph) {
    JsonNode closure = requiredObject(graph, "inboundSourceClosure");
    requireFields(
        closure,
        Set.of("schemaVersion", "familyCounts"),
        "Frozen canonical graph inbound-source closure");
    requireInteger(closure, "schemaVersion", 1);
    JsonNode familyCounts = closure.get("familyCounts");
    List<WorldDraftTopologyInputGraph.InboundSourceFamilyCount> decodedCounts = new ArrayList<>();
    List<WorldInboundSourceFamily> familyOrder =
        WorldDraftTopologyInputGraph.INBOUND_SOURCE_FAMILY_ORDER;
    if (familyCounts == null
        || !familyCounts.isArray()
        || familyCounts.size() != familyOrder.size()) {
      throw invalid("Frozen canonical graph inbound-source family vector is incomplete");
    }
    for (int index = 0; index < familyOrder.size(); index++) {
      JsonNode familyCount = familyCounts.get(index);
      requireFields(
          familyCount,
          Set.of("family", "count"),
          "Frozen canonical graph inbound-source family count");
      var expectedFamily = familyOrder.get(index);
      requireText(familyCount, "family", expectedFamily.name());
      decodedCounts.add(
          new WorldDraftTopologyInputGraph.InboundSourceFamilyCount(
              expectedFamily, intValue(familyCount, "count")));
    }
    try {
      WorldDraftTopologyInputGraph.requireEmptyInboundSourceClosure(
          new WorldDraftTopologyInputGraph.InboundSourceClosureDeclaration(
              intValue(closure, "schemaVersion"), decodedCounts));
    } catch (IllegalArgumentException unsupportedClosure) {
      throw new InvalidLifecycleEvidenceException(
          "Frozen canonical graph inbound-source closure is outside the supported profile",
          unsupportedClosure);
    }
  }

  /**
   * Reads every scoped region row together with its REGION topology identity in this same owner
   * snapshot. The immutable graph's template set and persisted materialization count must match
   * exactly before World exposes the canonical-runtime UUID to operational-label assignments.
   */
  private Map<UUID, UUID> readOperationalRegionAssignments(
      WorldCanonicalInstanceAssociation association,
      Record preparation,
      Set<UUID> expectedRegionTemplates) {
    long worldInstanceId = association.worldInstanceId();
    long tenantKey = association.worldPrepareFields().privateTenantKey();
    long gameInstanceKey = association.worldPrepareFields().privateGameInstanceKey();
    int expectedCount = required(preparation, "region_count", Integer.class);
    if (expectedCount <= 0 || expectedRegionTemplates.size() != expectedCount) {
      throw invalid("Canonical World region count differs from its frozen graph");
    }
    var rows =
        dsl.fetch(
            OPERATIONAL_REGION_ASSIGNMENTS_SQL,
            worldInstanceId,
            worldInstanceId,
            tenantKey,
            gameInstanceKey);
    if (rows.size() != expectedCount) {
      throw invalid("Canonical World REGION materialization has missing or extra retained rows");
    }
    Map<UUID, UUID> assignments = new LinkedHashMap<>();
    Set<UUID> seenTemplates = new HashSet<>();
    Set<UUID> seenOperationalIds = new HashSet<>();
    for (Record row : rows) {
      Long mappingId = row.get("mapping_id", Long.class);
      Long regionRowId = row.get("region_row_id", Long.class);
      if (mappingId == null || regionRowId == null) {
        throw invalid(
            "Canonical World REGION row lacks its exact topology identity or runtime row");
      }
      if (!"REGION".equals(required(row, "mapping_family", String.class))
          || required(row, "mapping_world_instance_id", Long.class) != worldInstanceId
          || !association
              .identity()
              .canonicalGameInstanceId()
              .equals(required(row, "mapping_game_instance_id", UUID.class))
          || required(row, "mapping_runtime_row_id", Long.class).longValue()
              != regionRowId.longValue()
          || required(row, "region_world_instance_id", Long.class) != worldInstanceId
          || required(row, "region_tenant_key", Long.class) != tenantKey
          || required(row, "region_game_instance_key", Long.class) != gameInstanceKey) {
        throw invalid("Canonical World REGION row differs from its exact instance scope");
      }
      UUID templateId = required(row, "mapping_template_id", UUID.class);
      UUID canonicalRegionId = required(row, "canonical_region_instance_id", UUID.class);
      UUID mappedCanonicalRegionId = required(row, "mapping_runtime_identity", UUID.class);
      UUID operationalRegionId = required(row, "operational_region_id", UUID.class);
      if (!expectedRegionTemplates.contains(templateId)
          || !seenTemplates.add(templateId)
          || !canonicalRegionId.equals(mappedCanonicalRegionId)
          || canonicalRegionId.equals(operationalRegionId)
          || !seenOperationalIds.add(operationalRegionId)
          || assignments.putIfAbsent(canonicalRegionId, operationalRegionId) != null) {
        throw invalid("Canonical World REGION assignment is duplicate or differs from its graph");
      }
    }
    if (!seenTemplates.equals(expectedRegionTemplates) || assignments.size() != expectedCount) {
      throw invalid("Canonical World REGION assignments do not completely cover the frozen graph");
    }
    return assignments;
  }

  private void requireOriginalSelector(
      WorldPublishedStartLocationEvidence selector,
      WorldDraftStartLocationEvidence receipt,
      byte[] graphBytes) {
    try {
      WorldCanonicalInstanceStartLocationReadback.requireExactOriginalSelector(
          dsl, selector, receipt, graphBytes);
    } catch (
        WorldCanonicalInstanceStartLocationReadback.InvalidStartLocationReadbackException
            inconsistent) {
      throw new InvalidLifecycleEvidenceException(inconsistent.getMessage(), inconsistent);
    }
  }

  private long requireMappedRoom(
      WorldCanonicalInstanceAssociation association,
      RoomTemplateRef startLocation,
      byte[] selectorBytes) {
    try {
      return WorldCanonicalInstanceStartLocationReadback.requireMappedRoom(
          dsl, association, startLocation, selectorBytes);
    } catch (
        WorldCanonicalInstanceStartLocationReadback.InvalidStartLocationReadbackException
            inconsistent) {
      throw new InvalidLifecycleEvidenceException(inconsistent.getMessage(), inconsistent);
    }
  }

  private Record readLifecycleRow(
      WorldCanonicalInstanceAssociation association,
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      boolean lockLifecycleRow) {
    Record row =
        dsl.fetchOne(
            "SELECT * FROM world_instance WHERE id=?" + (lockLifecycleRow ? " FOR UPDATE" : ""),
            association.worldInstanceId());
    if (row == null
        || required(row, "id", Long.class) != association.worldInstanceId()
        || !request
            .canonicalGameInstanceId()
            .equals(required(row, "canonical_game_instance_id", UUID.class))
        || !request
            .targetNamespace()
            .equals(required(row, "canonical_target_namespace", String.class))
        || !request.canonicalTenantId().equals(required(row, "canonical_tenant_id", UUID.class))
        || !request.worldSlug().equals(required(row, "canonical_world_slug", String.class))
        || !request
            .playableStateNamespaceId()
            .equals(required(row, "playable_state_namespace_id", UUID.class))
        || !association
            .identity()
            .canonicalRealmId()
            .equals(required(row, "canonical_realm_id", UUID.class))
        || association.identity().catalogRevision() != required(row, "catalog_revision", Long.class)
        || !request.playableStateScope().equals(required(row, "playable_state_scope", String.class))
        || request.publicProduction() != required(row, "public_production", Boolean.class)
        || !request
            .controlPlaneRequestId()
            .equals(required(row, "control_plane_request_id", String.class))
        || !association
            .launchBindingOperationId()
            .equals(required(row, "canonical_launch_binding_operation_id", UUID.class))
        || required(row, "tenant_id", Long.class)
            != association.worldPrepareFields().privateTenantKey()
        || required(row, "game_instance_id", Long.class)
            != association.worldPrepareFields().privateGameInstanceKey()
        || required(row, "version_id", Long.class)
            != association.worldPrepareFields().localVersionKey()) {
      throw invalid(
          "Current World lifecycle row differs from its exact canonical owner association");
    }
    long lifecycleEpoch = required(row, "lifecycle_epoch", Long.class);
    long rowVersion = required(row, "row_version", Long.class);
    if (lifecycleEpoch <= 0 || rowVersion < 0) {
      throw invalid("Current World lifecycle row has an invalid epoch or row version");
    }
    return row;
  }

  private static boolean matchesRequest(
      WorldCanonicalInstanceLifecycleEvidence.Request request,
      WorldCanonicalInstanceAssociation association) {
    var identity = association.identity();
    var binding = association.completeLaunchBinding();
    var release = binding.evidence().releaseAttestation();
    return request.canonicalGameInstanceId().equals(identity.canonicalGameInstanceId())
        && request.targetNamespace().equals(identity.targetNamespace())
        && request.canonicalTenantId().equals(identity.canonicalTenantId())
        && request.worldSlug().equals(identity.worldSlug())
        && request.playableStateNamespaceId().equals(identity.playableStateNamespaceId())
        && request.playableStateScope().equals(identity.playableStateScope())
        && request.publicProduction() == identity.publicProduction()
        && request.controlPlaneRequestId().equals(identity.controlPlaneRequestId())
        && request.canonicalVersionId().equals(association.canonicalVersionId())
        && request.expectedDescriptorRequestDigest().equals(binding.descriptor().requestDigest())
        && request.expectedDescriptorResultDigest().equals(binding.descriptor().resultDigest())
        && request.expectedReleaseAttestationDigest().equals(release.evidenceDigest());
  }

  /** The preparation row is retained unchanged; callers only read the parsed tree. */
  private static JsonNode parseInput(String inputJson) {
    return RECENT_INPUTS.get(inputJson, () -> decodeInput(inputJson));
  }

  private static JsonNode decodeInput(String inputJson) {
    try {
      JsonNode input = CLOSED_JSON.readTree(inputJson);
      if (input == null || !input.isObject()) {
        throw invalid("Retained World preparation input must be an object");
      }
      int schemaVersion = intValue(input, "schemaVersion");
      if (schemaVersion != 3 && schemaVersion != 4) {
        throw invalid(
            "Historical preparation input without launch-captured catalog identity cannot produce lifecycle evidence");
      }
      requireFields(
          input,
          schemaVersion == 4
              ? INPUT_FIELDS_WITH_START_LOCATION
              : INPUT_FIELDS_WITHOUT_START_LOCATION,
          "Retained World preparation input");
      if (schemaVersion == 3 && input.has("worldStartLocationEvidenceBase64")) {
        throw invalid("Schema-3 preparation cannot contain start-location evidence");
      }
      if (!CLOSED_JSON.writeValueAsString(input).equals(inputJson)) {
        throw invalid("Retained World preparation input is not in its original closed form");
      }
      return input;
    } catch (tools.jackson.core.JacksonException invalidJson) {
      throw new InvalidLifecycleEvidenceException(
          "Retained World preparation input is not closed JSON", invalidJson);
    }
  }

  private static void requireFields(JsonNode value, Set<String> expected, String label) {
    if (value == null || !value.isObject()) throw invalid(label + " must be an object");
    Set<String> actual = new java.util.HashSet<>();
    value.propertyNames().forEach(actual::add);
    if (!actual.equals(expected)) throw invalid(label + " has missing or unsupported fields");
  }

  private static void requireSourceEvidenceObject(
      JsonNode retained, AuthoredWorldSourceEvidence evidence) {
    JsonNode actual = requiredObject(retained, "sourceEvidence");
    Set<String> fields =
        Set.of(
            "schemaVersion",
            "registrationRequestId",
            "sourceOperationId",
            "requestDigest",
            "canonicalTenantId",
            "tenantSlug",
            "worldSlug",
            "worldDisplayName",
            "sourceGameRowId",
            "sourceGameTenantKey",
            "provenanceKind",
            "evidenceDigest");
    requireFields(actual, fields, "Retained World source evidence");
    requireInteger(actual, "schemaVersion", evidence.schemaVersion());
    requireText(actual, "registrationRequestId", evidence.registrationRequestId().toString());
    requireText(actual, "sourceOperationId", evidence.operationId().toString());
    requireText(actual, "requestDigest", evidence.requestDigest());
    requireText(actual, "canonicalTenantId", evidence.canonicalTenantId().toString());
    requireText(actual, "tenantSlug", evidence.tenantSlug());
    requireText(actual, "worldSlug", evidence.worldSlug());
    requireText(actual, "worldDisplayName", evidence.worldDisplayName());
    requireInteger(actual, "sourceGameRowId", evidence.sourceGameRowId());
    requireText(actual, "sourceGameTenantKey", evidence.sourceGameTenantKey());
    requireText(actual, "provenanceKind", evidence.provenanceKind());
    requireText(actual, "evidenceDigest", evidence.evidenceDigest());
  }

  private static JsonNode requiredObject(JsonNode parent, String field) {
    JsonNode value = parent.get(field);
    if (value == null || !value.isObject()) throw invalid(field + " must be an object");
    return value;
  }

  private static String text(JsonNode parent, String field) {
    JsonNode value = parent == null ? null : parent.get(field);
    if (value == null || !value.isTextual() || value.textValue().isBlank()) {
      throw invalid("Retained World preparation " + field + " is missing");
    }
    return value.textValue();
  }

  private static UUID parseCanonicalUuid(String value, String label) {
    try {
      UUID parsed = UUID.fromString(value);
      if (parsed.equals(new UUID(0L, 0L)) || !parsed.toString().equals(value)) {
        throw invalid(label + " must be a canonical non-nil UUID");
      }
      return parsed;
    } catch (IllegalArgumentException malformed) {
      throw invalid(label + " must be a canonical non-nil UUID");
    }
  }

  private static void requireText(JsonNode parent, String field, String expected) {
    JsonNode value = parent.get(field);
    if (value == null || !value.isTextual() || !expected.equals(value.textValue())) {
      throw invalid("Retained World preparation " + field + " differs from its exact owner input");
    }
  }

  private static void requireBoolean(JsonNode parent, String field, boolean expected) {
    JsonNode value = parent.get(field);
    if (value == null || !value.isBoolean() || expected != value.booleanValue()) {
      throw invalid("Retained World preparation " + field + " differs from its exact owner input");
    }
  }

  private static void requireInteger(JsonNode parent, String field, long expected) {
    JsonNode value = parent.get(field);
    if (value == null
        || !value.isIntegralNumber()
        || !value.canConvertToLong()
        || expected != value.longValue()) {
      throw invalid("Retained World preparation " + field + " differs from its exact owner input");
    }
  }

  private static int intValue(JsonNode parent, String field) {
    JsonNode value = parent.get(field);
    if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
      throw invalid("Retained World preparation " + field + " must be an integer");
    }
    return value.intValue();
  }

  private static String digest(byte[] bytes) {
    return "sha256:" + HexFormat.of().formatHex(sha256(bytes));
  }

  private static String writeClosedEvidenceJson(java.lang.Record value) {
    return RECENT_EVIDENCE_JSON.get(value, () -> encodeEvidence(value));
  }

  private static String encodeEvidence(java.lang.Record value) {
    try {
      return CLOSED_JSON.writeValueAsString(value);
    } catch (tools.jackson.core.JacksonException invalid) {
      throw new InvalidLifecycleEvidenceException(
          "Original World evidence cannot be encoded for exact preparation comparison", invalid);
    }
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 is unavailable", unavailable);
    }
  }

  private static <T> T required(Record row, String field, Class<T> type) {
    return Objects.requireNonNull(row.get(field, type), "Persisted " + field + " is null");
  }

  private static void requireNoActiveTransaction(String label) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(label + " must not join an ambient transaction");
    }
  }

  private void requireReadOnlyRepeatableReadOwnerTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
        || !Integer.valueOf(Connection.TRANSACTION_REPEATABLE_READ)
            .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
      throw new IllegalStateException(
          "World lifecycle read requires a read-only REPEATABLE READ owner transaction");
    }
    Record state =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT current_setting('transaction_isolation') AS isolation, "
                    + "current_setting('transaction_read_only') AS read_only"),
            "World transaction state query returned no row");
    if (!"repeatable read".equals(state.get("isolation", String.class))
        || !"on".equals(state.get("read_only", String.class))) {
      throw new IllegalStateException(
          "World lifecycle read requires a read-only REPEATABLE READ owner transaction");
    }
  }

  private void requireWritableOwnerTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
        || !Integer.valueOf(Connection.TRANSACTION_READ_COMMITTED)
            .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
      throw new IllegalStateException(
          "World activation evidence requires a writable READ COMMITTED owner transaction");
    }
    Record state =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT current_setting('transaction_isolation') AS isolation, "
                    + "current_setting('transaction_read_only') AS read_only"),
            "World transaction state query returned no row");
    String actualIsolation = required(state, "isolation", String.class);
    if (!"read committed".equals(actualIsolation)
        || !"off".equals(required(state, "read_only", String.class))) {
      throw new IllegalStateException(
          "World activation evidence requires a writable READ COMMITTED owner transaction");
    }
  }

  private static InvalidLifecycleEvidenceException invalid(String message) {
    return new InvalidLifecycleEvidenceException(message);
  }

  public static final class InvalidLifecycleEvidenceException extends IllegalStateException {
    public InvalidLifecycleEvidenceException(String message) {
      super(message);
    }

    public InvalidLifecycleEvidenceException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
