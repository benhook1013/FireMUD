package net.firedevops.firemud.gamesession.repository;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Frozen one-operation command plan for a same-region World MOVE. */
record CanonicalMovementPlan(
    UUID tenantId,
    UUID gameInstanceId,
    UUID namespaceId,
    String playableStateScope,
    UUID characterId,
    UUID regionId,
    long regionEpoch,
    long executorFence,
    String commandId,
    long fromRoomId,
    long fromLocationVersion,
    long toRoomId) {
  static final int MANIFEST_VERSION = 1;
  static final String SERIALIZER = "firemud/world-move-plan/be-v1";
  static final int PLAN_ORDINAL = 0;
  private static final UUID NIL = new UUID(0, 0);

  CanonicalMovementPlan {
    for (UUID id : List.of(tenantId, gameInstanceId, namespaceId, characterId, regionId)) {
      if (NIL.equals(id)) {
        throw new IllegalArgumentException("Movement requires a complete canonical identity");
      }
    }
    if (!"SHARED".equals(playableStateScope) && !"ISOLATED".equals(playableStateScope)) {
      throw new IllegalArgumentException("Invalid movement scope");
    }
    Objects.requireNonNull(commandId, "commandId");
    if (!commandId.matches("[A-Za-z0-9_-]{1,64}")) {
      throw new IllegalArgumentException("Invalid movement command identity");
    }
    if (regionEpoch <= 0
        || executorFence <= 0
        || fromRoomId <= 0
        || toRoomId <= 0
        || fromRoomId == toRoomId
        || fromLocationVersion < 0
        || fromLocationVersion == Long.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid movement timeline or room");
    }
  }

  byte[] bytes() {
    byte[] serializer = SERIALIZER.getBytes(StandardCharsets.US_ASCII);
    byte[] command = commandId.getBytes(StandardCharsets.US_ASCII);
    // Big-endian integers and UUID halves. Text is length-prefixed. Scope is a fixed discriminator.
    var bytes =
        ByteBuffer.allocate(
            4 * Integer.BYTES + serializer.length + command.length + 15 * Long.BYTES + 1);
    bytes.putInt(serializer.length).put(serializer);
    bytes.putInt(MANIFEST_VERSION).putInt(PLAN_ORDINAL);
    bytes.putInt(command.length).put(command);
    for (UUID id : List.of(tenantId, gameInstanceId, namespaceId, characterId, regionId)) {
      bytes.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }
    bytes.put((byte) ("SHARED".equals(playableStateScope) ? 1 : 2));
    bytes.putLong(regionEpoch).putLong(executorFence);
    bytes.putLong(fromRoomId).putLong(fromLocationVersion).putLong(toRoomId);
    return bytes.array();
  }

  String digest() {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes()));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }
}
