package net.firedevops.firemud.gamedesign.publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.RevisionPayload;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.gamedesign.AuthoredInitialActorCoreProjection;
import net.firedevops.firemud.common.gamedesign.AuthoredInitialActorCoreSourceBinding;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalEvidence;
import net.firedevops.firemud.common.gamedesign.GameplayRuleSource;
import net.firedevops.firemud.common.gamedesign.RealmPolicySource;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence.ExactReplay;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence.InitialConfigured;
import net.firedevops.firemud.common.gamelogic.GameplayRuleManifest.Audience;
import net.firedevops.firemud.common.gamelogic.GameplayRuleManifest.Disposition;
import net.firedevops.firemud.common.gamelogic.GameplayRuleManifest.Feedback;
import net.firedevops.firemud.common.gamelogic.GameplayRuleManifest.ReplayPolicy;
import net.firedevops.firemud.common.gamelogic.GameplayRuleManifest.Visibility;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundle;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.operator.StartSessionPreAuthorizationReservationTuple;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto;
import net.firedevops.firemud.gamedesign.dto.PublishedReleaseBundleDto;
import net.firedevops.firemud.gamedesign.dto.ResolvedLaunchDescriptorDto;
import net.firedevops.firemud.gamedesign.entity.LaunchDescriptor;
import net.firedevops.firemud.gamedesign.service.PublishedArtifactDigest;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.gamedesign.service.impl.PublishedWorldSelectorFixtures;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

class StartSessionLaunchDescriptorProducerTest {
  private static final UUID TENANT = uuid("9f8f06b4-36e5-4d11-9c2a-5adfd7f41531");
  private static final UUID ACTOR = uuid("a4f5f4eb-8243-4d42-903a-33495456a622");
  private static final UUID TARGET_OWNER = uuid("36aa9ce5-0ebc-4c14-9f6b-d160edc6059a");
  private static final UUID ATTEMPT = uuid("02222222-2222-4222-8222-222222222222");
  private static final UUID RESERVATION_OWNER = uuid("7c005b65-fcb1-4ac9-a714-f3d0f449edcf");
  private static final UUID ISSUANCE_ID = uuid("f5d044bd-7e5f-4e2d-9859-9025cbdcc60f");
  private static final UUID TOKEN_JTI = uuid("a681bba7-c215-4cf1-a35b-14348912cbdc");
  private static final UUID VERSION = uuid("03333333-3333-4333-8333-333333333333");
  private static final UUID COMMIT = uuid("04444444-4444-4444-8444-444444444444");
  private static final String NAMESPACE = "world-runtime";
  private static final long FENCE = 8L;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void constructsFreshSuccessfulDescriptorRowWithExplicitOutcome() {
    var source = mock(AuthoredWorldSourceEvidence.class);
    when(source.tenantSlug()).thenReturn("starter-tenant");
    when(source.sourceGameRowId()).thenReturn(42L);
    when(source.sourceGameTenantKey()).thenReturn("private-owner-key");
    when(source.provenanceKind()).thenReturn("NEW_GAME_ROW");
    var descriptorRequest =
        new AuthoredWorldLaunchDescriptorEvidence.Request(
            NAMESPACE,
            "launch-descriptor-test",
            TENANT,
            "world",
            ISSUANCE_ID,
            digest('a'),
            91L,
            false,
            null,
            false,
            null,
            false,
            null,
            true,
            "{}");
    var evidence =
        AuthoredWorldLaunchDescriptorEvidence.create(
            descriptorRequest,
            "launch-descriptor-id",
            23L,
            false,
            null,
            "{}",
            "generation-revision",
            2L,
            41L,
            "bundle-ref",
            false,
            null);

    LaunchDescriptor row =
        ReflectionTestUtils.invokeMethod(
            producer(), "descriptorRow", evidence, source, "request-json", "source-json");

    assertThat(row).isNotNull();
    assertThat(row.getId()).isNull();
    assertThat(row.getOutcomeStatus()).isEqualTo(LaunchDescriptor.OUTCOME_SUCCESS);
    assertThat(row.getAuthoredWorldSourceTenantSlug()).isEqualTo("starter-tenant");
    assertThat(row.getAuthoredWorldSourceGameRowId()).isEqualTo(42L);
    assertThat(row.getAuthoredWorldSourceGameTenantKey()).isEqualTo("private-owner-key");
    assertThat(row.getAuthoredWorldSourceProvenanceKind()).isEqualTo("NEW_GAME_ROW");
    assertThat(row.getDescriptorSchemaVersion()).isEqualTo(evidence.schemaVersion());
    assertThat(row.getRequestHash()).isEqualTo(evidence.requestDigest());
    assertThat(row.getRequestDigest()).isEqualTo(evidence.requestDigest());
    assertThat(row.getResultDigest()).isEqualTo(evidence.resultDigest());
    assertThat(row.getOriginalRequestJson()).isEqualTo("request-json");
    assertThat(row.getSourceEvidenceJson()).isEqualTo("source-json");
  }

