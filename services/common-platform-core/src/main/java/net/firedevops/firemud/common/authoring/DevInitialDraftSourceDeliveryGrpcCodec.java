package net.firedevops.firemud.common.authoring;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryRequest;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryResponse;
import net.firedevops.firemud.worldmanagement.v1.AssociateAuthoredWorldVersionResponse;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetRequest;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse;

/** Strict immutable initial-source delivery; transport identity remains a separate obligation. */
public final class DevInitialDraftSourceDeliveryGrpcCodec {
  public static final int MAX_REQUEST_WIRE_BYTES =
      DevInitialDraftCreationGrpcCodec.MAX_RECEIPT_BYTES + 128;
  public static final int MAX_RESPONSE_WIRE_BYTES =
      WorldAuthoredVersionIdentityGrpcCodec.MAX_RESPONSE_WIRE_BYTES + 256;

  public static final int MAX_MOUNT_WIRE_BYTES = 2048;

  private DevInitialDraftSourceDeliveryGrpcCodec() {}

  public static DevInitialDraftSourceDeliveryRequest request(
      DevInitialDraftCreationReceipt receipt) {
    requireInitial(receipt);
    return DevInitialDraftSourceDeliveryRequest.newBuilder()
        .setSchemaVersion(1)
        .setCanonicalInitialReceipt(ByteString.copyFrom(receipt.canonicalBytes()))
        .build();
  }

  public static DevInitialDraftCreationReceipt fromRequest(
      DevInitialDraftSourceDeliveryRequest wire) {
    if (wire == null
        || wire.getSchemaVersion() != 1
        || !wire.getUnknownFields().asMap().isEmpty()
        || wire.getSerializedSize() > MAX_REQUEST_WIRE_BYTES) throw invalid();
    var original =
        DevInitialDraftCreationGrpcCodec.decodeReceipt(
            wire.getCanonicalInitialReceipt().toByteArray());
    requireInitial(original);
    return original;
  }

  public static UUID sourceReadId(DevInitialDraftCreationReceipt receipt) {
    return deterministic(receipt, "source");
  }

  public static UUID versionReadId(DevInitialDraftCreationReceipt receipt) {
    return deterministic(receipt, "version");
  }

  public static UUID mountReadId(DevInitialDraftCreationReceipt receipt) {
    return deterministic(receipt, "mount");
  }

  public static VerifyMountedAuthoringTargetRequest mountedRequest(
      DevInitialDraftCreationReceipt receipt) {
    requireInitial(receipt);
    var target = receipt.target();
    UUID id = mountReadId(receipt);
    if (id.equals(sourceReadId(receipt)) || id.equals(versionReadId(receipt))) throw invalid();
    var wire =
        VerifyMountedAuthoringTargetRequest.newBuilder()
            .setSchemaVersion(1)
            .setTargetNamespace(DevOperatorAction.NAMESPACE)
            .setCanonicalTenantId(target.canonicalTenantId().toString())
            .setWorldSlug(receipt.source().worldSlug())
            .setCanonicalVersionId(target.canonicalVersionId().toString())
            .setGameDesignVersionId(target.gameDesignVersionRowId())
            .setReadRequestId(id.toString())
            .build();
    requireMountedRequest(wire);
    return wire;
  }

  public static void requireMountedRequest(VerifyMountedAuthoringTargetRequest wire) {
    if (wire == null
        || wire.getSchemaVersion() != 1
        || !wire.getUnknownFields().asMap().isEmpty()
        || wire.getSerializedSize() > MAX_MOUNT_WIRE_BYTES
        || !DevOperatorAction.NAMESPACE.equals(wire.getTargetNamespace())
        || !RealmEntryPolicy.isCanonicalSlug(wire.getWorldSlug())
        || wire.getGameDesignVersionId() <= 0) throw invalid();
    var tenant = WorldAuthoredVersionIdentityEvidence.parseUuid(wire.getCanonicalTenantId());
    var version = WorldAuthoredVersionIdentityEvidence.parseUuid(wire.getCanonicalVersionId());
    var read = WorldAuthoredVersionIdentityEvidence.parseUuid(wire.getReadRequestId());
    if (read.equals(tenant) || read.equals(version)) throw invalid();
  }

  public static void verifyMountedResponse(
      VerifyMountedAuthoringTargetRequest request, VerifyMountedAuthoringTargetResponse response) {
    requireMountedRequest(request);
    if (response == null
        || !response.hasRequest()
        || !response.getUnknownFields().asMap().isEmpty()
        || response.getSerializedSize() > MAX_MOUNT_WIRE_BYTES
        || !request.equals(response.getRequest())) throw invalid();
    requireMountedRequest(response.getRequest());
  }

