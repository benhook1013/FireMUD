package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.Metadata;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.PublishRequest;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceEvidence;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding.SourceKind;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.testing.DevInitialDraftReceiptFixture;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import org.junit.jupiter.api.Test;

class DevReviewedDraftGrpcCodecTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final String CREATOR = "header.payload.signature";
  private static final UnknownFieldSet UNKNOWN =
      UnknownFieldSet.newBuilder()
          .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
          .build();
  private final DevInitialDraftCreationReceipt initial = DevInitialDraftReceiptFixture.create();
  private final UUID operation = UUID.randomUUID();
  private final ProposalRequest proposal =
      new ProposalRequest(operation, initial, WorldContentFixture.twoRooms());
  private final DraftCommitBinding reviewed = reviewed(initial.target());

  @Test
  void proposalRoundTripsOnlyForItsOwnOperationReceiptAndTarget() {
    var wire = DevReviewedDraftGrpcCodec.toRequest(proposal);
    assertThat(DevReviewedDraftGrpcCodec.fromRequest(wire)).isEqualTo(proposal);
    var response = DevReviewedDraftGrpcCodec.toResponse(proposal, reviewed);
    assertThat(DevReviewedDraftGrpcCodec.fromResponse(proposal, response)).isEqualTo(reviewed);

    refused(() ->
        DevReviewedDraftGrpcCodec.fromRequest(wire.toBuilder().setUnknownFields(UNKNOWN).build()));
    refused(
        () -> DevReviewedDraftGrpcCodec.fromRequest(wire.toBuilder().setSchemaVersion(2).build()));
    refused(() ->
        DevReviewedDraftGrpcCodec.fromRequest(
            wire.toBuilder()
                .setCanonicalWorldManifest(WorldContentFixture.twoRoomsJson())
                .build()));
    refused(() ->
        DevReviewedDraftGrpcCodec.fromResponse(
            new ProposalRequest(UUID.randomUUID(), initial, proposal.content()), response));
    refused(() ->
        DevReviewedDraftGrpcCodec.fromResponse(
            proposal,
            response.toBuilder().setCanonicalDraftBinding(ByteString.copyFromUtf8("{}")).build()));
    refused(() ->
        DevReviewedDraftGrpcCodec.toResponse(
            proposal, reviewed(DevInitialDraftReceiptFixture.create().target())));
  }

  @Test
  void aProposalRequiresTheSameAuthoredKeysEvenWhenTheDisplayTextMatches() {
    var json = WorldContentFixture.twoRoomsJson().replace("\"hall\"", "\"lobby\"");
    var renamed = WorldContent.parse(json);
    var changed = new ProposalRequest(operation, initial, renamed);
    var response = DevReviewedDraftGrpcCodec.toResponse(proposal, reviewed);

    refused(() -> DevReviewedDraftGrpcCodec.toResponse(changed, reviewed));
    refused(() -> DevReviewedDraftGrpcCodec.fromResponse(changed, response));
  }

  @Test
  void theResponseAndEveryUploadMustMatchTheReviewedSource() {
    var content = WorldContentFixture.twoRooms();
    var changed =
        new ProposalRequest(
            operation,
            initial,
            WorldContent.parse(content.canonicalJson().replace("Test Hall", "Lobby")));
    var response = DevReviewedDraftGrpcCodec.toResponse(proposal, reviewed);
    refused(() -> DevReviewedDraftGrpcCodec.fromResponse(changed, response));
    var renamedParts = new AtomicInteger();
    WorldManifest.split(
        content,
        (ref, bytes) -> {
          var proposalPart = DevReviewedDraftGrpcCodec.stage(reviewed, ref.digest(), bytes);
          var wire = DevReviewedDraftGrpcCodec.toWorldRequest(proposalPart);
          assertThat(wire.toByteArray()).containsExactly(proposalPart.toByteArray());
          assertThat(
                  DevReviewedDraftGrpcCodec.proposalReceipt(reviewed.commitId(), ref.digest())
                      .toByteArray())
              .containsExactly(
                  DevReviewedDraftGrpcCodec.receipt(reviewed.commitId(), ref.digest())
                      .toByteArray());
          refused(() ->
              DevReviewedDraftGrpcCodec.toWorldRequest(
                  proposalPart.toBuilder().setUnknownFields(UNKNOWN).build()));
          refused(() ->
              DevReviewedDraftGrpcCodec.toWorldRequest(
                  proposalPart.toBuilder()
                      .setCanonicalPart(
                          ByteString.copyFrom(
                              new byte[DevReviewedDraftGrpcCodec.MAX_PART_WIRE_BYTES + 1]))
                      .build()));
          assertThat(DevReviewedDraftGrpcCodec.stagedBinding(wire).header()).contains(reviewed);
          refused(() ->
              DevReviewedDraftGrpcCodec.stagedBinding(
                  wire.toBuilder().setCommitId(UUID.randomUUID().toString()).build()));
          refused(() ->
              DevReviewedDraftGrpcCodec.stagedBinding(
                  wire.toBuilder().setUnknownFields(UNKNOWN).build()));
          // Still a valid part of the same size, so only the reviewed digest can refuse it.
          var renamed =
              new String(bytes, StandardCharsets.UTF_8)
                  .replace("Test Hall", "Test Hull")
                  .getBytes(StandardCharsets.UTF_8);
          if (!Arrays.equals(renamed, bytes)) {
            renamedParts.incrementAndGet();
            assertThat(renamed).hasSameSizeAs(bytes);
            refused(() ->
                DevReviewedDraftGrpcCodec.stagedBinding(
                    wire.toBuilder()
                        .setCanonicalPart(ByteString.copyFrom(renamed))
                        .setDigest(DevOperatorAction.sha256(renamed))
                        .build()));
          }
          bytes[0] ^= 1;
          refused(() ->
              DevReviewedDraftGrpcCodec.stagedBinding(
                  wire.toBuilder().setCanonicalPart(ByteString.copyFrom(bytes)).build()));
          refused(() ->
              DevReviewedDraftGrpcCodec.stagedBinding(
                  wire.toBuilder()
                      .setCanonicalPart(ByteString.copyFrom(bytes))
                      .setDigest(DevOperatorAction.sha256(bytes))
                      .build()));
        });
    assertThat(renamedParts).hasValue(1);
  }

  @Test
  void anUploadHeaderMustHoldTheCanonicalBytesAndNotOnlyDecodeToTheSameText() {
    var binding = reviewed(initial.target(), "{\"name\":\"\uFFFD\"}");
    WorldManifest.split(
        WorldContentFixture.twoRooms(),
        (ref, bytes) -> {
          var wire =
              DevReviewedDraftGrpcCodec.toWorldRequest(
                  DevReviewedDraftGrpcCodec.stage(binding, ref.digest(), bytes));
          assertThat(DevReviewedDraftGrpcCodec.stagedBinding(wire).header()).contains(binding);
          var header = wire.getCanonicalDraftBinding().toString(StandardCharsets.ISO_8859_1);
          var malformed =
              ByteString.copyFrom(
                  header.replace("\u00EF\u00BF\u00BD", "\u00FF"), StandardCharsets.ISO_8859_1);
          assertThat(malformed.toStringUtf8()).isEqualTo(binding.canonicalJson());
          refused(() ->
              DevReviewedDraftGrpcCodec.stagedBinding(
                  wire.toBuilder().setCanonicalDraftBinding(malformed).build()));
        });
  }

  @Test
  void aCommitNeverReusesAnIdentityFromTheInitialDraft() {
    for (var reused :
        List.of(
            new UUID(0L, 0L),
            initial.request().action().operatorOperationId(),
            initial.request().action().targetOperationId(),
            initial.target().canonicalVersionId(),
            initial.source().operationId())) {
      refused(() -> new ProposalRequest(reused, initial, proposal.content()));
    }
  }

  @Test
  void commitRoundTripsAndItsDigestCoversTheCompleteAccountBinding() {
    var request = commit(initial.request().action().actorAccountId(), UUID.randomUUID());
    var wire = DevReviewedDraftGrpcCodec.toRequest(request);
    var decoded = DevReviewedDraftGrpcCodec.fromRequest(wire);
    assertThat(decoded.original().canonicalBytes()).isEqualTo(request.original().canonicalBytes());
    assertThat(decoded.reviewed()).isEqualTo(reviewed);
    assertThat(decoded.digest()).isEqualTo(request.digest());
    DevReviewedDraftGrpcCodec.verifyResponse(
        request, DevReviewedDraftGrpcCodec.toResponse(decoded));

    var otherFence = commit(initial.request().action().actorAccountId(), UUID.randomUUID());
    assertThat(otherFence.digest()).isNotEqualTo(request.digest());
    refused(() ->
        DevReviewedDraftGrpcCodec.verifyResponse(
            request, DevReviewedDraftGrpcCodec.toResponse(otherFence)));
    refused(() -> commit(UUID.randomUUID(), UUID.randomUUID()));
  }

  @Test
  void publishRoundTripsWithStableIdentitiesBoundToItsCommittedOperation() {
    var committed = commit(initial.request().action().actorAccountId(), UUID.randomUUID());
    var publish = UUID.randomUUID();
    var request = new PublishRequest(publish, committed);
    var decoded =
        DevReviewedDraftGrpcCodec.fromRequest(DevReviewedDraftGrpcCodec.toRequest(request));
    // A repeat derives the same identities, so every owner sees the same operation again.
    assertThat(decoded.digest()).isEqualTo(request.digest());
    assertThat(decoded.publishRequestId()).isEqualTo(request.publishRequestId());
    var intakes = new java.util.HashSet<UUID>();
    for (var owner : DraftCommitBinding.Owner.values()) {
      assertThat(decoded.intakeRequestId(owner)).isEqualTo(request.intakeRequestId(owner));
      intakes.add(request.intakeRequestId(owner));
    }
    assertThat(intakes).hasSize(DraftCommitBinding.Owner.values().length);
    DevReviewedDraftGrpcCodec.verifyResponse(
        request, DevReviewedDraftGrpcCodec.toResponse(decoded));

    var other = new PublishRequest(UUID.randomUUID(), committed);
    assertThat(other.digest()).isNotEqualTo(request.digest());
    refused(() ->
        DevReviewedDraftGrpcCodec.verifyResponse(
            request, DevReviewedDraftGrpcCodec.toResponse(other)));
    refused(() -> new PublishRequest(operation, committed));
    refused(() -> new PublishRequest(reviewed.commitId(), committed));
  }

  @Test
  void creatorCredentialIsReleasedOnlyForItsExactMethodOperationAndDigest() {
    var commit = DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod();
    var prepare = DevReviewedDraftProposalServiceGrpc.getPrepareReviewedDraftMethod();
    var credential = DevReviewedDraftPhaseCredentials.readAuthenticated(headers(CREATOR), commit);
    assertThat(credential.creatorCredentialFor(commit, operation, DIGEST)).isEqualTo(CREATOR);
    assertThat(credential.toString()).doesNotContain(CREATOR);
    refused(() -> credential.creatorCredentialFor(prepare, operation, DIGEST));
    refused(() -> credential.creatorCredentialFor(commit, UUID.randomUUID(), DIGEST));
    refused(() -> credential.creatorCredentialFor(commit, operation, "sha256:" + "b".repeat(64)));
    refused(() -> DevReviewedDraftPhaseCredentials.readAuthenticated(new Metadata(), commit));
    refused(() -> DevReviewedDraftPhaseCredentials.readAuthenticated(headers(CREATOR), prepare));
    var repeated = headers(CREATOR);
    repeated.merge(headers(CREATOR));
    refused(() -> DevReviewedDraftPhaseCredentials.readAuthenticated(repeated, commit));
    var malformed = new Metadata();
    malformed.put(
        Metadata.Key.of(
            DevReviewedDraftPhaseCredentials.HEADER.originalName(),
            Metadata.BINARY_BYTE_MARSHALLER),
        CREATOR.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    assertThatThrownBy(() -> DevReviewedDraftPhaseCredentials.readAuthenticated(malformed, commit))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause()
        .hasMessageNotContaining(CREATOR);
  }

  private Metadata headers(String creator) {
    var applied = new java.util.concurrent.atomic.AtomicReference<Metadata>();
    var method = DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod();
    DevReviewedDraftPhaseCredentials.forCall(method, operation, DIGEST, creator)
        .applyRequestMetadata(
            new io.grpc.CallCredentials.RequestInfo() {
              @Override
              public io.grpc.MethodDescriptor<?, ?> getMethodDescriptor() {
                return method;
              }

              @Override
              public io.grpc.SecurityLevel getSecurityLevel() {
                return io.grpc.SecurityLevel.PRIVACY_AND_INTEGRITY;
              }

              @Override
              public String getAuthority() {
                return "game-design-service";
              }

              @Override
              public io.grpc.Attributes getTransportAttrs() {
                return io.grpc.Attributes.EMPTY;
              }
            },
            Runnable::run,
            new io.grpc.CallCredentials.MetadataApplier() {
              @Override
              public void apply(Metadata headers) {
                applied.set(headers);
              }

              @Override
              public void fail(io.grpc.Status status) {
                throw status.asRuntimeException();
              }
            });
    return applied.get();
  }

  private CommitRequest commit(UUID actor, UUID fence) {
    var original =
        new DraftAuthorizationFenceBinding(
                operation,
                reviewed.requestId(),
                reviewed.commitId(),
                fence,
                actor,
                initial.target().canonicalTenantId(),
                initial.target().canonicalVersionId(),
                reviewed.baseCommitId(),
                "0",
                reviewed.canonicalBytes(),
                reviewed.canonicalBytes(),
                reviewed.digest(),
                List.of(
                    new SourceEvidence(
                        SourceKind.GLOBAL_ROLES,
                        actor.toString(),
                        null,
                        "1",
                        null,
                        null,
                        new byte[] {1})))
            .withRequiredOwners();
    return new CommitRequest(initial, original);
  }

  private static DraftCommitBinding reviewed(DraftCommitBinding.TargetProof target) {
    return reviewed(target, "{}");
  }

  private static DraftCommitBinding reviewed(
      DraftCommitBinding.TargetProof target, String payload) {
    return DraftCommitBinding.create(
        target,
        UUID.randomUUID(),
        UUID.randomUUID(),
        "genesis:" + UUID.randomUUID(),
        List.of(
            new RevisionPayload(
                "0", UUID.randomUUID(), DraftCommitBinding.Owner.WORLD_MANAGEMENT, payload)),
        List.of(
            new AffectedUnit(
                DraftCommitBinding.Owner.WORLD_MANAGEMENT,
                "REGION",
                "region",
                "AGGREGATE",
                "region",
                "0")),
        WorldContentFixture.twoRooms().manifest());
  }

  private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call).isInstanceOf(IllegalArgumentException.class);
  }
}
