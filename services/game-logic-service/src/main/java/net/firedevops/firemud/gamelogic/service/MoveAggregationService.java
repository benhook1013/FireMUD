package net.firedevops.firemud.gamelogic.service;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import net.firedevops.firemud.common.grpc.GrpcAppErrors;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.gamelogic.v1.MoveRequest;
import net.firedevops.firemud.gamelogic.v1.MoveResult;
import net.firedevops.firemud.gamelogic.v1.PlanCanonicalMoveRequest;
import net.firedevops.firemud.gamelogic.v1.PlanCanonicalMoveResponse;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.GetRoomSnapshotRequest;
import net.firedevops.firemud.worldmanagement.v1.GetRoomSnapshotResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomExitSnapshot;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class MoveAggregationService {
  private static final Logger LOG = LoggerFactory.getLogger(MoveAggregationService.class);

  private final WorldManagementServiceGrpc.WorldManagementServiceBlockingStub worldStub;
  private final MeterRegistry meterRegistry;

  /** Plans a directional step with the current route read by the Game Session owner. */
  public PlanCanonicalMoveResponse planCanonical(PlanCanonicalMoveRequest request) {
    var route = request.getRoute();
    var scope = request.getPlayableStateScope();
    if (request.getSchemaVersion() != 1
        || !request.hasRoute()
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getSerializedSize() > 2048
        || route.getSchemaVersion() != 1
        || !route.getUnknownFields().asMap().isEmpty()
        || (scope != PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED
            && scope != PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED)
        || request.getDirection().length() > 32
        || request.getDirection().isBlank()
        || !request.getDirection().equals(route.getDirection())
        || !request.getCharacterUuid().equals(route.getCharacterUuid())
        || !request.getOperationalRegionUuid().equals(route.getOperationalRegionUuid())
        || route.getLifecycleEpoch() <= 0
        || route.getFromRoomInstanceId() <= 0
        || route.getFromLocationVersion() < 0
        || route.getFromLocationVersion() == Long.MAX_VALUE
        || route.getToRoomInstanceId() <= 0
        || route.getFromRoomInstanceId() == route.getToRoomInstanceId()) {
      throw new IllegalArgumentException("An exact canonical movement route is required");
    }
    requireCanonicalUuid(request.getCanonicalTenantUuid());
    requireCanonicalUuid(request.getCanonicalGameInstanceUuid());
    requireCanonicalUuid(request.getPlayableStateNamespaceUuid());
    requireCanonicalUuid(request.getCharacterUuid());
    requireCanonicalUuid(request.getOperationalRegionUuid());
    requireCanonicalUuid(route.getPlacementOperationUuid());
    return PlanCanonicalMoveResponse.newBuilder()
        .setSchemaVersion(1)
        .setToRoomInstanceId(route.getToRoomInstanceId())
        .build();
  }

  private static void requireCanonicalUuid(String value) {
    UUID uuid = UUID.fromString(value);
    if (!uuid.toString().equals(value) || uuid.equals(new UUID(0, 0))) {
      throw new IllegalArgumentException("Expected a non-nil canonical UUID");
    }
  }

  public MoveResult resolve(MoveRequest request) {
    try (GameplayLoggingContext ignored = GameplayLoggingContext.from(request)) {
      MoveResult.Builder builder = MoveResult.newBuilder();
      String direction = normalizeDirection(request.getDirection());
      if (direction.isBlank()) {
        return errorResponse(builder, "INVALID_ARGUMENT", "Direction must not be empty");
      }

      RoomInstanceRef currentRoom;
      try {
        currentRoom = RuntimeRoomInstanceRefs.requireCanonical(request.getRoomInstance());
      } catch (IllegalArgumentException ex) {
        return errorResponse(builder, "INVALID_ARGUMENT", ex.getMessage());
      }
      String resolvedTenantId = resolveTenantId(request);
      RoomSnapshot snapshot;
      try {
        GetRoomSnapshotResponse response =
            worldStub.getRoomSnapshot(
                GetRoomSnapshotRequest.newBuilder()
                    .setTenantId(resolvedTenantId)
                    .setRoomInstance(currentRoom)
                    .setPreferredLocale(request.getPreferredLocale())
                    .setSessionAttestation(request.getSessionAttestation())
                    .build());
        if (response.hasError()) {
          return errorResponse(builder, response.getError(), "WorldManagementService");
        }
        snapshot = response.getSnapshot();
      } catch (StatusRuntimeException ex) {
        LOG.warn("WorldManagementService unavailable for MOVE request", ex);
        return errorResponse(builder, ex, "WorldManagementService");
      }

      if (StringUtils.hasText(snapshot.getTenantId())
          && !resolvedTenantId.equals(snapshot.getTenantId())) {
        return errorResponse(
            builder,
            "WORLD_UNAVAILABLE",
            "WorldManagementService returned a snapshot for a different tenant");
      }

      String destinationGameInstanceId = resolveGameInstanceId(request, snapshot);
      if (!StringUtils.hasText(destinationGameInstanceId)) {
        return errorResponse(
            builder,
            "WORLD_UNAVAILABLE",
            "WorldManagementService: destination room_instance.game_instance_id must not be empty");
      }
      if (StringUtils.hasText(currentRoom.getGameInstanceId())
          && !currentRoom.getGameInstanceId().equals(destinationGameInstanceId)) {
        return errorResponse(
            builder,
            "WORLD_UNAVAILABLE",
            "WorldManagementService returned a snapshot for a different game instance");
      }

      Optional<RoomExitSnapshot> maybeExit = findExit(snapshot, direction);
      if (maybeExit.isEmpty()) {
        return errorResponse(
            builder,
            "INVALID_EXIT",
            "No exit " + direction + " from room " + currentRoom.getRoomInstanceId());
      }

      try {
        RoomInstanceRef destinationRoom =
            RuntimeRoomInstanceRefs.requireCanonical(
                RoomInstanceRef.newBuilder()
                    .setTenantId(resolvedTenantId)
                    .setGameInstanceId(destinationGameInstanceId)
                    .setRoomInstanceId(maybeExit.get().getTargetRoomInstanceId())
                    .build());
        return builder.setSuccess(true).setDestinationRoomInstance(destinationRoom).build();
      } catch (IllegalArgumentException ex) {
        LOG.warn("WorldManagementService returned an invalid MOVE destination", ex);
        return errorResponse(
            builder, "WORLD_UNAVAILABLE", "WorldManagementService: " + ex.getMessage());
      }
    }
  }

  private Optional<RoomExitSnapshot> findExit(RoomSnapshot snapshot, String direction) {
    return snapshot.getExitsList().stream()
        .filter(exit -> direction.equals(normalizeDirection(exit.getDirection())))
        .findFirst();
  }

  private String normalizeDirection(String direction) {
    return direction == null ? "" : direction.trim().toUpperCase(Locale.ROOT);
  }

  private String resolveTenantId(MoveRequest request) {
    if (request.hasRoomInstance() && !request.getRoomInstance().getTenantId().isBlank()) {
      return request.getRoomInstance().getTenantId();
    }
    return request.getTenantId();
  }

  private String resolveGameInstanceId(MoveRequest request, RoomSnapshot snapshot) {
    if (StringUtils.hasText(snapshot.getGameInstanceId())) {
      return snapshot.getGameInstanceId();
    }
    if (request.hasRoomInstance()
        && StringUtils.hasText(request.getRoomInstance().getGameInstanceId())) {
      return request.getRoomInstance().getGameInstanceId();
    }
    return "";
  }

  private MoveResult errorResponse(MoveResult.Builder builder, String code, String message) {
    ErrorDetail detail = GrpcAppErrors.error(meterRegistry, LOG, "ResolveMove", code, message);
    return builder.setSuccess(false).setError(detail).build();
  }

  private MoveResult errorResponse(
      MoveResult.Builder builder, StatusRuntimeException ex, String source) {
    String code = mapStatusCode(ex);
    String description =
        Optional.ofNullable(ex.getStatus().getDescription())
            .filter(s -> !s.isBlank())
            .orElse("unreachable");
    return errorResponse(builder, code, source + ": " + description);
  }

  private MoveResult errorResponse(MoveResult.Builder builder, ErrorDetail detail, String source) {
    String code = mapAppCode(detail.getCode());
    String message =
        Optional.ofNullable(detail.getMessage()).filter(s -> !s.isBlank()).orElse("unreachable");
    return errorResponse(builder, code, source + ": " + message);
  }

  private String mapAppCode(String code) {
    return mapAppCode(code, null);
  }

  private String mapAppCode(String code, String description) {
    String normalized = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "NOT_FOUND" -> "ROOM_NOT_FOUND";
      case "UNAVAILABLE" ->
          description != null && description.contains("EntityManagement")
              ? "ENTITY_UNAVAILABLE"
              : "WORLD_UNAVAILABLE";
      case "DEADLINE_EXCEEDED" -> "WORLD_UNAVAILABLE";
      case "PERMISSION_DENIED" -> "NOT_AUTHORIZED";
      default -> normalized.isBlank() ? "MOVE_UNAVAILABLE" : normalized;
    };
  }

  private String mapStatusCode(StatusRuntimeException ex) {
    Status.Code code = ex.getStatus().getCode();
    String description = Optional.ofNullable(ex.getStatus().getDescription()).orElse("");
    return mapAppCode(code.name(), description);
  }
}
