package net.firedevops.firemud.common.smoke;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorGrpcCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.LaunchReadEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.gamedesign.v1.ArtifactState;
import net.firedevops.firemud.gamedesign.v1.LaunchDescriptor;
import net.firedevops.firemud.gamedesign.v1.PublishedArtifactDigest;
import net.firedevops.firemud.gamedesign.v1.PublishedReleaseBundle;
import net.firedevops.firemud.gamedesign.v1.VersionAssetArtifactState;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.v1.VersionStateSnapshot;
import tools.jackson.databind.ObjectMapper;

/** Deterministic disposable fixture wire documents for owner and receiver tests. */
public final class RunOwnedInitialAdmissionFixtureWireTestData {
  private RunOwnedInitialAdmissionFixtureWireTestData() {}

  static final String RUN_ID = "fixture-wire-codec-test";
  static final String PROJECT_NAME = "firemud-fixture-wire-codec-test";
  static final String CLAIM_DIGEST = "e".repeat(64);
  static final String OPERATION_ID =
      RunOwnedInitialAdmissionFixtureWireCodec.fixtureOperationId(
              CLAIM_DIGEST, RUN_ID, PROJECT_NAME, "a".repeat(64), "b".repeat(64))
          .toString();
  static final String SOURCE_OPERATION_ID = "3f773701-e812-44f5-8ae0-7268d543beed";
  static final String LEAF_SHA = "a".repeat(64);
  static final String WORLD_LEAF_SHA = "c".repeat(64);
  static final String CA_SHA = "b".repeat(64);
  static final UUID CANONICAL_TENANT_ID = UUID.fromString("ed5d1541-a33e-4f8b-9b54-38c27d76ba6d");

  public static String validCapabilityJson() {
    return """
    {"schema":"%s","runId":"%s","composeProjectName":"%s","operationId":"%s","tenantId":7,"gameTemplateId":17,"ownerAccountId":27,"worldSlug":"demo","worldDisplayName":"Demo World","realmSlug":"production","realmDisplayName":"Live Realm","visible":true,"publicProductionRealm":true,"requiresCharacterSelection":false,"stateScope":"SHARED","characterCreationPolicy":"PRESEEDED_ONLY","gameSessionLeafSha256":"%s","gameSessionUriSan":"%s","caCertificateSha256":"%s","worldManagementUriSan":"%s","worldManagementLeafSha256":"%s","claimDigest":"%s"}\
    """
        .formatted(
            RunOwnedInitialAdmissionFixtureWireCodec.CAPABILITY_SCHEMA,
            RUN_ID,
            PROJECT_NAME,
            OPERATION_ID,
            LEAF_SHA,
            RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN,
            CA_SHA,
            RunOwnedInitialAdmissionFixtureWireCodec.WORLD_MANAGEMENT_URI_SAN,
            WORLD_LEAF_SHA,
            CLAIM_DIGEST);
  }

  public static String validSourceReceiptJson() {
    return sourceReceiptJson(
        sourceEvidence(), bundle(), artifactState(), versionState(), launchDescriptor());
  }

  /** A second valid observation of the same disposable fixture, with a different policy seal. */
  public static String changedVersionObservationSourceReceiptJson() {
    return sourceReceiptJson(
        sourceEvidence(),
        bundle(),
        artifactState(),
        versionState().toBuilder().setUpdatedAt("2026-04-15T10:00:01").build(),
        launchDescriptor());
  }

