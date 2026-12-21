package net.firedevops.firemud.recovery.journal;

import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.Operation;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.Scope;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.TypedEffect;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/** Stable JSON and digest encoding for the operation-owned immutable tuples. */
@Component
public final class InitialGameplayReleaseTupleCodec {
  private static final int MAX_EVIDENCE_JSON_BYTES = 4 * 1024 * 1024;
  private final ObjectMapper objectMapper;
  private final tools.jackson.databind.ObjectWriter digestMapper;

  public InitialGameplayReleaseTupleCodec() {
    // Retained payloads and digests use the journal schema independently of Spring JSON settings.
    this.objectMapper =
        JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .withCoercionConfig(
                LogicalType.Integer,
                config -> config.setCoercion(CoercionInputShape.String, CoercionAction.Fail))
            .withCoercionConfig(
                LogicalType.Textual,
                config ->
                    config
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();
    this.digestMapper = this.objectMapper.writer().with(JsonWriteFeature.WRITE_NUMBERS_AS_STRINGS);
  }

  public String toJson(Object value) {
    try {
      return objectMapper.writeValueAsString(value);
    } catch (JacksonException exception) {
      throw new IllegalStateException("Unable to encode initial gameplay release tuple", exception);
    }
  }

  /** Bounds newly supplied owner evidence before materializing its canonical digest input. */
  public void requireBoundedEvidence(
      InitialGameplayReleaseModel.InitialGameplayReleaseEvidence evidence) {
    var sizeGuard = new EvidenceSizeGuard();
    try {
      objectMapper.writeValue(sizeGuard, evidence);
    } catch (JacksonException failure) {
      if (sizeGuard.exceeded) {
        throw new IllegalArgumentException(
            "Initial gameplay release evidence exceeds 4 MiB of JSON");
      }
      throw new IllegalArgumentException(
          "Unable to encode initial gameplay release evidence", failure);
    }
  }

  private static final class EvidenceSizeGuard extends OutputStream {
    private int remaining = MAX_EVIDENCE_JSON_BYTES;
    private boolean exceeded;

    @Override
    public void write(int value) throws IOException {
      countBytes(1);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      countBytes(length);
    }

    private void countBytes(int length) throws IOException {
      if (length > remaining) {
        exceeded = true;
        throw new IOException("Recovery evidence size exceeded");
      }
      remaining -= length;
    }
  }

  public String digest(Object value) {
    final byte[] canonical;
    try {
      // Digest encoding preserves full-width integer identities instead of JCS binary64 rounding.
      canonical =
          Rfc8785CanonicalJson.canonicalizeStrictUtf8(
              digestMapper.writeValueAsString(
                  new DigestTuple("initial-gameplay-release-tuple/v2", value)));
    } catch (IOException exception) {
      throw new IllegalArgumentException(
          "Initial gameplay release tuple is not canonical JSON", exception);
    }
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private record DigestTuple(String schema, Object value) {}

  public void requireEffectMatchesOperation(TypedEffect effect, Operation operation) {
    if (!effect.scope().equals(operation.scope())
        || !effect.maintenanceLockIdentity().equals(operation.maintenanceLockIdentity())
        || operation.evidence() == null
        || !effect.evidenceIdentity().equals(operation.evidence().evidenceIdentity())
        || !effect.operationTupleDigest().equals(operationTupleDigest(operation))) {
      throw new InitialGameplayReleaseConflictException(
          "IDEMPOTENCY_CONFLICT: retained effect does not match the operation-owned tuple");
    }
  }

  public String operationTupleDigest(Operation operation) {
    return operationTupleDigest(
        operation.scope(), operation.maintenanceLockIdentity(), operation.evidence());
  }

  public String operationTupleDigest(
      Scope scope,
      java.util.UUID maintenanceLockIdentity,
      InitialGameplayReleaseModel.InitialGameplayReleaseEvidence evidence) {
    return digest(new OperationProofTuple(scope, maintenanceLockIdentity, evidence));
  }

  public record OperationProofTuple(
      Scope scope,
      java.util.UUID maintenanceLockIdentity,
      InitialGameplayReleaseModel.InitialGameplayReleaseEvidence evidence) {
    @Override
    public String toString() {
      return "OperationProofTuple[scope="
          + scope
          + ", maintenanceLockIdentity=<redacted>, evidence="
          + evidence
          + "]";
    }
  }

  public Scope readScope(String json) {
    return readCanonical(json, Scope.class, "initial gameplay release scope");
  }

  public InitialGameplayReleaseModel.PeerStorageBinding readPeerStorageBinding(String json) {
    return readCanonical(
        json, InitialGameplayReleaseModel.PeerStorageBinding.class, "peer/storage binding");
  }

  public InitialGameplayReleaseModel.InitialGameplayReleaseEvidence readEvidence(String json) {
    return readCanonical(
        json,
        InitialGameplayReleaseModel.InitialGameplayReleaseEvidence.class,
        "initial gameplay release evidence");
  }

  InitialGameplayReleaseModel.PublicTransitionTuple readPublicTransition(String json) {
    return readCanonical(
        json, InitialGameplayReleaseModel.PublicTransitionTuple.class, "public transition");
  }

  private <T> T readCanonical(String json, Class<T> type, String label) {
    try {
      JsonNode persisted = objectMapper.readTree(json);
      T value = objectMapper.treeToValue(persisted, type);
      if (value == null || !hasCanonicalJsonShape(persisted, value)) {
        throw new IllegalStateException("Persisted " + label + " has a noncanonical shape");
      }
      return value;
    } catch (JacksonException exception) {
      throw new IllegalStateException("Unable to read persisted " + label, exception);
    }
  }

  private boolean hasCanonicalJsonShape(JsonNode persisted, Object value) {
    // JSONB does not preserve property order. Compare the writer's JSON value types and contents.
    return persisted.equals(objectMapper.readTree(toJson(value)));
  }

  InitialGameplayReleaseModel.EffectReadback readEffectReadback(String json) {
    try {
      JsonNode persisted = objectMapper.readTree(json);
      JsonNode identity = persisted == null ? null : persisted.get("readbackIdentity");
      if (identity == null || !identity.isTextual()) {
        throw new IllegalStateException("Persisted effect readback identity must be text");
      }
      var readback =
          objectMapper.treeToValue(persisted, InitialGameplayReleaseModel.EffectReadback.class);
      if (readback == null) {
        throw new IllegalStateException("Persisted initial gameplay release readback is null");
      }
      if (!hasCanonicalJsonShape(persisted, readback)) {
        throw new IllegalStateException(
            "Persisted initial gameplay release readback has a noncanonical shape");
      }
      return readback;
    } catch (JacksonException exception) {
      throw new IllegalStateException(
          "Unable to read persisted initial gameplay release effect readback", exception);
    }
  }

  public TypedEffect readEffect(String kind, String json) {
    if (InitialGameplayReleaseModel.EffectKind.PREPARE_PLAYABLE_STATE_FENCED
        == InitialGameplayReleaseModel.EffectKind.fromDatabaseValue(kind)) {
      return readCanonical(
          json,
          InitialGameplayReleaseModel.PreparePlayableStateFencedEffect.class,
          "initial gameplay release effect");
    }
    return readCanonical(
        json,
        InitialGameplayReleaseModel.CommitOwnerAuthorizedHandoffEffect.class,
        "initial gameplay release effect");
  }
}
