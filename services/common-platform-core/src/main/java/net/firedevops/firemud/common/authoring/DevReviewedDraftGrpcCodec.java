package net.firedevops.firemud.common.authoring;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.gamedesign.v1.DevCommittedDraftPublishRequest;
import net.firedevops.firemud.gamedesign.v1.DevCommittedDraftPublishResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftCommitRequest;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftCommitResponse;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalRequest;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalResponse;
import net.firedevops.firemud.worldmanagement.v1.StageWorldPartRequest;
import net.firedevops.firemud.worldmanagement.v1.StageWorldPartResponse;

/**
 * Strict wire mapping for the playable-dev reviewed Draft proposal and its one commit. Neither
 * message contains a credential, and neither response is an owner outcome.
 */
public final class DevReviewedDraftGrpcCodec {
  public static final int MAX_REVIEW_BYTES = 64 * 1024;
  public static final int MAX_PART_WIRE_BYTES =
      WorldManifest.MAX_PART_BYTES + MAX_REVIEW_BYTES + 512;

  /** The Account binding embeds the proposal twice, beside bounded Account source evidence. */
  public static final int MAX_ACCOUNT_BINDING_BYTES = 1024 * 1024;

  public static final int MAX_PROPOSAL_REQUEST_WIRE_BYTES =
      DevInitialDraftCreationGrpcCodec.MAX_RECEIPT_BYTES + WorldManifest.MAX_HEADER_BYTES + 256;
  public static final int MAX_PROPOSAL_RESPONSE_WIRE_BYTES = MAX_REVIEW_BYTES + 512;
  public static final int MAX_COMMIT_REQUEST_WIRE_BYTES =
      MAX_ACCOUNT_BINDING_BYTES + DevInitialDraftCreationGrpcCodec.MAX_RECEIPT_BYTES + 256;
  public static final int MAX_COMMIT_RESPONSE_WIRE_BYTES = 512;
  public static final int MAX_PUBLISH_REQUEST_WIRE_BYTES = MAX_COMMIT_REQUEST_WIRE_BYTES + 64;
  public static final int MAX_PUBLISH_RESPONSE_WIRE_BYTES = MAX_COMMIT_RESPONSE_WIRE_BYTES;
  private static final String COMMIT_DIGEST_SCHEMA = "playable-dev-reviewed-draft-commit/v1";
  private static final String PUBLISH_DIGEST_SCHEMA = "playable-dev-committed-draft-publish/v1";
  private static final String PUBLISH_INTAKE_SCHEMA = "playable-dev-committed-draft-intake/v1";

  private DevReviewedDraftGrpcCodec() {}

  /** One operator commit operation: one exact settled initial Draft and the world to author. */
  public record ProposalRequest(
      UUID commitOperationId, DevInitialDraftCreationReceipt initial, WorldManifest content) {
    public ProposalRequest(
        UUID operation, DevInitialDraftCreationReceipt initial, WorldContent source) {
      this(operation, initial, source.manifest());
    }

    public ProposalRequest {
      Objects.requireNonNull(content, "content");
      requireOperation(commitOperationId, initial);
    }
  }

  /** Later parts use a fixed-size reference to the target and the exact declared set. */
  public record Upload(
      UUID commitId,
      String bindingDigest,
      UUID tenantId,
      UUID versionId,
      long versionRowId,
      Optional<DraftCommitBinding> header) {
    public static Upload forPart(DraftCommitBinding binding, String digest) {
      var target = binding.target();
      var manifest = binding.world().orElseThrow(DevReviewedDraftGrpcCodec::invalid);
      boolean first =
          manifest.topicsDigest().equals(digest)
              || manifest.thingsDigest().equals(digest)
              || manifest.parts().getFirst().digest().equals(digest);
      return new Upload(
          binding.commitId(),
          binding.digest(),
          target.canonicalTenantId(),
          target.canonicalVersionId(),
          target.gameDesignVersionRowId(),
          first ? Optional.of(binding) : Optional.empty());
    }
  }