  static String sourceReceiptJson(
      AuthoredWorldSourceEvidence source,
      PublishedReleaseBundle bundle,
      VersionAssetArtifactState artifactState,
      VersionStateSnapshot versionState,
      LaunchDescriptor descriptor) {
    String receipt =
        """
        {"schema":"%s","runId":"%s","composeProjectName":"%s","fixtureOperationId":"%s","ownerService":"%s","gameSessionUriSan":"%s","gameSessionLeafSha256":"%s","caCertificateSha256":"%s","worldManagementUriSan":"%s","worldManagementLeafSha256":"%s","sourceEvidence":{"schemaVersion":%d,"targetNamespace":"%s","registrationRequestId":"%s","operationId":"%s","requestDigest":"%s","canonicalTenantId":"%s","tenantSlug":"%s","worldSlug":"%s","worldDisplayName":"%s","sourceGameRowId":%d,"sourceGameTenantKey":"%s","provenanceKind":"%s","evidenceDigest":"%s"},"launchReadEvidence":{"schema":"%s","gameTemplateId":17,"publishedReleaseBundleBase64":"%s","versionAssetArtifactStateBase64":"%s","versionStateBase64":"%s","launchDescriptorBase64":"%s"}}\
        """
            .formatted(
                RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_RECEIPT_SCHEMA,
                RUN_ID,
                PROJECT_NAME,
                OPERATION_ID,
                RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_RECEIPT_OWNER_SERVICE,
                RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN,
                LEAF_SHA,
                CA_SHA,
                RunOwnedInitialAdmissionFixtureWireCodec.WORLD_MANAGEMENT_URI_SAN,
                WORLD_LEAF_SHA,
                source.schemaVersion(),
                source.targetNamespace(),
                source.registrationRequestId(),
                source.operationId(),
                source.requestDigest(),
                source.canonicalTenantId(),
                source.tenantSlug(),
                source.worldSlug(),
                source.worldDisplayName(),
                source.sourceGameRowId(),
                source.sourceGameTenantKey(),
                source.provenanceKind(),
                source.evidenceDigest(),
                RunOwnedInitialAdmissionFixtureWireCodec.LAUNCH_READ_EVIDENCE_SCHEMA,
                encode(bundle.toByteArray()),
                encode(artifactState.toByteArray()),
                encode(versionState.toByteArray()),
                encode(descriptor.toByteArray()));
    var launch =
        new LaunchReadEvidence(
            RunOwnedInitialAdmissionFixtureWireCodec.LAUNCH_READ_EVIDENCE_SCHEMA,
            17L,
            bundle,
            artifactState,
            versionState,
            descriptor);
    String requestDigest =
        RunOwnedInitialAdmissionFixtureWireCodec.fixturePolicyRequestDigest(
            RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(
                validCapabilityJson().getBytes(StandardCharsets.UTF_8)),
            creationEvidence(),
            source,
            launch);
    var seal =
        new RunOwnedInitialAdmissionFixtureWireCodec.FixturePolicySeal(
            RunOwnedInitialAdmissionFixtureWireCodec.FIXTURE_POLICY_SEAL_SCHEMA,
            RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_RECEIPT_OWNER_SERVICE,
            UUID.fromString(OPERATION_ID),
            requestDigest,
            RunOwnedInitialAdmissionFixtureWireCodec.fixturePolicyEvidenceDigest(
                UUID.fromString(OPERATION_ID), requestDigest));
    ObjectMapper mapper = new ObjectMapper();
    return receipt.substring(0, receipt.length() - 1)
        + ",\"creationEvidence\":"
        + mapper.writeValueAsString(creationEvidence())
        + ",\"fixturePolicySeal\":"
        + mapper.writeValueAsString(seal)
        + "}";
  }

  static FreshTenantCreationEvidence creationEvidence() {
    UUID request = UUID.fromString("945cc1d0-1e69-4532-b1c3-7dcde16c9256");
    UUID operation = UUID.fromString("e05352ce-7f61-4436-ac61-508edfe45e8a");
    String digest = "sha256:" + "f".repeat(64);
    return new FreshTenantCreationEvidence(
        1,
        "dev",
        request,
        operation,
        digest,
        CANONICAL_TENANT_ID,
        13L,
        "7",
        "NEW_GAME_ROW",
        GameTenantCreationDigest.evidenceDigest(
            "dev", request, operation, digest, CANONICAL_TENANT_ID, 13L, "7", "NEW_GAME_ROW"));
  }

  static AuthoredWorldSourceEvidence sourceEvidence() {
    return sourceEvidence("NEW_GAME_ROW");
  }

