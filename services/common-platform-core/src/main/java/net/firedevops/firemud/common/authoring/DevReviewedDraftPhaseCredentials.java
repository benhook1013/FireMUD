package net.firedevops.firemud.common.authoring;

import io.grpc.CallCredentials;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.SecurityLevel;
import io.grpc.Status;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;

/**
 * Account-to-Game-Design metadata for one playable-dev Draft phase. The creator credential is bound
 * to one method, operation, and request digest, so a commit credential cannot start another phase.
 * It is separate from {@link AccountOriginalDraftOrderCredentials}, which only travels back to
 * Account. Never log metadata: its wire form contains the secret.
 */
public final class DevReviewedDraftPhaseCredentials {
  private static final String SCHEMA = "playable-dev-reviewed-draft-phase-credential/v1";
  private static final int MAX_BYTES =
      AccountOriginalDraftOrderGrpcCodec.MAX_CREDENTIAL_BYTES + 1024;

  /** Base64 metadata plus ordinary gRPC and tracing headers. */
  public static final int MAX_METADATA_BYTES = ((MAX_BYTES + 2) / 3) * 4 + 8192;

  public static final Context.Key<Credential> CONTEXT_KEY =
      Context.key("playable-dev-reviewed-draft-phase-credential");
  public static final Metadata.Key<Credential> HEADER =
      Metadata.Key.of(
          "firemud-dev-reviewed-draft-phase-bin",
          new Metadata.BinaryMarshaller<>() {
            @Override
            public byte[] toBytes(Credential value) {
              return value.encoded();
            }

            // Validation waits until the receiver has authenticated its workload peer.
            @Override
            public Credential parseBytes(byte[] serialized) {
              return new Credential(serialized.clone(), null, null, null, null);
            }
          });

  private DevReviewedDraftPhaseCredentials() {}

  public static final class Credential {
    private final byte[] received;
    private final String method;
    private final UUID operationId;
    private final String requestDigest;
    private final String creatorCredential;

    private Credential(
        byte[] received,
        String method,
        UUID operationId,
        String requestDigest,
        String creatorCredential) {
      this.received = received;
      this.method = method;
      this.operationId = operationId;
      this.requestDigest = requestDigest;
      this.creatorCredential = creatorCredential;
    }

    private static Credential of(
        String method, UUID operationId, String requestDigest, String creatorCredential) {
      if (method == null
          || method.isEmpty()
          || operationId == null
          || operationId.equals(new UUID(0L, 0L))
          || !GameTenantCreationDigest.isDigest(requestDigest)) throw invalid();
      AccountOriginalDraftOrderCredentials.Credential.of(creatorCredential);
      return new Credential(null, method, operationId, requestDigest, creatorCredential);
    }

    private byte[] encoded() {
      if (received != null) return received.clone();
      var out = new ByteArrayOutputStream();
      for (String value :
          new String[] {SCHEMA, method, operationId.toString(), requestDigest, creatorCredential})
        DraftAuthorizationFenceBinding.frame(out, value.getBytes(StandardCharsets.UTF_8));
      return out.toByteArray();
    }

    private Credential decoded() {
      if (received == null) return this;
      if (received.length == 0 || received.length > MAX_BYTES) throw invalid();
      try {
        var reader = new DraftAuthorizationFenceBinding.FrameReader(received);
        if (!SCHEMA.equals(reader.text())) throw invalid();
        var result =
            of(
                reader.text(),
                WorldAuthoredVersionIdentityEvidence.parseUuid(reader.text()),
                reader.text(),
                reader.text());
        reader.requireEnd();
        return result;
      } catch (RuntimeException malformed) {
        // Never attach the cause: a parser message could repeat part of the secret.
        throw invalid();
      }
    }

    /** Releases the creator credential only for the exact phase it was bound to. */
    public String creatorCredentialFor(
        MethodDescriptor<?, ?> called, UUID operation, String digest) {
      if (received != null
          || !method.equals(called.getFullMethodName())
          || !operationId.equals(operation)
          || !requestDigest.equals(digest)) throw invalid();
      return creatorCredential;
    }

    @Override
    public String toString() {
      return "DevReviewedDraftPhaseCredential[redacted]";
    }
  }

  /** Only after authenticating the exact playable-dev Account peer. */
  public static Credential readAuthenticated(Metadata headers, MethodDescriptor<?, ?> called) {
    var values = headers.getAll(HEADER);
    if (values == null) throw invalid();
    var iterator = values.iterator();
    if (!iterator.hasNext()) throw invalid();
    var credential = iterator.next().decoded();
    if (iterator.hasNext() || !credential.method.equals(called.getFullMethodName()))
      throw invalid();
    return credential;
  }

  public static CallCredentials forCall(
      MethodDescriptor<?, ?> method,
      UUID operationId,
      String requestDigest,
      String creatorCredential) {
    var credential =
        Credential.of(
            Objects.requireNonNull(method).getFullMethodName(),
            operationId,
            requestDigest,
            creatorCredential);
    return new CallCredentials() {
      @Override
      public void applyRequestMetadata(
          RequestInfo info, Executor executor, MetadataApplier applier) {
        if (info.getSecurityLevel() != SecurityLevel.PRIVACY_AND_INTEGRITY
            || !credential.method.equals(info.getMethodDescriptor().getFullMethodName())) {
          applier.fail(
              Status.UNAUTHENTICATED.withDescription("Protected reviewed Draft phase required"));
          return;
        }
        var headers = new Metadata();
        headers.put(HEADER, credential);
        applier.apply(headers);
      }

      @Override
      public String toString() {
        return "DevReviewedDraftPhaseCallCredentials[redacted]";
      }
    };
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Invalid reviewed Draft phase credential");
  }
}