  public static net.firedevops.firemud.gamedesign.v1.StageWorldPartRequest stage(
      DraftCommitBinding binding, String digest, byte[] bytes) {
    var upload = Upload.forPart(binding, digest);
    var request =
        net.firedevops.firemud.gamedesign.v1.StageWorldPartRequest.newBuilder()
            .setCommitId(upload.commitId().toString())
            .setBindingDigest(upload.bindingDigest())
            .setTenantId(upload.tenantId().toString())
            .setVersionId(upload.versionId().toString())
            .setGameDesignVersionRowId(upload.versionRowId())
            .setDigest(digest)
            .setCanonicalPart(ByteString.copyFrom(bytes));
    upload
        .header()
        .ifPresent(
            value -> request.setCanonicalDraftBinding(ByteString.copyFrom(value.canonicalBytes())));
    return closed(request.build(), MAX_PART_WIRE_BYTES);
  }

  /** Check the Game Design message before transferring its fields, including the original bytes. */
  public static StageWorldPartRequest toWorldRequest(
      net.firedevops.firemud.gamedesign.v1.StageWorldPartRequest wire) {
    closed(wire, MAX_PART_WIRE_BYTES);
    return StageWorldPartRequest.newBuilder()
        .setCanonicalDraftBinding(wire.getCanonicalDraftBinding())
        .setDigest(wire.getDigest())
        .setCanonicalPart(wire.getCanonicalPart())
        .setCommitId(wire.getCommitId())
        .setBindingDigest(wire.getBindingDigest())
        .setTenantId(wire.getTenantId())
        .setVersionId(wire.getVersionId())
        .setGameDesignVersionRowId(wire.getGameDesignVersionRowId())
        .build();
  }

  /** Both hops check the bytes. World checks each continuation against its durable declaration. */
  public static Upload stagedBinding(StageWorldPartRequest wire) {
    closed(wire, MAX_PART_WIRE_BYTES);
    byte[] header = wire.getCanonicalDraftBinding().toByteArray();
    byte[] bytes = wire.getCanonicalPart().toByteArray();
    if (header.length > MAX_REVIEW_BYTES
        || bytes.length == 0
        || bytes.length > WorldManifest.MAX_PART_BYTES
        || !wire.getDigest().equals(DevOperatorAction.sha256(bytes))
        || !wire.getBindingDigest().matches("sha256:[0-9a-f]{64}")
        || wire.getGameDesignVersionRowId() <= 0) throw invalid();
    try {
      var upload =
          new Upload(
              uploadId(wire.getCommitId()),
              wire.getBindingDigest(),
              uploadId(wire.getTenantId()),
              uploadId(wire.getVersionId()),
              wire.getGameDesignVersionRowId(),
              header.length == 0
                  ? Optional.empty()
                  : Optional.of(
                      DraftCommitBinding.fromStored(
                          new String(header, StandardCharsets.UTF_8), wire.getBindingDigest())));
      if (upload.header().isEmpty()) return upload;
      var binding = upload.header().orElseThrow();
      // Decoding replaces malformed UTF-8, so the original bytes must be the canonical ones.
      if (!Arrays.equals(header, binding.canonicalBytes())) throw invalid();
      if (!upload.equals(Upload.forPart(binding, wire.getDigest()))) throw invalid();
      var manifest = binding.world().orElseThrow();
      if (wire.getDigest().equals(manifest.topicsDigest())) {
        if (bytes.length != manifest.topicsBytes()) throw invalid();
        WorldHelpTopics.fromStored(bytes);
      } else if (wire.getDigest().equals(manifest.thingsDigest())) {
        if (bytes.length != manifest.thingsBytes()) throw invalid();
        WorldThings.fromStored(bytes);
      } else {
        manifest.parts().getFirst().verify(bytes);
      }
      return upload;
    } catch (RuntimeException malformed) {
      throw invalid();
    }
  }

