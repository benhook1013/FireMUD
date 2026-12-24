package net.firedevops.firemud.common.authoring;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Exact developer operator action; never an authorization, credential, or fixture capability. */
public record DevOperatorAction(
    Kind kind,
    UUID operatorOperationId,
    UUID targetOperationId,
    UUID tenantCreationOperationId,
    UUID tenantId,
    UUID actorAccountId,
    UUID targetAccountId,
    UUID targetVersionId,
    String tenantCreationReceiptDigest,
    String requestDigest,
    int schemaVersion) {
  public DevOperatorAction(
      Kind kind,
      UUID operatorOperationId,
      UUID targetOperationId,
      UUID tenantCreationOperationId,
      UUID tenantId,
      UUID actorAccountId,
      UUID targetAccountId,
      UUID targetVersionId,
      String tenantCreationReceiptDigest,
      String requestDigest) {
    this(
        kind,
        operatorOperationId,
        targetOperationId,
        tenantCreationOperationId,
        tenantId,
        actorAccountId,
        targetAccountId,
        targetVersionId,
        tenantCreationReceiptDigest,
        requestDigest,
        1);
  }

  public static final String NAMESPACE = "playable-dev";
  private static final UUID NIL = new UUID(0L, 0L);

  public enum Kind {
    CREATE_DRAFT("game-design-service"),
    ASSIGN_PRESEEDED("entity-management-service"),
    LAUNCH_FIRST_WALK("game-session-service");

    private final String targetService;

    Kind(String targetService) {
      this.targetService = targetService;
    }

    public String targetService() {
      return targetService;
    }
  }

  public DevOperatorAction {
    Objects.requireNonNull(kind);
    if (schemaVersion != 1 && (schemaVersion != 2 || kind != Kind.CREATE_DRAFT)) throw invalid();
    for (UUID id :
        List.of(
            operatorOperationId,
            targetOperationId,
            tenantCreationOperationId,
            tenantId,
            actorAccountId)) requireId(id);
    if (operatorOperationId.equals(targetOperationId)) throw invalid();
    if (kind == Kind.CREATE_DRAFT) {
      if (targetAccountId != null || targetVersionId != null) throw invalid();
    } else {
      if (kind == Kind.LAUNCH_FIRST_WALK) {
        if (targetAccountId != null) throw invalid();
      } else {
        requireId(targetAccountId);
      }
      requireId(targetVersionId);
    }
    requireDigest(tenantCreationReceiptDigest);
    requireDigest(requestDigest);
  }

  /** Shared explicit deployment-policy discriminator; never a request-supplied authorization. */
  public static boolean enabledInNamespace(boolean enabled, String configuredNamespace) {
    return enabled && NAMESPACE.equals(configuredNamespace);
  }

  public byte[] canonicalBytes() {
    return frame(
        "firemud/dev-operator-action/v" + schemaVersion,
        NAMESPACE,
        kind.name(),
        operatorOperationId.toString(),
        targetOperationId.toString(),
        tenantCreationOperationId.toString(),
        tenantId.toString(),
        actorAccountId.toString(),
        targetAccountId == null ? "-" : targetAccountId.toString(),
        targetVersionId == null ? "-" : targetVersionId.toString(),
        tenantCreationReceiptDigest,
        requestDigest);
  }

  public String digest() {
    return sha256(canonicalBytes());
  }

  public void requireRequestBytes(byte[] canonicalRequest) {
    if (canonicalRequest == null
        || canonicalRequest.length == 0
        || canonicalRequest.length > 128 * 1024
        || !requestDigest.equals(sha256(canonicalRequest))) {
      throw invalid();
    }
  }

  public static String sha256(byte[] bytes) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  static byte[] frame(String... parts) {
    return (String.join("\n", parts) + "\n").getBytes(StandardCharsets.US_ASCII);
  }

  static void requireId(UUID id) {
    if (id == null || NIL.equals(id)) throw invalid();
  }

  static void requireDigest(String digest) {
    if (digest == null || !digest.matches("sha256:[0-9a-f]{64}")) throw invalid();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact developer operator action required");
  }
}