  @Test
  void selectedReleaseMatchingRetainsV2AndAcceptsOnlyFullV4() {
    assertThat(PublishedReleaseBundleDto.isSelectedAttestationSchema("v2")).isTrue();
    assertThat(PublishedReleaseBundleDto.isSelectedAttestationSchema("v4")).isTrue();
    assertThat(PublishedReleaseBundleDto.isSelectedAttestationSchema("v1")).isFalse();
    assertThat(PublishedReleaseBundleDto.isSelectedAttestationSchema("v3")).isFalse();
    assertThat(PublishedReleaseBundleDto.isSelectedAttestationSchema(null)).isFalse();
  }

  @Test
  void requiresExactReplayAndSameNamespacePeerBeforeOwnerWork() {
    var associationReader = mock(StartSessionTemplateAssociationReadService.class);
    var transactions = mock(PlatformTransactionManager.class);
    var producer =
        new StartSessionLaunchDescriptorProducer(
            mock(DSLContext.class),
            transactions,
            NAMESPACE,
            associationReader,
            mock(PublishedReleaseBundleService.class),
            JSON);
    var initial = request(new InitialConfigured());

    assertThatThrownBy(() -> withPeer(() -> producer.resolve(initial), "game-session-service"))
        .isInstanceOf(StatusRuntimeException.class)
        .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(associationReader, transactions);

    assertThatThrownBy(() -> withPeer(() -> producer.resolve(null), "game-session-service"))
        .isInstanceOf(NullPointerException.class);
    verifyNoInteractions(associationReader, transactions);

    assertThatThrownBy(() ->
            withPeer(
                () ->
                    producer.resolve(
                        request(
                            new ExactReplay(VERSION, COMMIT, "selected-workflow", digest('a')))),
                "account-service"))
        .isInstanceOf(StatusRuntimeException.class)
        .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(associationReader, transactions);
  }

  @Test
  void delegatesExactReplayToAssociationReaderBeforeOpeningLocalWriteTransaction() {
    // This is an explicit upstream boundary double, not Account/mTLS or owner-storage proof.
    var associationReader = mock(StartSessionTemplateAssociationReadService.class);
    var transactions = mock(PlatformTransactionManager.class);
    var producer =
        new StartSessionLaunchDescriptorProducer(
            mock(DSLContext.class),
            transactions,
            NAMESPACE,
            associationReader,
            mock(PublishedReleaseBundleService.class),
            JSON);
    var request = request(new ExactReplay(VERSION, COMMIT, "selected-workflow", digest('a')));
    when(associationReader.read(request))
        .thenThrow(
            Status.UNAVAILABLE
                .withDescription("test seam: independent Account projection unavailable")
                .asRuntimeException());

    assertThatThrownBy(() -> withPeer(() -> producer.resolve(request), "game-session-service"))
        .isInstanceOf(StatusRuntimeException.class)
        .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
    verifyNoInteractions(transactions);
  }

