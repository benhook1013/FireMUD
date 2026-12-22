package net.firedevops.firemud.accountservice.charactercreate;

import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.NAMESPACE;
import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.digest;
import static net.firedevops.firemud.accountservice.charactercreate.AccountCharacterCreateOwnerSourceFixture.fixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.Status;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import net.firedevops.firemud.accountservice.dto.CanonicalJoinScopeV2;
import net.firedevops.firemud.common.operator.CharacterCreateOperatorActionCodec;
import net.firedevops.firemud.gamesession.v1.ReadCharacterCreatePublicSourceRequest;
import net.firedevops.firemud.gamesession.v1.ReadCharacterCreatePublicSourceResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Actual closed source/strict action codec proof with controlled principal, scope verification and
 * authenticated-transport capability mocks. The complete owner-shaped fixture is copied from the
 * native source-client test; this does not establish genuine publication, bootstrap or scope
 * custody.
 */
class AccountCharacterCreateSourceResolverTest {
  private static final String OPAQUE_SCOPE = "Issued.Scope.Mixed_CASE-opaque";
  private final UUID account = UUID.randomUUID();
  private final AccountCharacterCreatePrincipal principal =
      mock(AccountCharacterCreatePrincipal.class);
  private final AccountCharacterCreateScopeService scopes =
      mock(AccountCharacterCreateScopeService.class);
  private final AccountCharacterCreatePublicSourceClient sources =
      mock(AccountCharacterCreatePublicSourceClient.class);
  private AccountCharacterCreateOwnerSourceFixture.Fixture fixture;
  private CanonicalJoinScopeV2 scope;
  private AccountCharacterCreateSourceResolver resolver;

  @BeforeEach
  void setUp() throws Exception {
    fixture = fixture();
    scope = scope(fixture.request());
    resolver = new AccountCharacterCreateSourceResolver(NAMESPACE, scopes, sources);
    when(principal.authenticateCurrentAccount()).thenReturn(account);
    when(scopes.verify(principal, OPAQUE_SCOPE)).thenReturn(scope);
    // This stub echoes only the outer request. Nested World evidence remains fixture-constant.
    when(sources.read(any()))
        .thenAnswer(invocation ->
            authenticated(
                fixture.response().toBuilder()
                    .setRequest((ReadCharacterCreatePublicSourceRequest) invocation.getArgument(0))
                    .build()));
  }