  private static UUID uploadId(String value) {
    UUID id = UUID.fromString(value);
    if (!id.toString().equals(value) || id.equals(new UUID(0, 0))) throw invalid();
    return id;
  }

  public static net.firedevops.firemud.gamedesign.v1.StageWorldPartResponse proposalReceipt(
      UUID commitId, String digest) {
    return net.firedevops.firemud.gamedesign.v1.StageWorldPartResponse.newBuilder()
        .setDigest(digest)
        .setCommitId(commitId.toString())
        .build();
  }

  public static StageWorldPartResponse receipt(UUID commitId, String digest) {
    return StageWorldPartResponse.newBuilder()
        .setDigest(digest)
        .setCommitId(commitId.toString())
        .build();
  }

  /** Account's reserved original operation, whose operation ID is the operator's commit ID. */
  public record CommitRequest(
      DevInitialDraftCreationReceipt initial, DraftAuthorizationFenceBinding original) {
    public CommitRequest {
      Objects.requireNonNull(original, "original");
      requireOperation(original.operationId(), initial);
      requireProposal(original.operationId(), initial, reviewed(original));
      if (!initial.request().action().actorAccountId().equals(original.actorAccountId())
          || original.canonicalBytes().length > MAX_ACCOUNT_BINDING_BYTES) throw invalid();
    }

    public UUID operationId() {
      return original.operationId();
    }

    /** The reviewed proposal embedded in, and checked by, the Account binding. */
    public DraftCommitBinding reviewed() {
      return reviewed(original);
    }

    /** Binds a creator credential to this operation, receipt, and complete Account binding. */
    public String digest() {
      return DevOperatorAction.sha256(
          DevOperatorAction.frame(
              COMMIT_DIGEST_SCHEMA,
              operationId().toString(),
              initial.digest(),
              DevOperatorAction.sha256(original.canonicalBytes())));
    }

    private static DraftCommitBinding reviewed(DraftAuthorizationFenceBinding original) {
      return DraftCommitBinding.fromStored(
          new String(original.gameDesignBinding(), StandardCharsets.UTF_8), original.inputDigest());
    }
  }

  /**
   * One operator publish operation over one committed Draft. Every owner identity below follows
   * from the operation, so a repeated call always continues the same publication.
   */
  public record PublishRequest(UUID publishOperationId, CommitRequest committed) {
    public PublishRequest {
      Objects.requireNonNull(committed, "committed");
      requireOperation(publishOperationId, committed.initial());
      var reviewed = committed.reviewed();
      if (List.of(
              committed.operationId(),
              committed.original().fenceId(),
              reviewed.requestId(),
              reviewed.commitId())
          .contains(publishOperationId)) throw invalid();
    }

    public String publishRequestId() {
      return "playable-dev-publish-" + publishOperationId;
    }

    /** The stable intake identity for one participating owner of the committed content. */
    public UUID intakeRequestId(DraftCommitBinding.Owner owner) {
      return UUID.nameUUIDFromBytes(
          DevOperatorAction.frame(PUBLISH_INTAKE_SCHEMA, digest(), owner.name()));
    }

    /** Binds a creator credential to this operation and the complete committed operation. */
    public String digest() {
      return DevOperatorAction.sha256(
          DevOperatorAction.frame(
              PUBLISH_DIGEST_SCHEMA, publishOperationId.toString(), committed.digest()));
    }
  }

  public static DevReviewedDraftProposalRequest toRequest(ProposalRequest request) {
    return closed(
        DevReviewedDraftProposalRequest.newBuilder()
            .setSchemaVersion(1)
            .setCommitOperationId(request.commitOperationId().toString())
            .setCanonicalInitialReceipt(ByteString.copyFrom(request.initial().canonicalBytes()))
            .setCanonicalWorldManifest(request.content().canonicalJson())
            .build(),
        MAX_PROPOSAL_REQUEST_WIRE_BYTES);
  }

