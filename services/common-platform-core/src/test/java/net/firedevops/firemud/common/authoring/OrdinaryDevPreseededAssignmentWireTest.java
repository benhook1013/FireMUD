package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import org.junit.jupiter.api.Test;

class OrdinaryDevPreseededAssignmentWireTest {
  // Independently computed length-prefixed UTF-8 v4 reference vector, including non-ASCII name.
  private static final String DIGEST =
      "d3b7ed9045c75a3439833e92efddaf6c854205710a1db93e3b7fe6763af58027";

  @Test
  void accountAndEntityBindExactV4IntentAndReceipt() {
    var request = request();
    byte[] canonical = OrdinaryDevPreseededAssignmentWire.canonicalIntent(request);
    assertThat(DevOperatorAction.sha256(canonical)).isEqualTo("sha256:" + DIGEST);
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            id(8),
            id(1),
            id(9),
            id(3),
            id(10),
            id(2),
            id(6),
            "sha256:" + "a".repeat(64),
            "sha256:" + DIGEST);
    OrdinaryDevPreseededAssignmentWire.requireAction(action, canonical, request);
    var grant = new DevOperatorGrant(action, id(12), "sha256:" + "a".repeat(64), 12345L);
    var receipt =
        OrdinaryDevPreseededActorAssignmentReceipt.newBuilder()
            .setSchemaVersion(1)
            .setIntent(request)
            .setCharacterUuid(id(11).toString())
            .setMembershipAuthorityGeneration(2)
            .setPublishedOwnerProofDigest("c".repeat(64))
            .setAccountStagingEvidenceDigest("d".repeat(64))
            .setAccountAuthoritySnapshotDigest("e".repeat(64))
            .setOriginalGrantDigest(grant.digest())
            .build();
    assertThat(
            OrdinaryDevPreseededAssignmentWire.committedReceipt(grant, canonical, request, receipt))
        .isEqualTo(receipt.toByteArray());
    var held =
        PreseededAssignmentOperationCodec.fromStored(
            action,
            request.toByteArray(),
            grant.digest(),
            grant.validBeforeEpochMillis(),
            DevOperatorCustody.Outcome.HELD,
            null,
            null);
    var requestWire = PreseededAssignmentOperationCodec.request(action.operatorOperationId());
    assertThat(PreseededAssignmentOperationCodec.fromRequest(requestWire))
        .isEqualTo(action.operatorOperationId());
    assertThatThrownBy(() ->
            PreseededAssignmentOperationCodec.fromRequest(
                requestWire.toBuilder()
                    .addOperatorOperationId(action.operatorOperationId().toString())
                    .build()))
        .isInstanceOf(IllegalArgumentException.class);
    var heldWire = PreseededAssignmentOperationCodec.toResponse(held);
    assertThat(
            PreseededAssignmentOperationCodec.fromResponse(action.operatorOperationId(), heldWire))
        .isEqualTo(held);
    var settled =
        PreseededAssignmentOperationCodec.fromStored(
            action,
            request.toByteArray(),
            grant.digest(),
            grant.validBeforeEpochMillis(),
            DevOperatorCustody.Outcome.COMMITTED,
            receipt.toByteArray(),
            DevOperatorAction.sha256(receipt.toByteArray()));
    var settledWire = PreseededAssignmentOperationCodec.toResponse(settled);
    assertThat(
            PreseededAssignmentOperationCodec.fromResponse(
                action.operatorOperationId(), settledWire))
        .isEqualTo(settled);
    assertThatThrownBy(() -> PreseededAssignmentOperationCodec.fromResponse(id(99), settledWire))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            PreseededAssignmentOperationCodec.fromResponse(
                action.operatorOperationId(),
                settledWire.toBuilder()
                    .setCommittedReceiptDigest("sha256:" + "f".repeat(64))
                    .build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            PreseededAssignmentOperationCodec.fromResponse(
                action.operatorOperationId(),
                settledWire.toBuilder().setOriginalGrantDigest("sha256:" + "f".repeat(64)).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            PreseededAssignmentOperationCodec.fromResponse(
                action.operatorOperationId(),
                heldWire.toBuilder().setCommittedReceipt(receipt.toByteString()).build()))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.requireAction(
                action, request.toByteArray(), request))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.committedReceipt(
                grant,
                canonical,
                request,
                receipt.toBuilder().setMembershipAuthorityGeneration(0).build()))
        .isInstanceOf(IllegalArgumentException.class);
    var differentGrant = new DevOperatorGrant(action, id(13), "sha256:" + "a".repeat(64), 12345L);
    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.committedReceipt(
                differentGrant, canonical, request, receipt))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.committedReceipt(
                grant, canonical, request, receipt.toBuilder().clearOriginalGrantDigest().build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void maximumValidUtf8IntentAndCompleteReceiptFitPrivateTransportCap() {
    String digest = "1701c249c48a134267618fe77e3126c7d42c07442d5f32736037b6532a59b381";
    var base = request();
    var input =
        base.toBuilder()
            .setMutationIntentDigest(digest)
            .setCorePayload(base.getCorePayload().toBuilder().setDisplayName("😀".repeat(100)))
            .setExpectedTarget(
                base.getExpectedTarget().toBuilder()
                    .setWorldSlug("w".repeat(64))
                    .setRealmSlug("r".repeat(64))
                    .setCatalogRevision(Long.MAX_VALUE)
                    .setPublishedReleaseBundleRef("漢".repeat(1024)))
            .build();
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.ASSIGN_PRESEEDED,
            id(8),
            id(1),
            id(9),
            id(3),
            id(10),
            id(2),
            id(6),
            "sha256:" + "a".repeat(64),
            "sha256:" + digest);
    var grant = new DevOperatorGrant(action, id(12), "sha256:" + "a".repeat(64), 12345L);
    byte[] preimage = OrdinaryDevPreseededAssignmentWire.canonicalIntent(input);
    assertThat(preimage).hasSize(4073);
    assertThat(input.getSerializedSize())
        .isLessThan(OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES);
    var receipt =
        OrdinaryDevPreseededActorAssignmentReceipt.newBuilder()
            .setSchemaVersion(1)
            .setIntent(input)
            .setCharacterUuid(id(11).toString())
            .setPublishedOwnerProofDigest("c".repeat(64))
            .setAccountStagingEvidenceDigest("d".repeat(64))
            .setAccountAuthoritySnapshotDigest("e".repeat(64))
            .setMembershipAuthorityGeneration(Long.MAX_VALUE)
            .setOriginalGrantDigest(grant.digest())
            .build();
    assertThat(
            OrdinaryDevPreseededAssignmentWire.committedReceipt(grant, preimage, input, receipt)
                .length)
        .isLessThan(OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES);
  }

  @Test
  void changedPayloadFixtureOrScopeCannotReuseOriginalDigest() {
    var request = request();
    assertThat(
            OrdinaryDevPreseededAssignmentWire.bindIntent(
                request.toBuilder().clearMutationIntentDigest().build()))
        .isEqualTo(request);
    assertThatThrownBy(() -> OrdinaryDevPreseededAssignmentWire.bindIntent(request))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.canonicalIntent(
                request.toBuilder()
                    .setCorePayload(request.getCorePayload().toBuilder().setDisplayName("East"))
                    .build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.canonicalIntent(
                request.toBuilder()
                    .setExpectedTarget(
                        request.getExpectedTarget().toBuilder()
                            .setPlayableStateScope(
                                PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
                    .build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevPreseededAssignmentWire.canonicalIntent(
                request.toBuilder()
                    .setExpectedTarget(
                        request.getExpectedTarget().toBuilder()
                            .setFixturePolicySeal(
                                net.firedevops.firemud.entitymanagement.v1
                                    .PreseededActorAssignmentFixturePolicySeal
                                    .getDefaultInstance()))
                    .build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static AssignPreseededActorRequest request() {
    return AssignPreseededActorRequest.newBuilder()
        .setSchemaVersion(1)
        .setAssignmentUuid(id(1).toString())
        .setCanonicalAccountUuid(id(2).toString())
        .setMutationIntentDigest(DIGEST)
        .setCorePayload(
            PreseededActorAssignmentCorePayload.newBuilder()
                .setActorKind(CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                .setDisplayName("Éast"))
        .setExpectedTarget(
            PreseededActorAssignmentExpectedTarget.newBuilder()
                .setCanonicalTenantUuid(id(3).toString())
                .setRealmUuid(id(4).toString())
                .setWorldSlug("world")
                .setRealmSlug("realm")
                .setGameInstanceId(id(5).toString())
                .setCatalogRevision(13)
                .setCanonicalVersionUuid(id(6).toString())
                .setFrozenPolicyDigest("b".repeat(64))
                .setPlayableStateNamespaceUuid(id(7).toString())
                .setPublishedReleaseBundleRef("release-bundle/test")
                .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
        .build();
  }

  private static UUID id(int n) {
    return UUID.fromString("%08d-0000-4000-8000-%012d".formatted(n, n));
  }
}
