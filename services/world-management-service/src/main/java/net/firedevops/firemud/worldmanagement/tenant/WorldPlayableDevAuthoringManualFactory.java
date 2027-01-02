package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.BindableService;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitOrderReadClient;
import net.firedevops.firemud.common.authoring.WorldDraftTerminalReadGrpcCodec;
import net.firedevops.firemud.common.authoring.WorldOriginalDraftGraphApplyGrpcCodec;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadClient;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionReadClient;
import net.firedevops.firemud.common.publication.GameDesignPublicationOperationBinding;
import net.firedevops.firemud.common.publication.SelectedOwnerWorldInventoryReadGrpcCodec;
import net.firedevops.firemud.common.publication.WorldPublicationTerminalCompletionGrpcCodec;
import net.firedevops.firemud.common.publication.WorldPublicationTerminalReadGrpcCodec;
import net.firedevops.firemud.common.publication.WorldSelectedDraftPublicationFreezeEvidence;
import net.firedevops.firemud.common.publication.WorldSelectedDraftPublicationFreezeGrpcCodec;
import net.firedevops.firemud.common.publication.WorldSelectedPublicationArtifactInventoryGrpcCodec;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.world.WorldPublishedStartLocationGrpcCodec;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.v1.ApplyOriginalDraftGraphRequest;
import net.firedevops.firemud.worldmanagement.v1.BeginVersionPublicationFreezeRequest;
import net.firedevops.firemud.worldmanagement.v1.CompleteVersionPublicationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadPublicationTerminalRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadSelectedOwnerWorldInventoryRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadSelectedPublicationArtifactInventoryRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldDraftTerminalOutcomeRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldPublishedStartLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.StageWorldPartRequest;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Explicit ordinary-dev authoring owner assembly. No component discovery, caller-created authority,
 * source provisioning, transport registration, or runtime activation is performed here.
 */
public final class WorldPlayableDevAuthoringManualFactory {
  private static final String NAMESPACE = "playable-dev";
  private static final String GAME_DESIGN = "game-design-service";
  private static final String ACCOUNT = "account-service";

  private WorldPlayableDevAuthoringManualFactory() {}

  /**
   * Initial owner-issued identity inputs only, never a commit, digest, fence or publication grant.
   */
  public record Target(UUID tenantId, UUID versionId, long gameDesignVersionRowId) {
    public Target {
      if (tenantId == null
          || versionId == null
          || tenantId.equals(new UUID(0L, 0L))
          || versionId.equals(new UUID(0L, 0L))
          || gameDesignVersionRowId <= 0) {
        throw new IllegalArgumentException("Exact ordinary-dev authored target required");
      }
    }

    boolean matches(DraftCommitBinding.TargetProof target) {
      return target != null
          && "NEW_GAME_ROW".equals(target.sourceProvenanceKind())
          && tenantId.equals(target.canonicalTenantId())
          && versionId.equals(target.canonicalVersionId())
          && gameDesignVersionRowId == target.gameDesignVersionRowId();
    }

    boolean matchesIdentity(UUID tenant, UUID version) {
      return tenantId.equals(tenant) && versionId.equals(version);
    }
  }

  /** The mount stays fixed. Only an immutable association with its very same intake extends it. */
  private record AuthoringScope(Target mounted, WorldAuthoredVersionIdentityRepository identities) {
    private boolean matchesIdentity(UUID tenant, UUID version) {
      return mounted.matchesIdentity(tenant, version) || associated(tenant, version, null);
    }

    private boolean matches(DraftCommitBinding.TargetProof proof) {
      return proof != null
          && "NEW_GAME_ROW".equals(proof.sourceProvenanceKind())
          && matches(
              proof.canonicalTenantId(),
              proof.canonicalVersionId(),
              proof.gameDesignVersionRowId());
    }