  public static ProposalRequest fromRequest(DevReviewedDraftProposalRequest wire) {
    closed(wire, MAX_PROPOSAL_REQUEST_WIRE_BYTES);
    if (wire.getSchemaVersion() != 1) throw invalid();
    var content = WorldManifest.parse(wire.getCanonicalWorldManifest());
    if (!content.canonicalJson().equals(wire.getCanonicalWorldManifest())) throw invalid();
    return new ProposalRequest(
        WorldAuthoredVersionIdentityEvidence.parseUuid(wire.getCommitOperationId()),
        receipt(wire.getCanonicalInitialReceipt()),
        content);
  }

  public static DevReviewedDraftProposalResponse toResponse(
      ProposalRequest request, DraftCommitBinding proposal) {
    requireProposal(request.commitOperationId(), request.initial(), proposal);
    if (!request.content().equals(proposal.world().orElseThrow(DevReviewedDraftGrpcCodec::invalid)))
      throw invalid();
    return closed(
        DevReviewedDraftProposalResponse.newBuilder()
            .setSchemaVersion(1)
            .setCommitOperationId(request.commitOperationId().toString())
            .setInitialReceiptDigest(request.initial().digest())
            .setCanonicalDraftBinding(ByteString.copyFrom(proposal.canonicalBytes()))
            .build(),
        MAX_PROPOSAL_RESPONSE_WIRE_BYTES);
  }

  public static DraftCommitBinding fromResponse(
      ProposalRequest request, DevReviewedDraftProposalResponse wire) {
    closed(wire, MAX_PROPOSAL_RESPONSE_WIRE_BYTES);
    if (wire.getSchemaVersion() != 1
        || !request.commitOperationId().toString().equals(wire.getCommitOperationId())
        || !request.initial().digest().equals(wire.getInitialReceiptDigest())) throw invalid();
    byte[] bytes = wire.getCanonicalDraftBinding().toByteArray();
    final DraftCommitBinding proposal;
    try {
      proposal =
          DraftCommitBinding.fromStored(
              new String(bytes, StandardCharsets.UTF_8),
              DraftAuthorizationFenceBinding.digest(bytes));
    } catch (IllegalStateException corrupt) {
      throw new IllegalArgumentException("Exact reviewed Draft proposal required", corrupt);
    }
    if (!Arrays.equals(bytes, proposal.canonicalBytes())) throw invalid();
    requireProposal(request.commitOperationId(), request.initial(), proposal);
    if (!request.content().equals(proposal.world().orElseThrow(DevReviewedDraftGrpcCodec::invalid)))
      throw invalid();
    return proposal;
  }

  public static DevReviewedDraftCommitRequest toRequest(CommitRequest request) {
    return closed(
        DevReviewedDraftCommitRequest.newBuilder()
            .setSchemaVersion(1)
            .setCanonicalInitialReceipt(ByteString.copyFrom(request.initial().canonicalBytes()))
            .setCanonicalAccountBinding(ByteString.copyFrom(request.original().canonicalBytes()))
            .build(),
        MAX_COMMIT_REQUEST_WIRE_BYTES);
  }

  public static CommitRequest fromRequest(DevReviewedDraftCommitRequest wire) {
    closed(wire, MAX_COMMIT_REQUEST_WIRE_BYTES);
    if (wire.getSchemaVersion() != 1) throw invalid();
    return new CommitRequest(
        receipt(wire.getCanonicalInitialReceipt()),
        DraftAuthorizationFenceBinding.fromStored(wire.getCanonicalAccountBinding().toByteArray()));
  }

  public static DevReviewedDraftCommitResponse toResponse(CommitRequest request) {
    return closed(
        DevReviewedDraftCommitResponse.newBuilder()
            .setSchemaVersion(1)
            .setCommitOperationId(request.operationId().toString())
            .setRequestDigest(request.digest())
            .build(),
        MAX_COMMIT_RESPONSE_WIRE_BYTES);
  }

