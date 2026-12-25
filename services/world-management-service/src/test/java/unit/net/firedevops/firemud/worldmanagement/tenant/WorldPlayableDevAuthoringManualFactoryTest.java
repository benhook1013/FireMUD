package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.Status;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitOrderReadClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadClient;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionReadClient;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.v1.ReadSelectedOwnerWorldInventoryRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadSelectedOwnerWorldInventoryResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalDraftGraphApplyServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalCompletionServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublishedStartLocationReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedDraftPublicationFreezeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedOwnerInventoryReadServiceGrpc;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/** Target and opt-in admission only; no owner proof, database, or mTLS listener. */
class WorldPlayableDevAuthoringManualFactoryTest {
  private final UUID tenant = UUID.randomUUID();
  private final UUID version = UUID.randomUUID();
  private final WorldPlayableDevAuthoringManualFactory.Target target =
      new WorldPlayableDevAuthoringManualFactory.Target(tenant, version, 7L);

  @Test
  void refusesDefaultOffAndNonDevBeforeConstructingAnyOwner() {
    assertThatThrownBy(() ->
            WorldPlayableDevAuthoringManualFactory.create(
                false, "playable-dev", target, null, null, null, null, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            WorldPlayableDevAuthoringManualFactory.create(
                true, "production", target, null, null, null, null, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            WorldPlayableDevAuthoringManualFactory.create(
                true, "dev", target, null, null, null, null, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            WorldPlayableDevAuthoringManualFactory.create(
                true, "playable-dev", null, null, null, null, null, null))
        .isInstanceOf(IllegalStateException.class);
    WorldPlayableDevAuthoringManualFactory.requireEnabled(true, "playable-dev", target);
  }

  @Test
  void scopeRequiresAllThreeIdentitiesAndOriginalFreshSourceKind() {
    assertThat(target.matches(proof(tenant, version, 7L, "NEW_GAME_ROW"))).isTrue();
    assertThat(target.matches(proof(UUID.randomUUID(), version, 7L, "NEW_GAME_ROW"))).isFalse();
    assertThat(target.matches(proof(tenant, UUID.randomUUID(), 7L, "NEW_GAME_ROW"))).isFalse();
    assertThat(target.matches(proof(tenant, version, 8L, "NEW_GAME_ROW"))).isFalse();
    assertThat(target.matches(proof(tenant, version, 7L, "RETAINED_GAME_V29"))).isFalse();
    assertThat(target.matchesIdentity(tenant, version)).isTrue();
    assertThat(target.matchesIdentity(tenant, UUID.randomUUID())).isFalse();
  }

  @Test
  void explicitCompositionExposesOnlyTheSevenDistinctReceiversAndNoMainWorldService() {
    var components = components();
    var names =
        components.services().stream()
            .map(service -> service.bindService().getServiceDescriptor().getName())
            .toList();
    assertThat(names)
        .containsExactlyInAnyOrder(
            WorldOriginalDraftGraphApplyServiceGrpc.SERVICE_NAME,
            WorldDraftTerminalReadServiceGrpc.SERVICE_NAME,
            WorldSelectedDraftPublicationFreezeServiceGrpc.SERVICE_NAME,
            WorldSelectedOwnerInventoryReadServiceGrpc.SERVICE_NAME,
            WorldPublishedStartLocationReadServiceGrpc.SERVICE_NAME,
            WorldPublicationTerminalCompletionServiceGrpc.SERVICE_NAME,
            WorldPublicationTerminalReadServiceGrpc.SERVICE_NAME);
    assertThat(names).noneMatch(name -> name.endsWith(".WorldManagementService"));
  }

  /** Entity and Automation copy selected World content; Game Logic reads none of it. */
  @Test
  void onlyEntityAndAutomationCanReadTheSelectedOwnerInventory() {
    assertThat(refusalFor("entity-management-service")).isEmpty();
    assertThat(refusalFor("automation-scripting-service")).isEmpty();
    assertThat(refusalFor("game-logic-service")).contains(Status.Code.PERMISSION_DENIED);
    assertThat(refusalFor("game-design-service")).contains(Status.Code.PERMISSION_DENIED);
  }

  @SuppressWarnings("unchecked")
  private Optional<Status.Code> refusalFor(String service) {
    var descriptor =
        WorldSelectedOwnerInventoryReadServiceGrpc.getReadSelectedOwnerWorldInventoryMethod();
    var method =
        (ServerMethodDefinition<
                ReadSelectedOwnerWorldInventoryRequest, ReadSelectedOwnerWorldInventoryResponse>)
            components()
                .selectedOwnerInventory()
                .bindService()
                .getMethod(descriptor.getFullMethodName());
    ServerCall<ReadSelectedOwnerWorldInventoryRequest, ReadSelectedOwnerWorldInventoryResponse>
        call = mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(descriptor);
    var closed = new AtomicReference<Status.Code>();
    doAnswer(
            invocation -> {
              closed.set(invocation.<Status>getArgument(0).getCode());
              return null;
            })
        .when(call)
        .close(any(), any());
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/" + service)
                .orElseThrow())
        .run(() -> method.getServerCallHandler().startCall(call, new Metadata()));
    return Optional.ofNullable(closed.get());
  }

  private WorldPlayableDevAuthoringManualFactory.Components components() {
    var clients =
        new WorldPlayableDevAuthoringManualFactory.OwnerClients(
            mock(DraftCommitOrderReadClient.class),
            mock(AuthoredDraftPublishSelectionReadClient.class),
            mock(AuthoredWorldVersionStateClient.class),
            mock(AccountPublicationAuthorizationReadClient.class),
            mock(AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient.class),
            mock(GameDesignPublicationTerminalClient.class));
    return WorldPlayableDevAuthoringManualFactory.create(
        true,
        "playable-dev",
        target,
        mock(DSLContext.class),
        mock(PlatformTransactionManager.class),
        mock(WorldDraftDesignDigestService.class),
        new ObjectMapper(),
        clients);
  }

  private static DraftCommitBinding.TargetProof proof(
      UUID tenant, UUID version, long row, String kind) {
    return new DraftCommitBinding.TargetProof(
        tenant, version, row, tenant.toString(), 1L, tenant.toString(), kind);
  }
}