    private boolean matches(UUID tenant, UUID version, long row) {
      return mounted.matchesIdentity(tenant, version)
          ? mounted.gameDesignVersionRowId() == row
          : associated(tenant, version, row);
    }

    private boolean associated(UUID tenant, UUID version, Long row) {
      if (!mounted.tenantId().equals(tenant)) return false;
      return identities
          .readByCanonicalTarget(
              NAMESPACE, tenant, mounted.versionId(), mounted.gameDesignVersionRowId())
          .map(WorldAuthoredVersionIdentityReceipt::sourceIntakeReceipt)
          .flatMap(source ->
              identities
                  .readByCanonicalVersion(NAMESPACE, tenant, source.worldSlug(), version)
                  .filter(receipt ->
                      source.equals(receipt.sourceIntakeReceipt())
                          && (row == null || receipt.gameDesignVersionId() == row)))
          .isPresent();
    }

    private boolean matches(DraftAuthorizationFenceBinding account) {
      return matchesIdentity(account.tenantId(), account.versionId())
          && matches(
              DraftCommitBinding.fromStored(
                      new String(account.gameDesignBinding(), StandardCharsets.UTF_8),
                      account.inputDigest())
                  .target());
    }

    private boolean matches(WorldSelectedDraftPublicationFreezeEvidence.Request request) {
      return NAMESPACE.equals(request.targetNamespace())
          && matchesIdentity(request.canonicalTenantId(), request.canonicalVersionId())
          && matches(request.accountBinding().input().selection().target());
    }

    private boolean matchesOperation(byte[] operation) {
      return matches(
          GameDesignPublicationOperationBinding.fromStored(operation)
              .account()
              .input()
              .selection()
              .target());
    }
  }

  /**
   * The outer dev owner runner must supply its actual initialized, file-backed mTLS clients.
   * Concrete client types preserve authenticated peer checks; no fake verifier seam is exposed.
   */
  public record OwnerClients(
      DraftCommitOrderReadClient draftOrder,
      AuthoredDraftPublishSelectionReadClient selection,
      AuthoredWorldVersionStateClient versionState,
      AccountPublicationAuthorizationReadClient publicationOrder,
      AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient ownerClosure,
      GameDesignPublicationTerminalClient publicationTerminal) {
    public OwnerClients {
      Objects.requireNonNull(draftOrder);
      Objects.requireNonNull(selection);
      Objects.requireNonNull(versionState);
      Objects.requireNonNull(publicationOrder);
      Objects.requireNonNull(ownerClosure);
      Objects.requireNonNull(publicationTerminal);
    }
  }

  /** Receiver descriptors must be installed on an independently authorized dev-only mTLS server. */
  public record Components(
      BindableService draftGraph,
      BindableService draftTerminal,
      BindableService selectedFreezeAndInventory,
      BindableService selectedOwnerInventory,
      BindableService publishedStartLocation,
      BindableService publicationCompletion,
      BindableService publicationTerminal) {
    public List<BindableService> services() {
      return List.of(
          draftGraph,
          draftTerminal,
          selectedFreezeAndInventory,
          selectedOwnerInventory,
          publishedStartLocation,
          publicationCompletion,
          publicationTerminal);
    }
  }

