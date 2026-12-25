package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentOutcome;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentRefusal;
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
  void onlyTheExactRecordedOutcomeSettlesTheOriginalOrder() {
    var request = request();
    byte[] canonical = OrdinaryDevPreseededAssignmentWire.canonicalIntent(request);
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
    var refusal =
        OrdinaryDevPreseededActorAssignmentRefusal.newBuilder()
            .setSchemaVersion(1)
            .setIntent(request)
            .setOriginalGrantDigest(grant.digest())
            .setExpiredGrantEpochMillis(12345L)
            .build();
    var empty = OrdinaryDevPreseededActorAssignmentOutcome.newBuilder().setSchemaVersion(1).build();

    var committed =
        OrdinaryDevPreseededAssignmentWire.terminal(
            grant, canonical, request, empty.toBuilder().setCommitted(receipt).build());
    assertThat(committed.action()).isEqualTo(action);
    assertThat(committed.outcome()).isEqualTo(DevOperatorCustody.Outcome.COMMITTED);
    assertThat(committed.receiptBytes()).isEqualTo(receipt.toByteArray());
    var refused =
        OrdinaryDevPreseededAssignmentWire.terminal(
            grant, canonical, request, empty.toBuilder().setRefused(refusal).build());
    assertThat(refused.action()).isEqualTo(action);
    assertThat(refused.outcome()).isEqualTo(DevOperatorCustody.Outcome.NOT_APPLIED);
    assertThat(refused.receiptBytes()).isEqualTo(refusal.toByteArray());

    var otherIntent =
        OrdinaryDevPreseededAssignmentWire.bindIntent(
            request.toBuilder()
                .clearMutationIntentDigest()
                .setCorePayload(request.getCorePayload().toBuilder().setDisplayName("West"))
                .build());
    String otherDigest = "sha256:" + "f".repeat(64);
    for (var wrong :
        List.of(
            empty,
            empty.toBuilder().setSchemaVersion(2).setRefused(refusal).build(),
            empty.toBuilder()
                .setCommitted(receipt.toBuilder().setIntent(otherIntent))
                .build(),
            empty.toBuilder()
                .setCommitted(receipt.toBuilder().setOriginalGrantDigest(otherDigest))
                .build(),
            empty.toBuilder().setRefused(refusal.toBuilder().setIntent(otherIntent)).build(),
            empty.toBuilder().setRefused(refusal.toBuilder().clearIntent()).build(),
            empty.toBuilder()
                .setRefused(refusal.toBuilder().setOriginalGrantDigest(otherDigest))
                .build(),
            empty.toBuilder()
                .setRefused(refusal.toBuilder().setExpiredGrantEpochMillis(12346L))
                .build())) {
      assertThatThrownBy(() ->
              OrdinaryDevPreseededAssignmentWire.terminal(grant, canonical, request, wrong))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void opaqueGameInstanceTextIsBoundWithoutNormalization() {
    var ascii =
        withGameInstanceId(
            "dev-main", "280b84ef08def5182c3f98f741104267f87588bcfc4fb7acc6500b0ccde80057");
    var unicode =
        withGameInstanceId(
            "DEV-主:01", "52ac99adfb6ef0cdd22fcbbc83b550e81daf79dc22fb68e122e794f1d0636d98");
    for (var request : List.of(ascii, unicode)) {
      byte[] canonical = OrdinaryDevPreseededAssignmentWire.canonicalIntent(request);
      assertThat(DevOperatorAction.sha256(canonical))
          .isEqualTo("sha256:" + request.getMutationIntentDigest());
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
              "sha256:" + request.getMutationIntentDigest());
      OrdinaryDevPreseededAssignmentWire.requireAction(action, canonical, request);
      String changedCase = request == ascii ? "DEV-MAIN" : "dev-主:01";
      assertThatThrownBy(() ->
              OrdinaryDevPreseededAssignmentWire.requireAction(
                  action,
                  canonical,
                  request.toBuilder()
                      .setExpectedTarget(
                          request.getExpectedTarget().toBuilder().setGameInstanceId(changedCase))
                      .build()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (var invalid :
        List.of(
            withGameInstanceId(
                "", "6ecaa07197387f70764574a9c6250ef328c43a52f9c1a31b58acdfcfe743c3e8"),
            withGameInstanceId(
                " dev-main", "3866015cb6463b6f1cbf90baf67c80526c10c81bbb9995d0370b63fb8def80d6"),
            withGameInstanceId(
                "dev\nmain", "25319c616e6c17d6e12bae196fdd995949a4a1090b9d3f58ee57bf2b547d1a9d"),
            withGameInstanceId(
                "漢".repeat(256),
                "fa74ab7869f3f28aa51db9cb82697aa72acc0a782e21c8a878f376d143f5be08"))) {
      assertThatThrownBy(() -> OrdinaryDevPreseededAssignmentWire.canonicalIntent(invalid))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  private static AssignPreseededActorRequest withGameInstanceId(
      String gameInstanceId, String digest) {
    var base = request();
    return base.toBuilder()
        .setExpectedTarget(base.getExpectedTarget().toBuilder().setGameInstanceId(gameInstanceId))
        .setMutationIntentDigest(digest)
        .build();
  }

  @Test
  void maximumValidUtf8IntentAndCompleteReceiptFitPrivateTransportCap() {
    String digest = "fdcad194ceee319340a70ab3e144561ee3ab24b4a526901b9798c663f596c26f";
    var base = request();
    var input =
        base.toBuilder()
            .setMutationIntentDigest(digest)
            .setCorePayload(base.getCorePayload().toBuilder().setDisplayName("😀".repeat(100)))
            .setExpectedTarget(
                base.getExpectedTarget().toBuilder()
                    .setWorldSlug("w".repeat(64))
                    .setRealmSlug("r".repeat(64))
                    .setGameInstanceId("漢".repeat(255))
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
    assertThat(preimage).hasSize(4802);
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