  public static void verifyResponse(CommitRequest request, DevReviewedDraftCommitResponse wire) {
    if (!toResponse(request).equals(closed(wire, MAX_COMMIT_RESPONSE_WIRE_BYTES))) throw invalid();
  }

  public static DevCommittedDraftPublishRequest toRequest(PublishRequest request) {
    var committed = request.committed();
    return closed(
        DevCommittedDraftPublishRequest.newBuilder()
            .setSchemaVersion(1)
            .setPublishOperationId(request.publishOperationId().toString())
            .setCanonicalInitialReceipt(ByteString.copyFrom(committed.initial().canonicalBytes()))
            .setCanonicalAccountBinding(ByteString.copyFrom(committed.original().canonicalBytes()))
            .build(),
        MAX_PUBLISH_REQUEST_WIRE_BYTES);
  }

  public static PublishRequest fromRequest(DevCommittedDraftPublishRequest wire) {
    closed(wire, MAX_PUBLISH_REQUEST_WIRE_BYTES);
    if (wire.getSchemaVersion() != 1) throw invalid();
    return new PublishRequest(
        WorldAuthoredVersionIdentityEvidence.parseUuid(wire.getPublishOperationId()),
        new CommitRequest(
            receipt(wire.getCanonicalInitialReceipt()),
            DraftAuthorizationFenceBinding.fromStored(
                wire.getCanonicalAccountBinding().toByteArray())));
  }

  public static DevCommittedDraftPublishResponse toResponse(PublishRequest request) {
    return closed(
        DevCommittedDraftPublishResponse.newBuilder()
            .setSchemaVersion(1)
            .setPublishOperationId(request.publishOperationId().toString())
            .setRequestDigest(request.digest())
            .build(),
        MAX_PUBLISH_RESPONSE_WIRE_BYTES);
  }

  public static void verifyResponse(PublishRequest request, DevCommittedDraftPublishResponse wire) {
    if (!toResponse(request).equals(closed(wire, MAX_PUBLISH_RESPONSE_WIRE_BYTES))) throw invalid();
  }

  /** Refuses an ID that the initial Draft already uses, for a commit or a publication. */
  public static void requireOperation(UUID operation, DevInitialDraftCreationReceipt initial) {
    if (operation == null
        || operation.equals(new UUID(0L, 0L))
        || initial == null
        || initial.source() == null) throw invalid();
    // A commit is its own operation and never reuses an identity from the initial Draft.
    var prior =
        new HashSet<>(
            List.of(
                initial.request().action().operatorOperationId(),
                initial.request().action().targetOperationId(),
                initial.target().canonicalTenantId(),
                initial.target().canonicalVersionId(),
                initial.source().operationId(),
                initial.source().registrationRequestId()));
    if (prior.contains(operation)) throw invalid();
  }

  private static void requireProposal(
      UUID commitOperationId, DevInitialDraftCreationReceipt initial, DraftCommitBinding proposal) {
    if (proposal == null
        || proposal.world().isEmpty()
        || !initial.target().equals(proposal.target())
        || commitOperationId.equals(proposal.requestId())
        || commitOperationId.equals(proposal.commitId())
        || proposal.canonicalBytes().length > MAX_REVIEW_BYTES) throw invalid();
  }

  private static DevInitialDraftCreationReceipt receipt(ByteString bytes) {
    return DevInitialDraftCreationGrpcCodec.decodeReceipt(bytes.toByteArray());
  }

  private static <T extends Message> T closed(T wire, int maximum) {
    if (wire == null
        || !wire.getUnknownFields().asMap().isEmpty()
        || wire.getSerializedSize() > maximum) throw invalid();
    return wire;
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Exact playable-dev reviewed Draft operation required");
  }
}