  public static Components create(
      boolean enabled,
      String namespace,
      Target target,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldDraftDesignDigestService digest,
      ObjectMapper mapper,
      OwnerClients clients) {
    requireEnabled(enabled, namespace, target);
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    Objects.requireNonNull(digest);
    Objects.requireNonNull(mapper);
    Objects.requireNonNull(clients);
    var intakes = new WorldAuthoredSourceIntakeRepository(dsl);
    var identities = new WorldAuthoredVersionIdentityRepository(dsl);
    var fence = new WorldDesignPublicationFenceRepository(dsl, intakes);
    var topology = new WorldDraftTopologyCommitRepository(dsl, fence, mapper);
    var applications = new WorldDraftGraphApplicationRepository(dsl, fence, mapper);
    var applicationService =
        new WorldDraftGraphApplicationService(
            applications,
            transactions,
            new WorldDraftCommitOrderVerifier(clients.draftOrder(), namespace));
    var draftGraph =
        new WorldOriginalDraftGraphApplyGrpcService(
            new WorldOriginalDraftGraphApplicationService(identities, intakes, applicationService),
            namespace);
    var draftTerminal =
        new WorldDraftTerminalReadGrpcService(
            new WorldDraftTerminalOutcomeRepository(dsl, fence, mapper), applications, namespace);

    var checkpoints =
        new WorldSelectedDraftPublicationCheckpointRepository(
            fence, applications, topology, digest);
    var authorizations = new WorldSelectedDraftPublicationAuthorizationRepository(dsl);
    var inventory = new WorldSelectedPublicationArtifactInventoryRepository(dsl);
    var frozen =
        new WorldCanonicalFrozenTopologyRepository(
            dsl, new WorldAuthoredGraphSnapshotRepository(dsl), topology, digest);
    var selectorCapture =
        new WorldSelectedPublicationSelectorCapture(
            namespace, new WorldCanonicalFrozenTopologyService(frozen, transactions));
    var freeze =
        new WorldSelectedDraftPublicationFreezeService(
            namespace,
            clients.selection(),
            clients.versionState(),
            clients.publicationOrder(),
            intakes,
            fence,
            checkpoints,
            authorizations,
            inventory,
            applications,
            selectorCapture,
            transactions);
    var inventoryRead =
        new WorldSelectedPublicationArtifactInventoryReadService(
            namespace, fence, authorizations, inventory);
    var freezeAndInventory =
        new WorldSelectedDraftPublicationFreezeGrpcService(freeze, inventoryRead, namespace);
    var ownerInventory =
        new WorldSelectedOwnerInventoryReadGrpcService(
            namespace,
            new WorldSelectedOwnerInventoryReadService(
                namespace, inventoryRead, clients.ownerClosure()));
    var publishedStart =
        new WorldPublishedStartLocationReadGrpcService(
            new WorldPublishedStartLocationRepository(dsl, frozen, applications), namespace);
    var terminals = new WorldPublicationTerminalRepository(dsl, transactions);
    var completion =
        new WorldPublicationTerminalCompletionGrpcService(
            WorldPublicationTerminalService.authenticated(
                terminals, clients.publicationTerminal(), namespace),
            namespace);
    var terminalRead =
        new WorldPublicationTerminalReadGrpcService(
            new WorldPublicationTerminalReadService(terminals, namespace), namespace);

    var scope = new AuthoringScope(target, identities);
    return new Components(
        scoped(
            draftGraph,
            Set.of(GAME_DESIGN),
            raw ->
                switch (raw) {
                  case ApplyOriginalDraftGraphRequest r ->
                      scope.matches(
                          WorldOriginalDraftGraphApplyGrpcCodec.fromRequest(r).accountBinding());
                  case StageWorldPartRequest part -> {
                    var upload = DevReviewedDraftGrpcCodec.stagedBinding(part);
                    yield scope.matches(
                            upload.tenantId(), upload.versionId(), upload.versionRowId())
                        && upload
                            .header()
                            .map(header -> scope.matches(header.target()))
                            .orElse(true);
                  }
                  default -> false;
                }),
        scoped(
            draftTerminal,
            Set.of(ACCOUNT),
            raw ->
                raw instanceof ReadWorldDraftTerminalOutcomeRequest r
                    && scope.matches(
                        WorldDraftTerminalReadGrpcCodec.fromRequest(r).accountBinding())),
        scoped(
            freezeAndInventory,
            Set.of(GAME_DESIGN),
            raw ->
                switch (raw) {
                  case BeginVersionPublicationFreezeRequest r ->
                      scope.matches(WorldSelectedDraftPublicationFreezeGrpcCodec.fromRequest(r));
                  case ReadSelectedPublicationArtifactInventoryRequest r ->
                      scope.matches(
                          WorldSelectedPublicationArtifactInventoryGrpcCodec.fromRequest(r)
                              .request());
                  default -> false;
                }),
        scoped(
            ownerInventory,
            Set.of("entity-management-service", "automation-scripting-service"),
            raw ->
                raw instanceof ReadSelectedOwnerWorldInventoryRequest r
                    && scope.matches(
                        SelectedOwnerWorldInventoryReadGrpcCodec.fromRequest(r)
                            .freezeEvidence()
                            .request())),
        scoped(
            publishedStart,
            Set.of(GAME_DESIGN),
            raw -> {
              if (!(raw instanceof ReadWorldPublishedStartLocationRequest r)) return false;
              var request = WorldPublishedStartLocationGrpcCodec.fromRequest(r);
              return NAMESPACE.equals(request.targetNamespace())
                  && scope.matchesIdentity(
                      request.canonicalTenantId(), request.canonicalVersionId());
            }),
        scoped(
            completion,
            Set.of(GAME_DESIGN),
            raw ->
                raw instanceof CompleteVersionPublicationRequest r
                    && scope.matchesOperation(
                        WorldPublicationTerminalCompletionGrpcCodec.fromRequest(r)
                            .originalOperation())),
        scoped(
            terminalRead,
            Set.of(ACCOUNT),
            raw ->
                raw instanceof ReadPublicationTerminalRequest r
                    && scope.matchesOperation(
                        WorldPublicationTerminalReadGrpcCodec.fromRequest(r).originalOperation())));
  }