  @Test
  void associationAndLaunchCallersShareLosslessPublishedReleaseEncoding() throws Exception {
    var dto = completeReleaseDto();
    var producer = producer();
    var associationReader =
        new StartSessionTemplateAssociationReadService(
            mock(DSLContext.class),
            mock(PlatformTransactionManager.class),
            NAMESPACE,
            (tuple, attempt, fence) -> null,
            mock(PublishedReleaseBundleService.class));

    var launchBundle = producer.toPublishedReleaseBundle(dto);
    var associationBundle = associationReader.toPublishedReleaseBundle(dto);
    assertThat(launchBundle).isEqualTo(associationBundle);
    assertThat(launchBundle.getId()).isEqualTo(dto.id());
    assertThat(launchBundle.getVersionId()).isEqualTo(dto.versionId());
    assertThat(launchBundle.getVersionNumber()).isEqualTo(dto.versionNumber());
    assertThat(launchBundle.getAttestationSchemaVersion())
        .isEqualTo(dto.attestationSchemaVersion());
    assertThat(launchBundle.getPublishWorkflowId()).isEqualTo(dto.publishWorkflowId());
    assertThat(launchBundle.getManifestHash()).isEqualTo(dto.manifestHash());
    assertThat(launchBundle.getRequiredManifestAssetKeysList())
        .containsExactlyElementsOf(dto.requiredManifestAssetKeys());
    assertThat(launchBundle.getIsScriptOnly()).isEqualTo(dto.scriptOnly());
    assertThat(launchBundle.getPublishedAt()).isEqualTo(dto.publishedAt().toString());
    assertThat(launchBundle.getScriptPatchVersion()).isEmpty();
    assertThat(launchBundle.getGenerationConfigRevision())
        .isEqualTo(dto.generationConfigRevision());
    assertThat(launchBundle.getCommandDefinitionsList())
        .containsExactlyElementsOf(dto.commandDefinitions());
    assertThat(launchBundle.getPublishedReleaseBundleRef())
        .isEqualTo(dto.publishedReleaseBundleRef());
    assertThat(launchBundle.getCanonicalTenantId()).isEqualTo(dto.canonicalTenantId().toString());
    assertThat(launchBundle.getCanonicalVersionId()).isEqualTo(dto.canonicalVersionId().toString());
    assertThat(launchBundle.hasManifestSchemaVersion()).isTrue();
    assertThat(launchBundle.getArtifactDigestsList()).hasSize(1);
    assertThat(launchBundle.getArtifactDigests(0).getImmutableObjectKey())
        .isEqualTo(dto.artifactDigests().getFirst().immutableObjectKey());
    assertThat(launchBundle.getParticipantDigestsList().get(0).hasAbilitySchemaDigest()).isFalse();
    assertThat(launchBundle.getParticipantDigestsList().get(0).getContentDigest())
        .isEqualTo(dto.participantDigests().getFirst().contentDigest());
    assertThat(launchBundle.getParticipantDigestsList().get(2).hasAbilitySchemaDigest()).isTrue();

    var launchContent = producer.releaseContent(dto);
    var associationContent = associationReader.releaseContent(dto);
    assertThat(launchContent.canonicalBytes()).containsExactly(associationContent.canonicalBytes());
    assertThat(launchContent.canonicalBytes())
        .containsExactly(expectedReleaseContent(dto).canonicalBytes());
    assertThat(launchContent.worldStartLocationEvidence())
        .isEqualTo(dto.worldPublishedStartLocationEvidence());
    assertThat(launchContent.artifactDigests()).hasSize(1);
  }

