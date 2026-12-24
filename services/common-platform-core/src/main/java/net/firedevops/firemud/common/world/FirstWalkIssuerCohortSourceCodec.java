package net.firedevops.firemud.common.world;

import com.google.protobuf.ByteString;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortResponse;
import tools.jackson.databind.JsonNode;

/** Closed mapping for the issuer cohort retained by World's current first-walk registration. */
public final class FirstWalkIssuerCohortSourceCodec {
  public static final String ISSUER = WorldFirstWalkIssuerCohort.ISSUER;
  public static final int MAX_REQUEST_WIRE_BYTES = 1024;
  public static final int MAX_RESPONSE_WIRE_BYTES =
      WorldFirstWalkIssuerCohort.MAX_CANONICAL_BYTES + 1024;

  private FirstWalkIssuerCohortSourceCodec() {}

  /** One read of the cohort under exactly this registration; another current one refuses. */
  public record Request(UUID correlationId, Identity identity) {
    public Request {
      FirstWalkInstanceSourceCodec.requireNonNil(correlationId);
      Objects.requireNonNull(identity, "identity");
    }
  }

  /** The exact retained cohort bytes, their digest and the registration they belong to. */
  public record Result(Request request, byte[] cohortBytes, String cohortDigest) {
    public Result {
      Objects.requireNonNull(request, "request");
      cohortBytes = Objects.requireNonNull(cohortBytes, "cohortBytes").clone();
      if (!digest(cohortBytes).equals(cohortDigest)) {
        throw new IllegalArgumentException("First-walk issuer cohort digest differs");
      }
      WorldFirstWalkIssuerCohort.requireScope(
          WorldFirstWalkIssuerCohort.parse(cohortBytes), request.identity());
    }

    @Override
    public byte[] cohortBytes() {
      return cohortBytes.clone();
    }

    /** A fresh, already validated view of the closed cohort. */
    public JsonNode cohort() {
      return WorldFirstWalkIssuerCohort.parse(cohortBytes);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Result result
          && request.equals(result.request)
          && cohortDigest.equals(result.cohortDigest);
    }

    @Override
    public int hashCode() {
      return Objects.hash(request, cohortDigest);
    }

    @Override
    public String toString() {
      return "FirstWalkIssuerCohort[" + request.identity() + ", " + cohortDigest + "]";
    }
  }

  public static String digest(byte[] bytes) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static ReadCurrentFirstWalkIssuerCohortRequest toRequest(Request request) {
    return ReadCurrentFirstWalkIssuerCohortRequest.newBuilder()
        .setCorrelationId(request.correlationId().toString())
        .setExpectedRegistration(FirstWalkInstanceSourceCodec.toWire(request.identity()))
        .build();
  }

  static ReadCurrentFirstWalkIssuerCohortRequest toCurrentRequest(UUID correlationId) {
    return ReadCurrentFirstWalkIssuerCohortRequest.newBuilder()
        .setCorrelationId(FirstWalkInstanceSourceCodec.requireNonNil(correlationId).toString())
        .build();
  }

  /**
   * Receiver side: answers with the current registration, refusing when the caller expected another
   * one.
   */
  public static ReadCurrentFirstWalkIssuerCohortResponse respond(
      ReadCurrentFirstWalkIssuerCohortRequest wire, Identity current, byte[] cohortBytes) {
    UUID correlation = requireRequest(wire);
    if (wire.hasExpectedRegistration()
        && !current.equals(FirstWalkInstanceSourceCodec.fromWire(wire.getExpectedRegistration()))) {
      throw new IllegalStateException("Expected first-walk registration is not current");
    }
    var result = new Result(new Request(correlation, current), cohortBytes, digest(cohortBytes));
    return ReadCurrentFirstWalkIssuerCohortResponse.newBuilder()
        .setCorrelationId(correlation.toString())
        .setRegistration(FirstWalkInstanceSourceCodec.toWire(current))
        .setCanonicalCohortBytes(ByteString.copyFrom(result.cohortBytes()))
        .setCohortDigest(result.cohortDigest())
        .build();
  }

  /** Receiver side: closed request validation before any owner read. */
  public static UUID requireRequest(ReadCurrentFirstWalkIssuerCohortRequest wire) {
    FirstWalkInstanceSourceCodec.requireKnown(wire, MAX_REQUEST_WIRE_BYTES);
    if (wire.hasExpectedRegistration()) {
      FirstWalkInstanceSourceCodec.fromWire(wire.getExpectedRegistration());
    }
    return FirstWalkInstanceSourceCodec.uuid(wire.getCorrelationId());
  }

  static Result fromResponse(
      ReadCurrentFirstWalkIssuerCohortRequest request,
      ReadCurrentFirstWalkIssuerCohortResponse wire) {
    FirstWalkInstanceSourceCodec.requireKnown(wire, MAX_RESPONSE_WIRE_BYTES);
    if (!request.getCorrelationId().equals(wire.getCorrelationId())
        || !wire.hasRegistration()
        || (request.hasExpectedRegistration()
            && !request.getExpectedRegistration().equals(wire.getRegistration()))) {
      throw new IllegalArgumentException("First-walk issuer cohort differs from its exact request");
    }
    return new Result(
        new Request(
            FirstWalkInstanceSourceCodec.uuid(wire.getCorrelationId()),
            FirstWalkInstanceSourceCodec.fromWire(wire.getRegistration())),
        wire.getCanonicalCohortBytes().toByteArray(),
        wire.getCohortDigest());
  }
}
