package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityGrpcCodec;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.v1.AssociateAuthoredWorldVersionRequest;
import net.firedevops.firemud.worldmanagement.v1.IntakeAuthoredWorldSourceRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadAuthoredWorldSourceIntakeByIdRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadAuthoredWorldSourceIntakeRequest;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/** Actual fixed-target private authoring assembly; independent of any future launch receiver. */
public final class WorldPlayableDevAuthoringRegistration {
  private static final String NS = "playable-dev";
  private static final Set<String> GD = Set.of("game-design-service");

  private WorldPlayableDevAuthoringRegistration() {}

  public static Server createUnstarted(
      boolean enabled, String namespace, String address,
      WorldPlayableDevAuthoringManualFactory.Target target,
      String worldSlug,
      DSLContext dsl, PlatformTransactionManager transactions,
      WorldDraftDesignDigestService digest, ObjectMapper mapper,
      WorldPlayableDevAuthoringManualFactory.OwnerClients clients,
      AuthoredWorldSourceClient sourceClient,
      KeyManagerFactory keys, TrustManagerFactory trust,
      LoggingInterceptor logging, MetricsInterceptor metrics, TracingInterceptor tracing) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    WorldPlayableDevAuthoringManualFactory.requireEnabled(enabled, namespace, target);
    if (!RealmEntryPolicy.isCanonicalSlug(worldSlug)) {
      throw new IllegalArgumentException("Exact authored world slug required");
    }
    var components = WorldPlayableDevAuthoringManualFactory.create(
        enabled, namespace, target, dsl, transactions, digest, mapper, clients);
    var sources = new WorldAuthoredSourceIntakeRepository(dsl);
    var identities = new WorldAuthoredVersionIdentityRepository(dsl);
    var source = new WorldAuthoredSourceIntakeGrpcService(
        new WorldAuthoredSourceIntakeService(
            Objects.requireNonNull(sourceClient), sources, transactions, NS), NS);
    var sourceScoped = WorldPlayableDevAuthoringManualFactory.scoped(source, GD, raw -> switch (raw) {
      case IntakeAuthoredWorldSourceRequest r ->
          matches(WorldAuthoredSourceIntakeGrpcCodec.fromIntakeRequest(r), target, worldSlug);
      case ReadAuthoredWorldSourceIntakeRequest r ->
          matches(WorldAuthoredSourceIntakeGrpcCodec.fromReadRequest(r).binding(), target, worldSlug);
      case ReadAuthoredWorldSourceIntakeByIdRequest r -> {
        var request = WorldAuthoredSourceIntakeGrpcCodec.fromReadByIdRequest(r);
        yield NS.equals(request.targetNamespace())
            && target.tenantId().equals(request.canonicalTenantId())
            && sources.read(NS, request.intakeRequestId())
                .filter(retained -> target.tenantId().equals(retained.canonicalTenantId())
                    && worldSlug.equals(retained.worldSlug())).isPresent();
      }
      default -> false;
    });
    var identity = new WorldAuthoredVersionIdentityGrpcService(
        new WorldAuthoredVersionIdentityService(clients.versionState(), identities, sources,
            transactions, NS), NS);
    var identityScoped = WorldPlayableDevAuthoringManualFactory.scoped(identity, GD, raw -> {
      if (!(raw instanceof AssociateAuthoredWorldVersionRequest r)) return false;
      var request = WorldAuthoredVersionIdentityGrpcCodec.fromRequest(r);
      return NS.equals(request.targetNamespace())
          && target.tenantId().equals(request.canonicalTenantId())
          && target.versionId().equals(request.expectedCanonicalVersionId())
          && target.gameDesignVersionRowId() == request.gameDesignVersionId()
          && worldSlug.equals(request.worldSlug());
    });
    var selectedDigest = new WorldPlayableDevSelectedDigest(target, worldSlug, identities,
        new WorldDesignPublicationFenceRepository(dsl, sources),
        new WorldSelectedDraftPublicationAuthorizationRepository(dsl));
    List<ServerServiceDefinition> exact = new ArrayList<>();
    exact.add(sourceScoped.bindService());
    exact.add(identityScoped.bindService());
    components.services().forEach(service -> exact.add(service.bindService()));
    exact.add(selectedDigest.bind());
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        enabled, namespace, address, OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD,
        keys, trust, logging, metrics, tracing, List.copyOf(exact));
  }

  private static boolean matches(WorldAuthoredSourceIntakeGrpcCodec.IntakeRequest request,
      WorldPlayableDevAuthoringManualFactory.Target target, String worldSlug) {
    return NS.equals(request.targetNamespace())
        && target.tenantId().equals(request.canonicalTenantId())
        && worldSlug.equals(request.worldSlug());
  }
}