  @Test
  void sharedReleaseEncodingKeepsCallerSpecificFailureMappings() throws Exception {
    var dto = completeReleaseDto();
    var producer = producer();
    var associationReader =
        new StartSessionTemplateAssociationReadService(
            mock(DSLContext.class),
            mock(PlatformTransactionManager.class),
            NAMESPACE,
            (tuple, attempt, fence) -> null,
            mock(PublishedReleaseBundleService.class));
    var failedParticipant =
        new PublishParticipantDigestDto(
            "WORLD_MANAGEMENT",
            dto.participantDigests().getFirst().scopeValue(),
            dto.participantDigests().getFirst().appliedCommitId(),
            dto.participantDigests().getFirst().contentDigest(),
            dto.participantDigests().getFirst().digestSchemaVersion(),
            "REJECTED",
            "failed");
    var failedDto =
        withParticipants(
            dto,
            Stream.concat(Stream.of(failedParticipant), dto.participantDigests().stream().skip(1))
                .toList());

    assertThatThrownBy(() -> producer.toPublishedReleaseBundle(failedDto))
        .isInstanceOf(StatusRuntimeException.class)
        .satisfies(failure -> {
          var status = ((StatusRuntimeException) failure).getStatus();
          assertThat(status.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
          assertThat(status.getDescription())
              .isEqualTo("Published release participant did not succeed");
        });
    assertThatThrownBy(() -> associationReader.toPublishedReleaseBundle(failedDto))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("START_SESSION_PUBLISHED_PARTICIPANT_FAILURE");

    var incomplete = incompleteReleaseDto();
    var legacyBundle = producer.toPublishedReleaseBundle(incomplete);
    assertThat(legacyBundle.getScriptPatchVersion()).isEmpty();
    assertThat(legacyBundle.hasManifestSchemaVersion()).isFalse();
    assertThat(legacyBundle.getArtifactDigestsList()).isEmpty();
    assertThatThrownBy(() -> producer.releaseContent(incomplete))
        .isInstanceOf(StatusRuntimeException.class)
        .satisfies(failure -> {
          var status = ((StatusRuntimeException) failure).getStatus();
          assertThat(status.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
          assertThat(status.getDescription())
              .isEqualTo("Immutable release content evidence is incomplete");
        });
    assertThatThrownBy(() -> associationReader.releaseContent(incomplete))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("START_SESSION_IMMUTABLE_RELEASE_ARTIFACT_PROOF_MISSING");
  }

  @Test
  void selectedSchema3ActorCoreIsResolvedFromExactOwnerSnapshots() {
    var fixture = selectedActorCoreSource();
    var resolved =
        StartSessionLaunchDescriptorProducer.resolveSelectedAuthoredInitialActorCoreSources(
            uuid("66666666-6666-4666-8666-666666666666"),
            digest('a'),
            "world",
            "selected-workflow",
            bytes("selected publication operation"),
            bytes("selected publication terminal evidence"),
            fixture.binding(),
            fixture.policySnapshot(),
            fixture.gameplayRules());

    assertThat(resolved).hasSize(2);
    assertThat(resolved.get(0).policySource().policy().realmSlug()).isEqualTo("realm-a");
    assertThat(resolved.get(1).policySource().policy().realmSlug()).isEqualTo("realm-z");
    assertThat(resolved.getFirst().core().displayName()).isEqualTo("Wayfarer");
    assertThat(resolved.getFirst().disposition().dispositionKey()).isEqualTo("newcomer");
    assertThat(resolved.getFirst().safeFeedback().feedbackKey()).isEqualTo("welcome");
    assertThat(resolved.getFirst().selectedCommit()).isEqualTo(fixture.binding());
    assertThat(resolved.getFirst().policySource().commitId())
        .isNotEqualTo(fixture.binding().commitId());
    assertThat(resolved.getFirst().dispositionSource().sourceBinding().commitId())
        .isNotEqualTo(fixture.binding().commitId());
    assertThat(resolved.getFirst().expectedWorldSlug()).isEqualTo("world");
    assertThatThrownBy(resolved::clear).isInstanceOf(UnsupportedOperationException.class);

    assertThat(
            StartSessionLaunchDescriptorProducer.resolveSelectedAuthoredInitialActorCoreSources(
                uuid("66666666-6666-4666-8666-666666666666"),
                digest('a'),
                "different-world",
                "selected-workflow",
                bytes("selected publication operation"),
                bytes("selected publication terminal evidence"),
                fixture.binding(),
                fixture.policySnapshot(),
                fixture.gameplayRules()))
        .isEmpty();

    DraftCommitBinding otherCommit =
        DraftCommitBinding.create(
            fixture.binding().target(),
            uuid("99999999-9999-4999-8999-999999999999"),
            uuid("88888888-8888-4888-8888-888888888888"),
            "base-commit-0",
            fixture.binding().revisions(),
            fixture.binding().affectedUnits());
    var changedPolicySnapshot =
        new net.firedevops.firemud.common.gamedesign.RealmPolicySnapshot(
            otherCommit, "1", fixture.policySnapshot().policies());

    assertThatThrownBy(() ->
            StartSessionLaunchDescriptorProducer.resolveSelectedAuthoredInitialActorCoreSources(
                uuid("66666666-6666-4666-8666-666666666666"),
                digest('a'),
                "world",
                "selected-workflow",
                bytes("selected publication operation"),
                bytes("selected publication terminal evidence"),
                fixture.binding(),
                changedPolicySnapshot,
                fixture.gameplayRules()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("selected authored commit");
  }

  @Test
  void resolvedBindingDefensivelyRetainsMinimalActorCoreProjectionAndRejectsChangedProvenance() {
    var fixture = selectedActorCoreSource();
    UUID sourceOperation = uuid("66666666-6666-4666-8666-666666666666");
    List<AuthoredInitialActorCoreSourceBinding> sourceBindings =
        StartSessionLaunchDescriptorProducer.resolveSelectedAuthoredInitialActorCoreSources(
            sourceOperation,
            digest('a'),
            "world",
            "selected-workflow",
            bytes("selected publication operation"),
            bytes("selected publication terminal evidence"),
            fixture.binding(),
            fixture.policySnapshot(),
            fixture.gameplayRules());
    var mutableBindings = new ArrayList<>(sourceBindings);
    var resolved =
        resolvedBinding(mutableBindings, sourceOperation, "world", COMMIT, "selected-workflow");

    mutableBindings.clear();
    assertThat(resolved.actorCoreProjections()).hasSize(2);
    assertThat(resolved.actorCoreProjections().get(0).policy().canonicalJson())
        .contains("\"realmSlug\":\"realm-a\"");
    assertThat(resolved.actorCoreProjections().get(1).policy().canonicalJson())
        .contains("\"realmSlug\":\"realm-z\"");
    assertThat(resolved.actorCoreProjections().getFirst().policy().commitId())
        .isNotEqualTo(resolved.actorCoreProjections().getFirst().selectedCommitId());
    assertThat(resolved.actorCoreProjections().getFirst().disposition().sourceCommitId())
        .isNotEqualTo(resolved.actorCoreProjections().getFirst().selectedCommitId().toString());
    assertThat(resolved.actorCoreProjections().getFirst().bindingDigest())
        .isEqualTo(sourceBindings.getFirst().digest());
    assertThat(
            new String(
                resolved.actorCoreProjections().getFirst().canonicalBytes(),
                StandardCharsets.UTF_8))
        .doesNotContain("selected publication operation")
        .doesNotContain("selected publication terminal evidence");
    assertThatThrownBy(resolved.actorCoreProjections()::clear)
        .isInstanceOf(UnsupportedOperationException.class);

    assertThatThrownBy(() ->
            resolvedBinding(
                sourceBindings,
                uuid("77777777-7777-4777-8777-777777777777"),
                "world",
                COMMIT,
                "selected-workflow"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exact selected StartSession release");
    assertThatThrownBy(() ->
            resolvedBinding(
                sourceBindings, sourceOperation, "other-world", COMMIT, "selected-workflow"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exact selected StartSession release");
    assertThatThrownBy(() ->
            resolvedBinding(
                sourceBindings,
                sourceOperation,
                "world",
                uuid("88888888-8888-4888-8888-888888888888"),
                "selected-workflow"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exact selected StartSession release");
    assertThatThrownBy(() ->
            resolvedBinding(sourceBindings, sourceOperation, "world", COMMIT, "other-workflow"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exact selected StartSession release");
  }

  private static StartSessionLaunchDescriptorProducer.ResolvedBinding resolvedBinding(
      List<AuthoredInitialActorCoreSourceBinding> actorCoreBindings,
      UUID associationSourceOperationId,
      String descriptorWorldSlug,
      UUID associationSelectedCommitId,
      String associationWorkflowId) {
    var request = request(new ExactReplay(VERSION, COMMIT, "selected-workflow", digest('a')));
    var association = mock(StartSessionTemplateAssociationReadEvidence.Association.class);
    when(association.canonicalTenantId()).thenReturn(TENANT);
    when(association.templateId()).thenReturn(91L);
    when(association.canonicalVersionId()).thenReturn(VERSION);
    when(association.selectedCommitId()).thenReturn(associationSelectedCommitId);
    when(association.publishWorkflowId()).thenReturn(associationWorkflowId);
    when(association.sourceOperationId()).thenReturn(associationSourceOperationId);
    when(association.sourceEvidenceDigest()).thenReturn(digest('a'));
    when(association.worldSlug()).thenReturn("world");

    var associationRead = mock(StartSessionTemplateAssociationReadEvidence.Result.class);
    when(associationRead.request()).thenReturn(request);
    when(associationRead.association()).thenReturn(association);

    var authoredWorld = mock(AuthoredWorldLaunchDescriptorEvidence.class);
    when(authoredWorld.worldSlug()).thenReturn(descriptorWorldSlug);
    when(authoredWorld.authoredWorldSourceOperationId())
        .thenReturn(uuid("66666666-6666-4666-8666-666666666666"));
    when(authoredWorld.authoredWorldSourceEvidenceDigest()).thenReturn(digest('a'));
    when(authoredWorld.canonicalTenantId()).thenReturn(TENANT);
    when(authoredWorld.versionId()).thenReturn(23L);
    when(authoredWorld.gameTemplateId()).thenReturn(91L);

    var descriptor = mock(ResolvedLaunchDescriptorDto.class);
    when(descriptor.controlPlaneRequestId()).thenReturn("launch-descriptor-test");
    when(descriptor.canonicalTenantId()).thenReturn(TENANT.toString());
    when(descriptor.gameTemplateId()).thenReturn(91L);
    when(descriptor.authoredWorldBinding()).thenReturn(authoredWorld);
    // Structural projection fixtures only; Common integrity checks do not authenticate a producer.
    List<AuthoredInitialActorCoreProjection> projections =
        java.util.stream.IntStream.range(0, actorCoreBindings.size())
            .mapToObj(index ->
                AuthoredInitialActorCoreProjection.fromValidatedBinding(
                    UUID.nameUUIDFromBytes(
                        (index + ":" + actorCoreBindings.get(index).digest())
                            .getBytes(StandardCharsets.UTF_8)),
                    actorCoreBindings.get(index)))
            .toList();
    return new StartSessionLaunchDescriptorProducer.ResolvedBinding(
        request, associationRead, descriptor, projections);
  }

  private static SelectedActorCoreFixture selectedActorCoreSource() {
    var target =
        new TargetProof(
            TENANT, VERSION, 23L, "private-owner-key", 42L, "private-owner-key", "NEW_GAME_ROW");
    String policyJson =
        "{\"schemaVersion\":3,\"worldSlug\":\"world\",\"worldDisplayName\":\"World\",\"realmSlug\":\"realm-z\",\"realmDisplayName\":\"Realm"
            + " Z\",\"visible\":true,"
            + "\"publicProduction\":true,\"stateScope\":\"SHARED\",\"entryPolicy\":\"PLAYER_CREATED\","
            + "\"creationDescriptor\":{\"schemaVersion\":1,\"descriptorId\":\"11111111-1111-4111-8111-111111111111\","
            + "\"descriptorRevisionId\":\"22222222-2222-4222-8222-222222222222\","
            + "\"inputKind\":\"EMPTY_OBJECT\",\"dependencies\":[]},"
            + "\"initialActorCore\":{\"displayName\":\"Wayfarer\",\"dispositionKey\":\"newcomer\"}}";
    String earlierPolicyJson =
        policyJson
            .replace("realm-z", "realm-a")
            .replace("Realm Z", "Realm A")
            .replace("11111111-1111-4111-8111-111111111111", "12111111-1111-4111-8111-111111111111")
            .replace(
                "22222222-2222-4222-8222-222222222222", "23222222-2222-4222-8222-222222222222");
    String policyPayload =
        RealmPolicySource.canonical(
            Map.of(
                "revisionKind",
                RealmPolicySource.REVISION_KIND,
                "logicalRevisionId",
                "selected-policy-r3",
                "policy",
                RealmPolicySource.tree(policyJson)));
    var disposition = new Disposition("newcomer", List.of(), "welcome");
    var feedback =
        new Feedback(
            "welcome",
            "actor.created",
            Audience.SOURCE_ACTOR,
            "actor.created",
            "Welcome, traveler.",
            List.of(),
            Visibility.PUBLIC,
            ReplayPolicy.EFFECT_IDEMPOTENT);
    List<RevisionPayload> revisions =
        List.of(
            new RevisionPayload(
                "0",
                uuid("55555555-5555-4555-8555-555555555555"),
                Owner.GAME_DESIGN_CONTROL_PLANE,
                policyPayload),
            new RevisionPayload(
                "1",
                uuid("56555555-5555-4555-8555-555555555556"),
                Owner.GAME_DESIGN_CONTROL_PLANE,
                RealmPolicySource.canonical(
                    Map.of(
                        "revisionKind",
                        RealmPolicySource.REVISION_KIND,
                        "logicalRevisionId",
                        "selected-policy-r2",
                        "policy",
                        RealmPolicySource.tree(earlierPolicyJson)))),
            new RevisionPayload(
                "2",
                uuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
                Owner.GAME_DESIGN_CONTROL_PLANE,
                GameplayRuleSource.upsertPayload(disposition)),
            new RevisionPayload(
                "3",
                uuid("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
                Owner.GAME_DESIGN_CONTROL_PLANE,
                GameplayRuleSource.upsertPayload(feedback)));
    List<AffectedUnit> affectedUnits =
        List.of(
            new AffectedUnit(
                Owner.GAME_DESIGN_CONTROL_PLANE,
                RealmPolicySource.SCOPE,
                VERSION.toString(),
                RealmPolicySource.SCOPE,
                "effective",
                "0"),
            new AffectedUnit(
                Owner.GAME_DESIGN_CONTROL_PLANE,
                GameplayRuleSource.SCOPE,
                VERSION.toString(),
                GameplayRuleSource.SCOPE,
                GameplayRuleSource.SCOPE_ID,
                "0"));
    DraftCommitBinding originBinding =
        DraftCommitBinding.create(
            target,
            uuid("77777777-7777-4777-8777-777777777777"),
            uuid("abababab-abab-4bab-8bab-abababababab"),
            "base-commit-0",
            revisions,
            affectedUnits);
    DraftCommitBinding binding =
        DraftCommitBinding.create(
            target,
            uuid("88888888-8888-4888-8888-888888888888"),
            COMMIT,
            originBinding.commitId().toString(),
            List.of(
                new RevisionPayload(
                    "0",
                    uuid("98989898-9898-4989-8989-989898989898"),
                    Owner.WORLD_MANAGEMENT,
                    "{}")),
            List.of(
                new AffectedUnit(
                    Owner.WORLD_MANAGEMENT, "WORLD_REVISION", "world", "WORLD", "world", "0")));
    var policySources =
        List.of(
            RealmPolicySource.revision(originBinding, revisions.get(0)),
            RealmPolicySource.revision(originBinding, revisions.get(1)));
    var policySnapshot =
        new net.firedevops.firemud.common.gamedesign.RealmPolicySnapshot(
            binding, "1", policySources);
    List<GameplayRuleSource.Entry> inheritedRules =
        GameplayRuleSource.replay(List.of(), originBinding);
    var rulesSnapshot =
        new GameplayRuleSnapshot(
            binding,
            "1",
            originBinding.commitId(),
            uuid("cccccccc-cccc-4ccc-8ccc-cccccccccccc"),
            GameplayRuleSource.replay(inheritedRules, binding));
    return new SelectedActorCoreFixture(binding, policySnapshot, rulesSnapshot);
  }

  private static PublishedReleaseBundleDto completeReleaseDto() throws Exception {
    var target = selectedActorCoreSource().binding().target();
    var worldEvidence = PublishedWorldSelectorFixtures.evidence(target);
    String artifactDigest = digest('c');
    return new PublishedReleaseBundleDto(
        17L,
        "private-owner-key",
        23L,
        12,
        "v2",
        worldEvidence.request().publishWorkflowId(),
        digest('e'),
        List.of("branding/logo"),
        PublishedWorldSelectorFixtures.participants(
            1L, worldEvidence, AuthoredWorldReleaseAttestationEvidence.SELECTOR_SCHEMA_VERSION),
        List.of("look"),
        "generation-config-r1",
        false,
        null,
        java.time.LocalDateTime.parse("2026-10-18T00:00:00"),
        target.canonicalTenantId(),
        target.canonicalVersionId(),
        "release-bundle-ref",
        1,
        List.of(
            new PublishedArtifactDigest(
                "branding/logo",
                "IMAGE",
                "artifacts/sha256/" + artifactDigest.substring("sha256:".length()),
                artifactDigest,
                "image/png",
                1)),
        worldEvidence);
  }

  private static PublishedReleaseBundleDto incompleteReleaseDto() {
    return new PublishedReleaseBundleDto(
        17L,
        "private-owner-key",
        23L,
        12,
        "v1",
        "legacy-workflow",
        digest('e'),
        List.of(),
        List.of(),
        List.of("look"),
        "generation-config-r1",
        false,
        null,
        java.time.LocalDateTime.parse("2026-10-18T00:00:00"),
        TENANT,
        VERSION,
        "release-bundle-ref",
        null,
        null);
  }

  private static PublishedReleaseBundleDto withParticipants(
      PublishedReleaseBundleDto dto, List<PublishParticipantDigestDto> participants) {
    return new PublishedReleaseBundleDto(
        dto.id(),
        dto.tenantId(),
        dto.versionId(),
        dto.versionNumber(),
        dto.attestationSchemaVersion(),
        dto.publishWorkflowId(),
        dto.manifestHash(),
        dto.requiredManifestAssetKeys(),
        participants,
        dto.commandDefinitions(),
        dto.generationConfigRevision(),
        dto.scriptOnly(),
        dto.scriptPatchVersion(),
        dto.publishedAt(),
        dto.canonicalTenantId(),
        dto.canonicalVersionId(),
        dto.publishedReleaseBundleRef(),
        dto.manifestSchemaVersion(),
        dto.artifactDigests(),
        dto.worldPublishedStartLocationEvidence());
  }

  private static GameDesignPublicationTerminalEvidence.ReleaseContent expectedReleaseContent(
      PublishedReleaseBundleDto dto) {
    var participants =
        dto.participantDigests().stream()
            .map(value ->
                new GameDesignPublicationTerminalEvidence.Participant(
                    value.participantKey(),
                    value.scopeValue(),
                    value.baseVersionId(),
                    value.appliedCommitId(),
                    value.contentDigest(),
                    value.digestSchemaVersion(),
                    value.abilitySchemaDigest(),
                    value.errorCode(),
                    value.errorMessage()))
            .toList();
    var artifacts =
        dto.artifactDigests().stream()
            .map(value ->
                new AuthoredWorldReleaseAttestationEvidence.Artifact(
                    value.usageKey(),
                    value.artifactKind(),
                    value.immutableObjectKey(),
                    value.contentDigest(),
                    value.contentType(),
                    value.artifactSchemaVersion()))
            .toList();
    return new GameDesignPublicationTerminalEvidence.ReleaseContent(
        dto.canonicalTenantId(),
        dto.canonicalVersionId(),
        dto.publishedReleaseBundleRef(),
        dto.versionNumber(),
        dto.attestationSchemaVersion(),
        dto.publishWorkflowId(),
        dto.manifestHash(),
        dto.manifestSchemaVersion(),
        artifacts,
        dto.requiredManifestAssetKeys(),
        participants,
        dto.commandDefinitions(),
        dto.generationConfigRevision(),
        dto.worldPublishedStartLocationEvidence());
  }

  private static StartSessionLaunchDescriptorProducer producer() {
    return new StartSessionLaunchDescriptorProducer(
        mock(DSLContext.class),
        mock(PlatformTransactionManager.class),
        NAMESPACE,
        mock(StartSessionTemplateAssociationReadService.class),
        mock(PublishedReleaseBundleService.class),
        JSON);
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private record SelectedActorCoreFixture(
      DraftCommitBinding binding,
      net.firedevops.firemud.common.gamedesign.RealmPolicySnapshot policySnapshot,
      GameplayRuleSnapshot gameplayRules) {}

  private static void withPeer(Runnable action, String workload) {
    var peer =
        new GrpcPeerIdentity(
            "spiffe://firemud/ns/" + NAMESPACE + "/sa/" + workload, NAMESPACE, workload);
    Context context = Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
    Context previous = context.attach();
    try {
      action.run();
    } finally {
      context.detach(previous);
    }
  }

  private static StartSessionTemplateAssociationReadEvidence.Request request(
      StartSessionTemplateAssociationReadEvidence.Selection selection) {
    return new StartSessionTemplateAssociationReadEvidence.Request(
        1,
        NAMESPACE,
        uuid("01111111-1111-4111-8111-111111111111"),
        postTuple("launch-descriptor-test").canonicalBytes(),
        ATTEMPT,
        FENCE,
        selection);
  }

  private static StartSessionPostAuthorizationExecutionTuple postTuple(String requestId) {
    StartSessionPreAuthorizationReservationTuple pre =
        StartSessionPreAuthorizationReservationTuple.createHuman(
            requestId,
            ACTOR,
            new StartSessionOperatorAction(
                StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_ID,
                StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_VERSION,
                new StartSessionOperatorAction.Scope(TENANT, NAMESPACE),
                new StartSessionOperatorAction.Target(91L, TARGET_OWNER),
                StartSessionOperatorAction.ExpectedVersion.ABSENT,
                new StartSessionOperatorAction.Mutation(
                    StartSessionOperatorAction.ClientIp.absent()),
                "exact StartSession descriptor selection"));
    return StartSessionPostAuthorizationExecutionTuple.createHuman(
        pre,
        "spiffe://firemud/ns/" + NAMESPACE + "/sa/logging-admin-service",
        "arfp/v1/test-key/" + "b".repeat(64),
        RESERVATION_OWNER,
        19L,
        authorityBundle(pre),
        new StartSessionAuthorityEvidenceBundle.BundleReference(
            StartSessionAuthorityEvidenceBundle.BUNDLE_VERSION,
            "17",
            "23",
            "18446744073709551615"));
  }

  private static byte[] authorityBundle(StartSessionPreAuthorizationReservationTuple tuple) {
    String tenant = TENANT.toString();
    Map<String, Object> value =
        Map.of(
            "bundleVersion",
            StartSessionAuthorityEvidenceBundle.BUNDLE_VERSION,
            "authorityScope",
            Map.of(
                "scope", Map.of("tenantId", tenant, "targetNamespace", NAMESPACE),
                "actionFamily", tuple.actionFamily(),
                "applicableAccountId", ACTOR.toString(),
                "applicableTenantId", tenant),
            "accountProjectionEvidence",
            Map.of(
                "sourceType", "ACCOUNT",
                "sourceEvidenceId", digest('a'),
                "sourceEvidenceVersion", "17",
                "projectionStatus", "CURRENT",
                "evaluatedAt", "2026-10-09T00:00:00Z",
                "expiresAt", "2026-10-09T00:05:00Z"),
            "issuanceOperationIdentity",
            Map.of(
                "issuanceOperationId", ISSUANCE_ID.toString(),
                "controlPlaneRequestId", tuple.controlPlaneRequestId(),
                "actionFamilyRequestIdentity",
                    Map.of(
                        "requestIdentityKind",
                        "controlPlaneRequestId",
                        "requestId",
                        tuple.controlPlaneRequestId()),
                "mutationDigest", tuple.mutationDigest()),
            "issuanceKind",
            "human_operator",
            "authorityTuple",
            Map.of(
                "issuerAuthGeneration", 1L,
                "accountAuthorityGeneration", 2L,
                "tenantAuthorityGeneration", Map.of(tenant, 3L),
                "membershipAuthorityGeneration", Map.of(tenant, 4L),
                "privateRealmGrantVersions", List.of()),
            "membershipVersion",
            Map.of(tenant, 5L),
            "issuanceFence",
            "23",
            "issuanceEvidence",
            Map.of(
                "evidenceType",
                StartSessionAuthorityEvidenceBundle.HUMAN_EVIDENCE_TYPE,
                "actorAccountId",
                ACTOR.toString(),
                "controlUiTokenJti",
                TOKEN_JTI.toString(),
                "role",
                "tenantAdmin",
                "accountGeneration",
                "2",
                "tenantGeneration",
                "3"));
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (IOException invalid) {
      throw new IllegalStateException(invalid);
    }
  }

  private static UUID uuid(String value) {
    return UUID.fromString(value);
  }

  private static String digest(char value) {
    return "sha256:" + String.valueOf(value).repeat(64);
  }
}