  static void requireEnabled(boolean enabled, String namespace, Target target) {
    if (!enabled || !NAMESPACE.equals(namespace) || target == null) {
      throw new IllegalStateException("Exact ordinary-dev authoring owner opt-in required");
    }
  }

  static BindableService scoped(
      BindableService delegate, Set<String> allowedPeers, Predicate<Object> exactTarget) {
    return () ->
        ServerInterceptors.intercept(
            delegate,
            new ServerInterceptor() {
              @Override
              public <Q, R> ServerCall.Listener<Q> interceptCall(
                  ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                var peer = GrpcPeerIdentity.current();
                if (peer == null
                    || !NAMESPACE.equals(peer.namespace())
                    || !allowedPeers.contains(peer.service())
                    || !("spiffe://firemud/ns/" + NAMESPACE + "/sa/" + peer.service())
                        .equals(peer.uri())
                    || SessionContext.hasAuthenticatedCallerContext()) {
                  call.close(Status.PERMISSION_DENIED, new Metadata());
                  return new ServerCall.Listener<>() {};
                }
                return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(
                    next.startCall(call, headers)) {
                  private boolean refused;

                  @Override
                  public void onMessage(Q message) {
                    if (refused) return;
                    boolean allowed;
                    try {
                      allowed = exactTarget.test(message);
                    } catch (org.springframework.dao.DataAccessException
                        | org.jooq.exception.DataAccessException storage) {
                      refused = true;
                      var code = WorldPreparationStorageFailureStatus.from(storage);
                      // A failed read is not evidence that this peer or target was denied.
                      // Never delegate unless the exact target has actually been verified.
                      call.close(
                          code == Status.Code.UNAVAILABLE || code == Status.Code.ABORTED
                              ? Status.UNAVAILABLE
                              : Status.INTERNAL,
                          new Metadata());
                      return;
                    } catch (RuntimeException invalid) {
                      allowed = false;
                    }
                    if (allowed) {
                      super.onMessage(message);
                    } else {
                      refused = true;
                      call.close(Status.PERMISSION_DENIED, new Metadata());
                    }
                  }

                  @Override
                  public void onHalfClose() {
                    if (!refused) super.onHalfClose();
                  }
                };
              }
            });
  }
}