  static AuthoredWorldSourceEvidence sourceEvidence(String provenanceKind) {
    UUID registrationRequestId = UUID.fromString(OPERATION_ID);
    UUID operationId = UUID.fromString(SOURCE_OPERATION_ID);
    String namespace = RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE;
    String tenantSlug = "fixture-tenant";
    String worldSlug = RunOwnedInitialAdmissionFixtureWireCodec.WORLD_SLUG;
    String worldDisplayName = RunOwnedInitialAdmissionFixtureWireCodec.WORLD_DISPLAY_NAME;
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            namespace,
            registrationRequestId,
            CANONICAL_TENANT_ID,
            tenantSlug,
            worldSlug,
            worldDisplayName);
    String evidenceDigest =
        AuthoredWorldSourceDigest.evidenceDigest(
            namespace,
            registrationRequestId,
            operationId,
            requestDigest,
            CANONICAL_TENANT_ID,
            tenantSlug,
            worldSlug,
            worldDisplayName,
            13L,
            "7",
            provenanceKind);
    return new AuthoredWorldSourceEvidence(
        1,
        namespace,
        registrationRequestId,
        operationId,
        requestDigest,
        CANONICAL_TENANT_ID,
        tenantSlug,
        worldSlug,
        worldDisplayName,
        13L,
        "7",
        provenanceKind,
        evidenceDigest);
  }

  static PublishedReleaseBundle bundle() {
    String artifactDigest = "sha256:" + "d".repeat(64);
    return PublishedReleaseBundle.newBuilder()
        .setId(77L)
        .setVersionId(11L)
        .setVersionNumber(1)
        .setAttestationSchemaVersion("v1")
        .setPublishWorkflowId("publish-11")
        .setManifestHash("sha256:" + "c".repeat(64))
        .addRequiredManifestAssetKeys("manifest.json")
        .setGenerationConfigRevision("genrev-11")
        .setPublishedAt("2026-04-15T10:00:00")
        .setPublishedReleaseBundleRef("owner-release-ref-11")
        .setCanonicalTenantId(CANONICAL_TENANT_ID.toString())
        .setCanonicalVersionId("10000000-0000-4000-8000-000000000011")
        .setManifestSchemaVersion(1)
        .addArtifactDigests(
            PublishedArtifactDigest.newBuilder()
                .setUsageKey("manifest.json")
                .setArtifactKind("manifest")
                .setImmutableObjectKey("artifacts/sha256/" + artifactDigest.substring(7))
                .setContentDigest(artifactDigest)
                .setContentType("application/json")
                .setArtifactSchemaVersion(1)
                .build())
        .build();
  }

  static VersionAssetArtifactState artifactState() {
    return VersionAssetArtifactState.newBuilder()
        .setTenantId("7")
        .setVersionId(11L)
        .setArtifactState(ArtifactState.ARTIFACT_STATE_PUBLISHED)
        .setStateEpoch(2L)
        .setManifestHash("sha256:" + "c".repeat(64))
        .setUpdatedAt("2026-04-15T10:00:00")
        .addExportedManifestAssetKeys("manifest.json")
        .setExportedVersionNumber(1)
        .build();
  }

  static VersionStateSnapshot versionState() {
    return VersionStateSnapshot.newBuilder()
        .setTenantId("7")
        .setVersionId(11L)
        .setVersionState(VersionLifecycleState.VERSION_LIFECYCLE_STATE_PUBLISHED)
        .setVersionStateEpoch(77L)
        .setUpdatedAt("2026-04-15T10:00:00")
        .build();
  }

  static LaunchDescriptor launchDescriptor() {
    return descriptorFor(
        bundle().getVersionId(), bundle().getId(), bundle().getPublishedReleaseBundleRef());
  }

  static LaunchDescriptor descriptorFor(long versionId, long bundleId, String bundleRef) {
    return descriptorFor(sourceEvidence(), versionId, bundleId, bundleRef);
  }

  static LaunchDescriptor descriptorFor(
      AuthoredWorldSourceEvidence source, long versionId, long bundleId, String bundleRef) {
    var request =
        new AuthoredWorldLaunchDescriptorEvidence.Request(
            RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE,
            OPERATION_ID,
            source.canonicalTenantId(),
            source.worldSlug(),
            source.operationId(),
            source.evidenceDigest(),
            17L,
            false,
            null,
            false,
            null,
            false,
            null,
            false,
            null);
    var evidence =
        AuthoredWorldLaunchDescriptorEvidence.create(
            request,
            "launch-descriptor-fixture-11",
            versionId,
            false,
            null,
            "{}",
            bundle().getGenerationConfigRevision(),
            versionState().getVersionStateEpoch(),
            bundleId,
            bundleRef,
            false,
            null);
    return AuthoredWorldLaunchDescriptorGrpcCodec.toLaunchDescriptorMessage(evidence);
  }

  static String encode(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }
}
