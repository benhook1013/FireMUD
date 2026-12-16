package net.firedevops.firemud.common.smoke;

import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.CANONICAL_TENANT_ID;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.CA_SHA;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.CLAIM_DIGEST;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.LEAF_SHA;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.OPERATION_ID;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.PROJECT_NAME;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.RUN_ID;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.WORLD_LEAF_SHA;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.artifactState;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.bundle;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.creationEvidence;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.descriptorFor;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.encode;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.launchDescriptor;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.sourceEvidence;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.validCapabilityJson;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.validSourceReceiptJson;
import static net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData.versionState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.UnknownFieldSet;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadGrpcCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.Capability;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.LaunchReadEvidence;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.SourceReceipt;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.v1.LaunchDescriptor;
import org.junit.jupiter.api.Test;

class RunOwnedInitialAdmissionFixtureWireCodecTest {
  private static final UnknownFieldSet UNKNOWN_FIELD_SET =
      UnknownFieldSet.newBuilder()
          .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1L).build())
          .build();

  @Test
  void parsesTheClosedCapabilityAsImmutableUntrustedData() {
    Capability capability = parseCapability(validCapabilityJson());

    assertThat(capability.runId()).isEqualTo(RUN_ID);
    assertThat(capability.composeProjectName()).isEqualTo(PROJECT_NAME);
    assertThat(capability.operationId()).isEqualTo(OPERATION_ID);
    assertThat(capability.tenantId()).isEqualTo(7L);
    assertThat(capability.gameTemplateId()).isEqualTo(17L);
    assertThat(capability.gameSessionUriSan())
        .isEqualTo(RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN);
    assertThat(capability.worldManagementUriSan())
        .isEqualTo(RunOwnedInitialAdmissionFixtureWireCodec.WORLD_MANAGEMENT_URI_SAN);
    assertThat(capability.worldManagementLeafSha256()).isEqualTo(WORLD_LEAF_SHA);
  }

  @Test
  void rejectsCapabilityOutsideTheStrictBoundedGrammar() {
    String valid = validCapabilityJson();
    assertInvalidCapability(valid.replace("\"schema\":", "\"unknown\":true,\"schema\":"));
    assertInvalidCapability(valid.replace("\"schema\":", "\"schema\":\"duplicate\",\"schema\":"));
    assertInvalidCapability(valid + " {}\n");
    assertInvalidCapability(valid.replace("\"tenantId\":7", "\"tenantId\":\"7\""));
    assertInvalidCapability(valid.replace(OPERATION_ID, "not-a-canonical-uuid"));
    assertInvalidCapability(valid.replace(LEAF_SHA, "d".repeat(64)));
    assertInvalidCapability(valid.replace(CA_SHA, "d".repeat(64)));
    assertInvalidCapability(
        valid.replace(
            RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN,
            "spiffe://different/game-session"));
    assertInvalidCapability(valid.replace(WORLD_LEAF_SHA, "D".repeat(64)));
    assertInvalidCapability(valid.replace("\"visible\":true", "\"visible\":\"true\""));
    assertInvalidCapabilityBytes(new byte[] {(byte) 0xc3, (byte) 0x28});
    assertInvalidCapabilityBytes(new byte[16 * 1024 + 1]);
  }

  @Test
  void parsesTheCompleteReceiptAndActualOwnerDescriptor() {
    assertThat(encode(bundle().toByteArray())).hasSizeGreaterThan(256);
    assertThat(encode(launchDescriptor().toByteArray())).hasSizeGreaterThan(256);
    SourceReceipt receipt = parseSourceReceipt(validSourceReceiptJson(), capability());

    assertThat(receipt.schema())
        .isEqualTo(RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_RECEIPT_SCHEMA);
    assertThat(receipt.worldManagementUriSan())
        .isEqualTo(RunOwnedInitialAdmissionFixtureWireCodec.WORLD_MANAGEMENT_URI_SAN);
    assertThat(receipt.worldManagementLeafSha256()).isEqualTo(WORLD_LEAF_SHA);
    assertThat(receipt.sourceEvidence()).isEqualTo(sourceEvidence());
    assertThat(receipt.launchReadEvidence().publishedReleaseBundle()).isEqualTo(bundle());
    assertThat(receipt.launchReadEvidence().versionAssetArtifactState()).isEqualTo(artifactState());
    assertThat(receipt.launchReadEvidence().versionState()).isEqualTo(versionState());
    assertThat(receipt.launchReadEvidence().launchDescriptor()).isEqualTo(launchDescriptor());
  }

  @Test
  void rejectsReceiptEnvelopeAndProjectionViolations() {
    String valid = validSourceReceiptJson();
    assertInvalidReceipt(valid.replace("\"schema\":", "\"unknown\":true,\"schema\":"));
    assertInvalidReceipt(valid.replace("\"schema\":", "\"schema\":\"duplicate\",\"schema\":"));
    assertInvalidReceipt(valid.replace(RUN_ID, "other-run"));
    assertInvalidReceipt(valid.replace(WORLD_LEAF_SHA, "d".repeat(64)));
    assertInvalidReceipt(valid.replace(LEAF_SHA, "d".repeat(64)));
    assertInvalidReceipt(valid.replace(CA_SHA, "d".repeat(64)));
    assertInvalidReceipt(
        valid.replace(
            RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN,
            "spiffe://different/game-session"));
    assertInvalidReceipt(
        valid.replaceFirst(
            "\"canonicalTenantId\":\"" + CANONICAL_TENANT_ID + "\"",
            "\"canonicalTenantId\":\"" + UUID.randomUUID() + "\""));
    assertInvalidReceipt(valid.replace("\"sourceGameRowId\":13", "\"sourceGameRowId\":\"13\""));
    assertInvalidReceipt(
        valid.replace(
            "\"launchDescriptorBase64\":", "\"unknown\":true,\"launchDescriptorBase64\":"));
    assertInvalidReceipt(valid.substring(0, valid.length() - 8));
    assertInvalidReceiptBytes(new byte[] {(byte) 0xc3, (byte) 0x28});

    String encodedBundle = encode(bundle().toByteArray());
    String noncanonical =
        Base64.getEncoder().withoutPadding().encodeToString(bundle().toByteArray());
    if (noncanonical.equals(encodedBundle)) {
      noncanonical += "=";
    }
    assertInvalidReceipt(valid.replace(encodedBundle, noncanonical));
    assertInvalidReceipt(valid.replace(encodedBundle, encode(new byte[] {10, 5})));
    assertInvalidReceipt(valid.replace(encode(launchDescriptor().toByteArray()), "not base64"));
  }

  @Test
  void rejectsRecursiveUnknownProtoFieldsAndDescriptorProjectionMismatches() {
    LaunchDescriptor descriptorWithNestedUnknownFields =
        launchDescriptor().toBuilder()
            .setAuthoredWorldBinding(
                launchDescriptor().getAuthoredWorldBinding().toBuilder()
                    .setUnknownFields(UNKNOWN_FIELD_SET))
            .build();
    assertInvalidReceipt(receiptWithSubstitutedDescriptor(descriptorWithNestedUnknownFields));
    assertInvalidReceipt(
        receiptWithSubstitutedDescriptor(
            descriptorFor(12L, bundle().getId(), bundle().getPublishedReleaseBundleRef())));
    assertInvalidReceipt(
        receiptWithSubstitutedDescriptor(
            descriptorFor(
                bundle().getVersionId(), bundle().getId(), "different-owner-release-ref")));
  }

  @Test
  void rejectsFreshCreationAndSourceEvidenceWithDifferentValidProvenance() {
    AuthoredWorldSourceEvidence retainedSourceEvidence = sourceEvidence("RETAINED_GAME_V29");
    LaunchDescriptor retainedSourceDescriptor =
        descriptorFor(
            retainedSourceEvidence,
            bundle().getVersionId(),
            bundle().getId(),
            bundle().getPublishedReleaseBundleRef());
    LaunchReadEvidence retainedSourceLaunchRead =
        new LaunchReadEvidence(
            RunOwnedInitialAdmissionFixtureWireCodec.LAUNCH_READ_EVIDENCE_SCHEMA,
            17L,
            bundle(),
            artifactState(),
            versionState(),
            retainedSourceDescriptor);

    assertThat(creationEvidence().provenanceKind()).isEqualTo("NEW_GAME_ROW");
    assertThat(retainedSourceEvidence.provenanceKind()).isEqualTo("RETAINED_GAME_V29");
    assertThatThrownBy(() ->
            RunOwnedInitialAdmissionFixtureWireCodec.fixturePolicyRequestBytes(
                capability(), creationEvidence(), retainedSourceEvidence, retainedSourceLaunchRead))
        .isInstanceOf(RunOwnedInitialAdmissionFixtureWireCodec.InvalidWireDataException.class);
  }

  @Test
  void retainsExactClaimCreationAndPolicySealAndRejectsReplaySubstitution() {
    SourceReceipt receipt = parseSourceReceipt(validSourceReceiptJson(), capability());
    assertThat(receipt.creationEvidence()).isEqualTo(creationEvidence());
    assertThat(receipt.creationEvidence().creationRequestId())
        .isNotEqualTo(sourceEvidence().registrationRequestId());
    byte[] request =
        RunOwnedInitialAdmissionFixtureWireCodec.fixturePolicyRequestBytes(
            capability(),
            receipt.creationEvidence(),
            receipt.sourceEvidence(),
            receipt.launchReadEvidence());
    var decoded = RunOwnedInitialAdmissionFixtureWireCodec.parseFixturePolicyRequestBytes(request);
    assertThat(decoded.capability()).isEqualTo(capability());
    assertThat(decoded.creationEvidence()).isEqualTo(receipt.creationEvidence());
    assertThat(decoded.sourceEvidence()).isEqualTo(receipt.sourceEvidence());
    assertThat(decoded.launchReadEvidence()).isEqualTo(receipt.launchReadEvidence());
    assertThat(request.length).isLessThan(16 * 1024);
    assertInvalidCapability(validCapabilityJson().replace(CLAIM_DIGEST, "f".repeat(64)));
    assertInvalidCapability(
        validCapabilityJson().replace(OPERATION_ID, UUID.randomUUID().toString()));
    assertInvalidReceipt(
        validSourceReceiptJson()
            .replace(receipt.fixturePolicySeal().evidenceDigest(), "sha256:" + "0".repeat(64)));
    assertInvalidReceipt(
        validSourceReceiptJson()
            .replace(
                creationEvidence().creationRequestId().toString(), UUID.randomUUID().toString()));
    assertThatThrownBy(() ->
            RunOwnedInitialAdmissionFixtureWireCodec.parseFixturePolicyRequestBytes(
                Arrays.copyOf(request, request.length + 1)))
        .isInstanceOf(RunOwnedInitialAdmissionFixtureWireCodec.InvalidWireDataException.class);
    byte[] badLength = request.clone();
    ByteBuffer.wrap(badLength).putInt(Integer.MAX_VALUE);
    assertThatThrownBy(() ->
            RunOwnedInitialAdmissionFixtureWireCodec.parseFixturePolicyRequestBytes(badLength))
        .isInstanceOf(RunOwnedInitialAdmissionFixtureWireCodec.InvalidWireDataException.class);
  }

  @Test
  void closedFixtureAllocationReadRejectsChangedIdentitySealAndVersion() {
    var result = fixtureAllocation();
    var request =
        CanonicalGameInstanceLaunchAssociationReadGrpcCodec.toFixtureRequest(result.request());
    assertThat(CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureRequest(request))
        .isEqualTo(result.request());
    var response = CanonicalGameInstanceLaunchAssociationReadGrpcCodec.toFixtureResponse(result);
    assertThat(response.getCurrentGameInstanceStatus()).isEqualTo("STARTING");
    assertThat(
            CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureResponse(
                result.request(), response))
        .isEqualTo(result);
    assertThat(result.gameSessionTenantId()).isNotEqualTo(capability().tenantId());
    byte[] bytes = result.fixturePolicyRequestBytes();
    bytes[0] ^= 1;
    assertThat(result.fixturePolicyRequestBytes()).isNotEqualTo(bytes);
    for (var wrong :
        new net.firedevops.firemud.gamesession.v1.GetRunOwnedFixtureLaunchAssociationResponse[] {
          response.toBuilder().setCanonicalVersionId(UUID.randomUUID().toString()).build(),
          response.toBuilder()
              .setFixturePolicySealEvidenceDigest("sha256:" + "0".repeat(64))
              .build(),
          response.toBuilder()
              .setFixturePolicySealRequestDigest("sha256:" + "0".repeat(64))
              .build(),
          response.toBuilder().setReadRequestId(UUID.randomUUID().toString()).build(),
          response.toBuilder().setTargetNamespace("other").build(),
          response.toBuilder().setFixtureOperationId(UUID.randomUUID().toString()).build(),
          response.toBuilder()
              .setExpectedFixturePolicyEvidenceDigest("sha256:" + "0".repeat(64))
              .build(),
          response.toBuilder().clearPlayableStateScope().build(),
          response.toBuilder()
              .setPlayableStateScope(
                  net.firedevops.firemud.entitymanagement.v1.PlayableStateScope
                      .PLAYABLE_STATE_SCOPE_ISOLATED)
              .build(),
          response.toBuilder().setPlayableStateScopeValue(999).build(),
          response.toBuilder().setGameSessionTenantId(0L).build()
        }) {
      assertThatThrownBy(() ->
              CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureResponse(
                  result.request(), wrong))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() ->
            CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureRequest(
                request.toBuilder().setUnknownFields(UNKNOWN_FIELD_SET).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureResponse(
                result.request(), response.toBuilder().setUnknownFields(UNKNOWN_FIELD_SET).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureResponse(
                result.request(),
                response.toBuilder().setCurrentGameInstanceStatus("RUNNING").build()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static CanonicalGameInstanceLaunchAssociationReadEvidence.FixtureResult
      fixtureAllocation() {
    var receipt = parseSourceReceipt(validSourceReceiptJson(), capability());
    var request =
        new CanonicalGameInstanceLaunchAssociationReadEvidence.FixtureRequest(
            UUID.randomUUID(),
            "dev",
            UUID.fromString(OPERATION_ID),
            receipt.fixturePolicySeal().evidenceDigest());
    return new CanonicalGameInstanceLaunchAssociationReadEvidence.FixtureResult(
        request,
        222L,
        333L,
        CANONICAL_TENANT_ID,
        UUID.randomUUID(),
        UUID.fromString(bundle().getCanonicalVersionId()),
        UUID.randomUUID(),
        UUID.randomUUID(),
        1L,
        CanonicalGameInstanceLaunchAssociationReadEvidence.CurrentGameInstanceStatus.STARTING,
        0L,
        RunOwnedInitialAdmissionFixtureWireCodec.fixturePolicyRequestBytes(
            capability(),
            receipt.creationEvidence(),
            receipt.sourceEvidence(),
            receipt.launchReadEvidence()),
        receipt.fixturePolicySeal());
  }

  private static Capability capability() {
    return parseCapability(validCapabilityJson());
  }

  private static Capability parseCapability(String json) {
    return RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(
        json.getBytes(StandardCharsets.UTF_8));
  }

  private static SourceReceipt parseSourceReceipt(String json, Capability capability) {
    return RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
        json.getBytes(StandardCharsets.UTF_8), capability);
  }

  private static void assertInvalidCapability(String json) {
    assertInvalidCapabilityBytes(json.getBytes(StandardCharsets.UTF_8));
  }

  private static void assertInvalidCapabilityBytes(byte[] bytes) {
    assertThatThrownBy(() -> RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(bytes))
        .isInstanceOf(RunOwnedInitialAdmissionFixtureWireCodec.InvalidWireDataException.class);
  }

  private static void assertInvalidReceipt(String json) {
    assertInvalidReceiptBytes(json.getBytes(StandardCharsets.UTF_8));
  }

  private static void assertInvalidReceiptBytes(byte[] bytes) {
    assertThatThrownBy(
            () -> RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(bytes, capability()))
        .isInstanceOf(RunOwnedInitialAdmissionFixtureWireCodec.InvalidWireDataException.class);
  }

  private static String receiptWithSubstitutedDescriptor(LaunchDescriptor descriptor) {
    String valid = validSourceReceiptJson();
    String encodedValidDescriptor = encode(launchDescriptor().toByteArray());
    String encodedReplacementDescriptor = encode(descriptor.toByteArray());
    assertThat(valid).contains("\"launchDescriptorBase64\":\"" + encodedValidDescriptor + "\"");
    return valid.replace(encodedValidDescriptor, encodedReplacementDescriptor);
  }
}