  @Test
  void buildsStrictActionFromEntireActualSourceAndRetainsEveryOwnerByte() throws Exception {
    var resolved = resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE);
    var response =
        ReadCharacterCreatePublicSourceResponse.parseFrom(resolved.originalSourceReadback());
    var action = CharacterCreateOperatorActionCodec.decode(resolved.actionBytes());
    assertThat(CharacterCreateOperatorActionCodec.encode(action))
        .containsExactly(resolved.actionBytes());
    assertThat(resolved.originalSourceReadback()).containsExactly(response.toByteArray());
    assertThat(response.getAuthoredSource().toByteArray())
        .containsExactly(fixture.response().getAuthoredSource().toByteArray());
    assertThat(response.getWorldLifecycleEvidence())
        .isEqualTo(fixture.response().getWorldLifecycleEvidence());
    assertThat(response.getCatalog()).isEqualTo(fixture.response().getCatalog());
    assertThat(response.getPointer()).isEqualTo(fixture.response().getPointer());
    assertThat(action.target().accountId()).isEqualTo(account.toString());
    assertThat(action.expectedVersion().evaluatedAt())
        .isEqualTo(Instant.parse(scope.evaluatedAt()));
    assertThat(action.expectedVersion().connectScopeExpiresAt())
        .isEqualTo(Instant.parse(scope.connectScopeExpiresAt()));
    assertThat(action.expectedVersion().activeLifecycleEpoch()).isEqualTo("7");
    assertThat(action.mutation().canonicalCreationInput()).isEqualTo("{}");
    var projection = fixture.authored().projections().getFirst();
    var authored = action.mutation().authoredSource();
    assertThat(authored.bindingId()).isEqualTo(projection.bindingId().toString());
    assertThat(authored.bindingDigest()).isEqualTo(projection.bindingDigest());
    assertThat(authored.policy().canonicalPolicyJson())
        .isEqualTo(projection.policy().canonicalJson());
    assertThat(authored.core().canonicalJson()).isEqualTo(projection.core().canonicalJson());
    assertThat(authored.descriptor().canonicalJson())
        .isEqualTo(projection.descriptor().canonicalJson());
    assertThat(authored.disposition().definitionJson())
        .isEqualTo(projection.disposition().definitionJson());
    assertThat(authored.safeFeedback().definitionJson())
        .isEqualTo(projection.safeFeedback().definitionJson());
    assertThat(authored.disposition().revisionOrder())
        .isEqualTo(projection.disposition().revisionOrder());
    assertThat(authored.safeFeedback().revisionOrder())
        .isEqualTo(projection.safeFeedback().revisionOrder());
    var requested = ArgumentCaptor.forClass(ReadCharacterCreatePublicSourceRequest.class);
    verify(sources).read(requested.capture());
    var request = requested.getValue();
    assertThat(request.getReadRequestId()).isNotEqualTo(fixture.request().getReadRequestId());
    assertThat(request.toBuilder().setReadRequestId(fixture.request().getReadRequestId()).build())
        .isEqualTo(fixture.request());
    var order = org.mockito.Mockito.inOrder(principal, scopes, sources);
    order.verify(principal).authenticateCurrentAccount();
    order.verify(scopes).verify(principal, OPAQUE_SCOPE);
    order.verify(sources).read(request);
  }

  @Test
  void namespacePrincipalScopeAccountAndExpiryFailuresCannotReadSource() {
    assertThatThrownBy(() -> resolver.resolvePublicProduction("other", principal, OPAQUE_SCOPE))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, null, OPAQUE_SCOPE))
        .isInstanceOf(RuntimeException.class);
    when(principal.authenticateCurrentAccount()).thenReturn(UUID.randomUUID());
    assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
        .isInstanceOf(RuntimeException.class);
    when(principal.authenticateCurrentAccount()).thenReturn(account);
    var otherScope =
        new CanonicalJoinScopeV2(
            "other-opaque",
            account,
            scope.tenantId(),
            scope.realmId(),
            scope.tenantSlug(),
            scope.worldSlug(),
            scope.realmSlug(),
            scope.playableStateNamespaceId(),
            scope.playableStateScope(),
            scope.gameInstanceId(),
            scope.catalogRevision(),
            scope.pointerVersion(),
            scope.evaluatedAt(),
            scope.connectScopeExpiresAt());
    when(scopes.verify(principal, OPAQUE_SCOPE)).thenReturn(otherScope);
    assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
        .isInstanceOf(RuntimeException.class);
    var isolated =
        new CanonicalJoinScopeV2(
            OPAQUE_SCOPE,
            account,
            scope.tenantId(),
            scope.realmId(),
            scope.tenantSlug(),
            scope.worldSlug(),
            scope.realmSlug(),
            scope.playableStateNamespaceId(),
            "ISOLATED",
            scope.gameInstanceId(),
            scope.catalogRevision(),
            scope.pointerVersion(),
            scope.evaluatedAt(),
            scope.connectScopeExpiresAt());
    when(scopes.verify(principal, OPAQUE_SCOPE)).thenReturn(isolated);
    assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
        .isInstanceOf(RuntimeException.class);
    when(scopes.verify(principal, OPAQUE_SCOPE))
        .thenThrow(Status.PERMISSION_DENIED.withDescription("scope expired").asRuntimeException());
    assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
        .hasMessageContaining("scope expired");
    verifyNoInteractions(sources);
  }

  @Test
  void everyIssuedSelectorAndOriginalTimeMustMatchTheActualSourceEcho() {
    for (var change :
        List.<UnaryOperator<ReadCharacterCreatePublicSourceRequest.Builder>>of(
            request -> request.setTargetNamespace("other"),
            request -> request.setReadRequestId(UUID.randomUUID().toString()),
            request -> request.setCanonicalTenantId(UUID.randomUUID().toString()),
            request -> request.setRealmId(UUID.randomUUID().toString()),
            request -> request.setWorldSlug("other"),
            request -> request.setRealmSlug("other"),
            request -> request.setPlayableStateNamespaceId(UUID.randomUUID().toString()),
            request -> request.setPlayableStateScope("ISOLATED"),
            request -> request.setCanonicalGameInstanceId(UUID.randomUUID().toString()),
            request -> request.setCatalogRevision(4),
            request -> request.setPointerVersion(6),
            request -> request.setEvaluatedAt("2026-10-24T00:00:01Z"),
            request -> request.setConnectScopeExpiresAt("2026-10-24T00:06:00Z"))) {
      doAnswer(
              invocation -> {
                ReadCharacterCreatePublicSourceRequest request = invocation.getArgument(0);
                return authenticated(
                    fixture.response().toBuilder()
                        .setRequest(change.apply(request.toBuilder()))
                        .build());
              })
          .when(sources)
          .read(any());
      assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
          .isInstanceOf(RuntimeException.class);
    }
  }

  @Test
  void completeOwnerSourcesMustRefusePolicyTargetEpochAndPublicationSubstitution() {
    var good = fixture.response();
    for (var changed :
        List.of(
            good.toBuilder()
                .setCatalog(good.getCatalog().toBuilder().setTenantSlug("other"))
                .build(),
            good.toBuilder()
                .setCatalog(good.getCatalog().toBuilder().setPublicProduction(false))
                .build(),
            good.toBuilder().setCatalog(good.getCatalog().toBuilder().setVisible(false)).build(),
            good.toBuilder()
                .setCatalog(good.getCatalog().toBuilder().setStateScope("ISOLATED"))
                .build(),
            good.toBuilder()
                .setCatalog(good.getCatalog().toBuilder().setCharacterCreationPolicy("PRESEEDED"))
                .build(),
            good.toBuilder()
                .setCatalog(good.getCatalog().toBuilder().setCatalogRevision(4))
                .build(),
            good.toBuilder().setPointer(good.getPointer().toBuilder().setPointerVersion(6)).build(),
            good.toBuilder()
                .setPointer(good.getPointer().toBuilder().setAdmissionState("CLOSED"))
                .build(),
            good.toBuilder().setCanonicalVersionId(UUID.randomUUID().toString()).build(),
            good.toBuilder().setActiveLifecycleEpoch(8).build(),
            good.toBuilder().setOriginalOwnerFence(9).build(),
            good.toBuilder().setOriginalOwnerAttemptId(UUID.randomUUID().toString()).build(),
            good.toBuilder().setOriginalControlPlaneRequestId("substituted").build(),
            good.toBuilder().clearAuthoredSource().build(),
            good.toBuilder()
                .setAuthoredSource(good.getAuthoredSource().toBuilder().clearProjections())
                .build(),
            good.toBuilder()
                .setAuthoredSource(
                    good.getAuthoredSource().toBuilder()
                        .addProjections(good.getAuthoredSource().getProjections(0)))
                .build(),
            good.toBuilder().setWorldLifecycleEvidence(ByteString.copyFromUtf8("{}")).build(),
            good.toBuilder().setUnknownFields(unknown()).build())) {
      doAnswer(invocation ->
              authenticated(
                  changed.toBuilder()
                      .setRequest(
                          (ReadCharacterCreatePublicSourceRequest) invocation.getArgument(0))
                      .build()))
          .when(sources)
          .read(any());
      assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
          .isInstanceOf(RuntimeException.class);
    }
  }

  @Test
  void competingSubmissionMatchesWhenOnlyOuterReadCorrelationDiffers() {
    var retained = intent(resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE));
    var independentlyResolved =
        resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE);
    var competing =
        new AccountCharacterCreateIntent(
            retained.operationId(),
            retained.createCharacterRequestId(),
            retained.connectScopeId(),
            retained.accountId(),
            independentlyResolved.actionBytes(),
            CharacterCreateOperatorActionCodec.mutationDigest(independentlyResolved.actionBytes()),
            independentlyResolved.originalSourceReadback());

    // This proves the outer-only comparison, not owner-generated nested read correlations.
    assertThat(retained.sameBinding(competing)).isFalse();
    assertThat(retained.sameCompetingSubmission(competing)).isTrue();
    resolver.requireExactOriginalSource(retained);
  }

  @Test
  void historicalRereadUsesExactOriginalRequestAndFullBytesWithoutScopeOrClockRefresh()
      throws Exception {
    var resolved = resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE);
    var intent = intent(resolved);
    var original =
        ReadCharacterCreatePublicSourceResponse.parseFrom(intent.originalSourceReadback());
    clearInvocations(principal, scopes, sources);

    resolver.requireExactOriginalSource(intent);

    verify(sources).read(original.getRequest());
    verifyNoInteractions(principal, scopes);
    // Metadata omitted by the action itself is still exact historical source authority.
    doReturn(
            authenticated(
                original.toBuilder()
                    .setCatalog(original.getCatalog().toBuilder().setReceiptDigest(digest('f')))
                    .build()))
        .when(sources)
        .read(original.getRequest());
    assertThatThrownBy(() -> resolver.requireExactOriginalSource(intent))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void malformedNoncanonicalAndReboundRetainedSourceFailsBeforeReread() throws Exception {
    var resolved = resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE);
    var original =
        ReadCharacterCreatePublicSourceResponse.parseFrom(resolved.originalSourceReadback());
    clearInvocations(sources);
    // Duplicate schema tag is parseable, but its closed roundtrip differs.
    byte[] duplicate =
        Arrays.copyOf(
            resolved.originalSourceReadback(), resolved.originalSourceReadback().length + 2);
    duplicate[duplicate.length - 2] = 8;
    duplicate[duplicate.length - 1] = 1;
    for (byte[] invalid :
        List.of(
            new byte[] {1},
            duplicate,
            original.toBuilder().setUnknownFields(unknown()).build().toByteArray(),
            original.toBuilder().setActiveLifecycleEpoch(8).build().toByteArray())) {
      var changed =
          new AccountCharacterCreateIntent(
              UUID.randomUUID(),
              UUID.randomUUID(),
              OPAQUE_SCOPE,
              account,
              resolved.actionBytes(),
              CharacterCreateOperatorActionCodec.mutationDigest(resolved.actionBytes()),
              invalid);
      assertThatThrownBy(() -> resolver.requireExactOriginalSource(changed))
          .isInstanceOf(RuntimeException.class);
    }
    verifyNoInteractions(sources);
  }

  @Test
  void unavailableOwnerAndSourceOnlyDelegationRemainFailClosed() {
    doThrow(Status.UNAVAILABLE.asRuntimeException()).when(sources).read(any());
    assertThatThrownBy(() -> resolver.resolvePublicProduction(NAMESPACE, principal, OPAQUE_SCOPE))
        .hasMessageContaining("UNAVAILABLE");
    clearInvocations(sources);
    assertThatThrownBy(() -> resolver.delegateProtected(null, null))
        .hasMessageContaining("UNAVAILABLE");
    verifyNoInteractions(sources);
  }

  private AccountCharacterCreateIntent intent(
      AccountCharacterCreateOwnerClients.ResolvedSource source) {
    return new AccountCharacterCreateIntent(
        UUID.randomUUID(),
        UUID.randomUUID(),
        OPAQUE_SCOPE,
        account,
        source.actionBytes(),
        CharacterCreateOperatorActionCodec.mutationDigest(source.actionBytes()),
        source.originalSourceReadback());
  }

  private CanonicalJoinScopeV2 scope(ReadCharacterCreatePublicSourceRequest request) {
    return new CanonicalJoinScopeV2(
        OPAQUE_SCOPE,
        account,
        UUID.fromString(request.getCanonicalTenantId()),
        UUID.fromString(request.getRealmId()),
        fixture.response().getCatalog().getTenantSlug(),
        request.getWorldSlug(),
        request.getRealmSlug(),
        UUID.fromString(request.getPlayableStateNamespaceId()),
        request.getPlayableStateScope(),
        UUID.fromString(request.getCanonicalGameInstanceId()),
        request.getCatalogRevision(),
        request.getPointerVersion(),
        request.getEvaluatedAt(),
        request.getConnectScopeExpiresAt());
  }

  private static AccountCharacterCreatePublicSourceClient.AuthenticatedSource authenticated(
      ReadCharacterCreatePublicSourceResponse response) {
    var capability = mock(AccountCharacterCreatePublicSourceClient.AuthenticatedSource.class);
    when(capability.response()).thenReturn(response);
    return capability;
  }

  private static UnknownFieldSet unknown() {
    return UnknownFieldSet.newBuilder()
        .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
        .build();
  }
}
