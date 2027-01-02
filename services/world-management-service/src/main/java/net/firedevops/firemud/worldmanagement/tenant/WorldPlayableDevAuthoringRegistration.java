package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityGrpcCodec;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.v1.AssociateAuthoredWorldVersionRequest;
import net.firedevops.firemud.worldmanagement.v1.IntakeAuthoredWorldSourceRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadAuthoredWorldSourceIntakeByIdRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadAuthoredWorldSourceIntakeRequest;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetRequest;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/** Actual fixed-target private authoring assembly; independent of any future launch receiver. */
public final class WorldPlayableDevAuthoringRegistration {
  private static final String NS = "playable-dev";
  private static final Set<String> GD = Set.of("game-design-service");

  private WorldPlayableDevAuthoringRegistration() {}

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      WorldPlayableDevAuthoringManualFactory.Target target,
      String worldSlug,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldDraftDesignDigestService digest,
      ObjectMapper mapper,
      WorldPlayableDevAuthoringManualFactory.OwnerClients clients,
      AuthoredWorldSourceClient sourceClient,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    WorldPlayableDevAuthoringManualFactory.requireEnabled(enabled, namespace, target);
    if (!RealmEntryPolicy.isCanonicalSlug(worldSlug)) {
      throw new IllegalArgumentException("Exact authored world slug required");
    }
    var components =
        WorldPlayableDevAuthoringManualFactory.create(
            enabled, namespace, target, dsl, transactions, digest, mapper, clients);
    var sources = new WorldAuthoredSourceIntakeRepository(dsl);
    var identities = new WorldAuthoredVersionIdentityRepository(dsl);
    var source =
        new WorldAuthoredSourceIntakeGrpcService(
            new WorldAuthoredSourceIntakeService(
                Objects.requireNonNull(sourceClient), sources, transactions, NS),
            NS);
    var sourceScoped =
        WorldPlayableDevAuthoringManualFactory.scoped(
            source,
            GD,
            raw ->
                switch (raw) {
                  case IntakeAuthoredWorldSourceRequest r ->
                      matches(
                          WorldAuthoredSourceIntakeGrpcCodec.fromIntakeRequest(r),
                          target,
                          worldSlug);
                  case ReadAuthoredWorldSourceIntakeRequest r ->
                      matches(
                          WorldAuthoredSourceIntakeGrpcCodec.fromReadRequest(r).binding(),
                          target,
                          worldSlug);
                  case ReadAuthoredWorldSourceIntakeByIdRequest r ->
                      matchesSourceReadById(r, target, worldSlug, sources);
                  default -> false;
                });
    var identity =
        new WorldAuthoredVersionIdentityGrpcService(
            new WorldAuthoredVersionIdentityService(
                clients.versionState(), identities, sources, transactions, NS),
            NS);
    var identityScoped =
        WorldPlayableDevAuthoringManualFactory.scoped(
            identity,
            GD,
            raw -> {
              if (!(raw instanceof AssociateAuthoredWorldVersionRequest r)) return false;
              var request = WorldAuthoredVersionIdentityGrpcCodec.fromRequest(r);
              return NS.equals(request.targetNamespace())
                  && target.tenantId().equals(request.canonicalTenantId())
                  && worldSlug.equals(request.worldSlug())
                  && (target.versionId().equals(request.expectedCanonicalVersionId())
                      ? target.gameDesignVersionRowId() == request.gameDesignVersionId()
                      : identities
                          .readByCanonicalTarget(
                              NS,
                              target.tenantId(),
                              target.versionId(),
                              target.gameDesignVersionRowId())
                          .map(WorldAuthoredVersionIdentityReceipt::sourceIntakeReceipt)
                          .filter(intake ->
                              worldSlug.equals(intake.worldSlug())
                                  && intake.sourceOperationId().equals(request.sourceOperationId())
                                  && intake
                                      .sourceEvidenceDigest()
                                      .equals(request.sourceEvidenceDigest()))
                          .isPresent());
            });
    var selectedDigest =
        new WorldPlayableDevSelectedDigest(
            target,
            worldSlug,
            identities,
            new WorldDesignPublicationFenceRepository(dsl, sources),
            new WorldSelectedDraftPublicationAuthorizationRepository(dsl));
    List<ServerServiceDefinition> exact = new ArrayList<>();
    exact.add(mountedTarget(target, worldSlug).bindService());
    exact.add(sourceScoped.bindService());
    exact.add(identityScoped.bindService());
    components.services().forEach(service -> exact.add(service.bindService()));
    exact.add(selectedDigest.bind());
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        enabled,
        namespace,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.copyOf(exact));
  }

  static BindableService mountedTarget(
      WorldPlayableDevAuthoringManualFactory.Target target, String worldSlug) {
    Objects.requireNonNull(target);
    if (!RealmEntryPolicy.isCanonicalSlug(worldSlug))
      throw new IllegalArgumentException("Exact mounted World slug required");
    var receiver =
        new WorldMountedAuthoringTargetServiceGrpc.WorldMountedAuthoringTargetServiceImplBase() {
          @Override
          public void verifyMountedAuthoringTarget(
              VerifyMountedAuthoringTargetRequest request,
              StreamObserver<VerifyMountedAuthoringTargetResponse> observer) {
            // The enclosing method-scoped owner guard already checked actual peer and exact target.
            observer.onNext(
                VerifyMountedAuthoringTargetResponse.newBuilder().setRequest(request).build());
            observer.onCompleted();
          }
        };
    return WorldPlayableDevAuthoringManualFactory.scoped(
        receiver,
        GD,
        raw -> {
          if (!(raw instanceof VerifyMountedAuthoringTargetRequest request)) return false;
          DevInitialDraftSourceDeliveryGrpcCodec.requireMountedRequest(request);
          return target.tenantId().toString().equals(request.getCanonicalTenantId())
              && target.versionId().toString().equals(request.getCanonicalVersionId())
              && target.gameDesignVersionRowId() == request.getGameDesignVersionId()
              && worldSlug.equals(request.getWorldSlug());
        });
  }

  static boolean matchesSourceReadById(
      ReadAuthoredWorldSourceIntakeByIdRequest raw,
      WorldPlayableDevAuthoringManualFactory.Target target,
      String worldSlug,
      WorldAuthoredSourceIntakeRepository sources) {
    var request = WorldAuthoredSourceIntakeGrpcCodec.fromReadByIdRequest(raw);
    return NS.equals(request.targetNamespace())
        && target.tenantId().equals(request.canonicalTenantId())
        && sources
            .read(NS, request.intakeRequestId())
            .filter(retained ->
                target.tenantId().equals(retained.canonicalTenantId())
                    && worldSlug.equals(retained.worldSlug()))
            .isPresent();
  }

  private static boolean matches(
      WorldAuthoredSourceIntakeGrpcCodec.IntakeRequest request,
      WorldPlayableDevAuthoringManualFactory.Target target,
      String worldSlug) {
    return NS.equals(request.targetNamespace())
        && target.tenantId().equals(request.canonicalTenantId())
        && worldSlug.equals(request.worldSlug());
  }
}