  private static UUID deterministic(DevInitialDraftCreationReceipt receipt, String purpose) {
    requireInitial(receipt);
    byte[] bytes =
        DevOperatorAction.frame(
            "playable-dev-initial-source-delivery-read/v1",
            purpose,
            receipt.source().operationId().toString(),
            receipt.worldIntakeRequestId().toString(),
            receipt.target().canonicalVersionId().toString(),
            receipt.digest());
    var hash =
        ByteBuffer.wrap(HexFormat.of().parseHex(DevOperatorAction.sha256(bytes).substring(7)));
    UUID id =
        new UUID(
            (hash.getLong() & 0xffffffffffff0fffL) | 0x8000L,
            (hash.getLong() & 0x3fffffffffffffffL) | 0x8000000000000000L);
    if (id.equals(receipt.source().operationId())
        || id.equals(receipt.worldIntakeRequestId())
        || id.equals(receipt.target().canonicalVersionId())
        || id.equals(receipt.source().registrationRequestId())) throw invalid();
    return id;
  }

  public static WorldAuthoredVersionIdentityEvidence.Request associationRequest(
      DevInitialDraftCreationReceipt receipt) {
    requireInitial(receipt);
    var source = receipt.source();
    var target = receipt.target();
    UUID versionReadId = versionReadId(receipt);
    if (versionReadId.equals(sourceReadId(receipt))) throw invalid();
    return new WorldAuthoredVersionIdentityEvidence.Request(
        1,
        source.targetNamespace(),
        target.canonicalTenantId(),
        source.worldSlug(),
        source.operationId(),
        source.evidenceDigest(),
        target.canonicalVersionId(),
        target.gameDesignVersionRowId(),
        versionReadId);
  }

  public static DevInitialDraftSourceDeliveryResponse response(
      DevInitialDraftCreationReceipt receipt, WorldAuthoredVersionIdentityEvidence.Result result) {
    requireAssociation(receipt, result);
    var association = WorldAuthoredVersionIdentityGrpcCodec.toResponse(result);
    var response =
        DevInitialDraftSourceDeliveryResponse.newBuilder()
            .setSchemaVersion(1)
            .setInitialReceiptDigest(receipt.digest())
            .setWorldAssociation(association.toByteString())
            .build();
    if (response.getSerializedSize() > MAX_RESPONSE_WIRE_BYTES) throw invalid();
    return response;
  }

  public static WorldAuthoredVersionIdentityEvidence.Result verifyResponse(
      DevInitialDraftCreationReceipt receipt, DevInitialDraftSourceDeliveryResponse response) {
    requireInitial(receipt);
    if (response == null
        || response.getSchemaVersion() != 1
        || !response.getUnknownFields().asMap().isEmpty()
        || response.getSerializedSize() > MAX_RESPONSE_WIRE_BYTES
        || response.getWorldAssociation().isEmpty()
        || response.getWorldAssociation().size()
            > WorldAuthoredVersionIdentityGrpcCodec.MAX_RESPONSE_WIRE_BYTES
        || !receipt.digest().equals(response.getInitialReceiptDigest())) throw invalid();
    try {
      var bytes = response.getWorldAssociation();
      var wire = AssociateAuthoredWorldVersionResponse.parseFrom(bytes);
      if (!Arrays.equals(wire.toByteArray(), bytes.toByteArray())) throw invalid();
      var result =
          WorldAuthoredVersionIdentityGrpcCodec.fromResponse(associationRequest(receipt), wire);
      requireAssociation(receipt, result);
      return result;
    } catch (InvalidProtocolBufferException malformed) {
      throw invalid();
    }
  }

  /**
   * Checks World's already committed association against this receipt's full source and Version.
   */
  public static void requireRetainedAssociation(
      DevInitialDraftCreationReceipt receipt, WorldAuthoredVersionIdentityEvidence.Result result) {
    requireAssociation(receipt, associationRequest(receipt).asRetainedOnly(), result);
  }

  private static void requireAssociation(
      DevInitialDraftCreationReceipt receipt, WorldAuthoredVersionIdentityEvidence.Result result) {
    requireAssociation(receipt, associationRequest(receipt), result);
  }

  private static void requireAssociation(
      DevInitialDraftCreationReceipt receipt,
      WorldAuthoredVersionIdentityEvidence.Request expected,
      WorldAuthoredVersionIdentityEvidence.Result result) {
    if (result == null
        || !expected.equals(result.request())
        || !receipt.worldIntakeRequestId().equals(result.sourceIntakeReceipt().intakeRequestId())
        || !receipt.source().equals(result.versionStateEvidence().sourceEvidence()))
      throw invalid();
  }

  private static void requireInitial(DevInitialDraftCreationReceipt receipt) {
    if (receipt == null
        || receipt.schemaVersion() != 2
        || receipt.source() == null
        || receipt.worldIntakeRequestId() == null
        || !DevOperatorAction.NAMESPACE.equals(receipt.source().targetNamespace())
        || receipt.canonicalBytes().length > DevInitialDraftCreationGrpcCodec.MAX_RECEIPT_BYTES)
      throw invalid();
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact retained initial Draft source delivery required");
  }
}
