package net.firedevops.firemud.common.world;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence.Request;
import net.firedevops.firemud.worldmanagement.v1.FirstWalkRegistrationIdentity;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkInstanceResponse;

/**
 * Closed mapping for World's first-walk currentness read of one exact instance. The values prove
 * nothing by themselves; the pinned World connection is what authenticates them.
 */
public final class FirstWalkInstanceSourceCodec {
  public static final String NAMESPACE = "playable-dev";
  public static final int MAX_REQUEST_WIRE_BYTES = 8 * 1024;
  public static final int MAX_RESPONSE_WIRE_BYTES = 4 * 1024 * 1024;
  private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
  private static final Pattern GENERATION = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

  private FirstWalkInstanceSourceCodec() {}

  /** One World first-walk registration: its revision, exact retained bytes and install scope. */
  public record Identity(
      long revision, String digest, UUID clusterUid, UUID namespaceUid, String generation) {
    public Identity {
      if (revision <= 0) {
        throw new IllegalArgumentException("Positive first-walk registration revision required");
      }
      requireDigest(digest);
      requireNonNil(clusterUid);
      requireNonNil(namespaceUid);
      requireGeneration(generation);
    }
  }

  /** The exact lifecycle and the registration that was current in the same World snapshot. */
  public record Result(WorldCanonicalInstanceLifecycleEvidence lifecycle, Identity identity) {
    public Result {
      Objects.requireNonNull(lifecycle, "lifecycle");
      Objects.requireNonNull(identity, "identity");
      if (!NAMESPACE.equals(lifecycle.request().targetNamespace())) {
        throw new IllegalArgumentException("First-walk source exists only in playable-dev");
      }
    }

    /** Refuses any state other than ACTIVE; PREPARING is returned to launch callers only. */
    public Result requireActive() {
      if (!"ACTIVE".equals(lifecycle.lifecycleStatus())) {
        throw new IllegalStateException("First-walk World instance is not ACTIVE");
      }
      return this;
    }
  }

  public static ReadCurrentFirstWalkInstanceRequest toRequest(Request request) {
    requireNamespace(request);
    return ReadCurrentFirstWalkInstanceRequest.newBuilder()
        .setCanonicalLifecycleRequestBytes(ByteString.copyFrom(request.canonicalBytes()))
        .build();
  }

  public static Request fromRequest(ReadCurrentFirstWalkInstanceRequest wire) {
    requireKnown(wire, MAX_REQUEST_WIRE_BYTES);
    if (wire.getCanonicalLifecycleRequestBytes().isEmpty()) throw invalid();
    var request = Request.fromStored(wire.getCanonicalLifecycleRequestBytes().toByteArray());
    requireNamespace(request);
    return request;
  }

  public static ReadCurrentFirstWalkInstanceResponse toResponse(Request request, Result result) {
    if (!request.equals(result.lifecycle().request())) {
      throw new IllegalArgumentException("First-walk lifecycle differs from its exact request");
    }
    var response =
        ReadCurrentFirstWalkInstanceResponse.newBuilder()
            .setCanonicalLifecycleEvidenceBytes(
                ByteString.copyFrom(result.lifecycle().canonicalBytes()))
            .setRegistration(toWire(result.identity()))
            .build();
    if (response.getSerializedSize() > MAX_RESPONSE_WIRE_BYTES) {
      throw new IllegalStateException("First-walk lifecycle exceeds its response limit");
    }
    return response;
  }

  public static Result fromResponse(Request request, ReadCurrentFirstWalkInstanceResponse wire) {
    Objects.requireNonNull(request, "request");
    requireKnown(wire, MAX_RESPONSE_WIRE_BYTES);
    if (wire.getCanonicalLifecycleEvidenceBytes().isEmpty() || !wire.hasRegistration()) {
      throw invalid();
    }
    var lifecycle =
        WorldCanonicalInstanceLifecycleEvidence.fromStored(
            wire.getCanonicalLifecycleEvidenceBytes().toByteArray());
    if (!request.equals(lifecycle.request())) {
      throw new IllegalArgumentException("First-walk response changed the exact read request");
    }
    return new Result(lifecycle, fromWire(wire.getRegistration()));
  }

  public static FirstWalkRegistrationIdentity toWire(Identity identity) {
    return FirstWalkRegistrationIdentity.newBuilder()
        .setRevision(identity.revision())
        .setArtifactDigest(identity.digest())
        .setClusterUid(identity.clusterUid().toString())
        .setNamespaceUid(identity.namespaceUid().toString())
        .setGeneration(identity.generation())
        .build();
  }

  public static Identity fromWire(FirstWalkRegistrationIdentity wire) {
    requireKnown(wire, MAX_REQUEST_WIRE_BYTES);
    return new Identity(
        wire.getRevision(),
        wire.getArtifactDigest(),
        uuid(wire.getClusterUid()),
        uuid(wire.getNamespaceUid()),
        wire.getGeneration());
  }

  static UUID uuid(String text) {
    try {
      UUID value = UUID.fromString(text);
      if (!value.toString().equals(text)) throw invalid();
      return requireNonNil(value);
    } catch (IllegalArgumentException malformed) {
      throw invalid();
    }
  }

  static UUID requireNonNil(UUID value) {
    if (value == null || value.equals(new UUID(0, 0))) throw invalid();
    return value;
  }

  static String requireDigest(String value) {
    if (value == null || !DIGEST.matcher(value).matches()) throw invalid();
    return value;
  }

  static String requireGeneration(String value) {
    if (value == null || !GENERATION.matcher(value).matches()) throw invalid();
    return value;
  }

  static void requireKnown(Message wire, int maximumBytes) {
    if (wire.getSerializedSize() > maximumBytes || !wire.getUnknownFields().asMap().isEmpty()) {
      throw invalid();
    }
  }

  private static void requireNamespace(Request request) {
    if (!NAMESPACE.equals(request.targetNamespace())) {
      throw new IllegalArgumentException("First-walk source exists only in playable-dev");
    }
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact first-walk registration values required");
  }
}
