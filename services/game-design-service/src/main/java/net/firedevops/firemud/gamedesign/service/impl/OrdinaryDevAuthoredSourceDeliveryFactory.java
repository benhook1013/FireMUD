package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.authoring.WorldMountedAuthoringTargetClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit source-phase owner composition without any dependency on later publication. */
public final class OrdinaryDevAuthoredSourceDeliveryFactory {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevAuthoredSourceDeliveryFactory() {}

  /** Explicit owner-local handoff after Account has actually settled the original initial Draft. */
  public static WorldAuthoredVersionIdentityEvidence.Result deliverOriginal(
      boolean enabled,
      String namespace,
      String worldEndpoint,
      CommonGrpcClientProperties tls,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      ManagedChannel accountChannel,
      DevInitialDraftCreationReceipt requested)
      throws IOException {
    try (var components =
        open(enabled, namespace, worldEndpoint, tls, dsl, transactions, accountChannel)) {
      var original = Objects.requireNonNull(requested).request();
      var initial =
          components
              .drafts()
              .readCommitted(original)
              .orElseThrow(
                  () -> new IllegalStateException("Committed original initial Draft unavailable"));
      requireExactOriginal(requested, initial);
      var action = original.action();
      var custody =
          new GrpcDevOperatorCustodyClient(accountChannel)
              .readCustody(action.kind(), action.targetOperationId(), action.requestDigest());
      requireSettled(original, initial, custody);
      return components
          .delivery()
          .deliver(
              original,
              DevInitialDraftSourceDeliveryGrpcCodec.sourceReadId(initial),
              DevInitialDraftSourceDeliveryGrpcCodec.versionReadId(initial));
    }
  }

  public static Server createUnstartedDelivery(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      String worldEndpoint,
      CommonGrpcClientProperties tls,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      ManagedChannel accountChannel) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    requireWorldEndpoint(worldEndpoint);
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev authored source");
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    Objects.requireNonNull(accountChannel);
    var receiver =
        new DevInitialDraftSourceDeliveryGrpcService(original ->
            deliverOriginal(
                true,
                namespace,
                worldEndpoint,
                requiredTls,
                dsl,
                transactions,
                accountChannel,
                original));
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        namespace,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_DRAFT_SOURCE_DELIVERY,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(
            ServerInterceptors.interceptForward(
                receiver, new OrdinaryDevGdsReadRoleGuard("account-service"))));
  }

  static void requireExactOriginal(
      DevInitialDraftCreationReceipt requested, DevInitialDraftCreationReceipt retained) {
    if (requested == null
        || retained == null
        || requested.schemaVersion() != 2
        || !java.util.Arrays.equals(requested.canonicalBytes(), retained.canonicalBytes())) {
      throw new IllegalStateException("Exact retained original initial Draft receipt required");
    }
  }

  static void requireSettled(
      DevInitialDraftCreationRequest original,
      DevInitialDraftCreationReceipt initial,
      DevOperatorCustody custody) {
    if (original.schemaVersion() != 2
        || !original.equals(initial.request())
        || custody == null
        || custody.outcome() != DevOperatorCustody.Outcome.COMMITTED
        || !original.action().equals(custody.grant().action())
        || !initial.originalGrantDigest().equals(custody.grant().digest())
        || !initial.digest().equals(custody.receiptDigest())) {
      throw new IllegalStateException("Exact settled original Account initial Draft required");
    }
  }

  static Components open(
      boolean enabled,
      String namespace,
      String worldEndpoint,
      CommonGrpcClientProperties tls,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      ManagedChannel existingPrivateAccountChannel)
      throws IOException {
    if (!enabled || !NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev source delivery required");
    }
    requireWorldEndpoint(worldEndpoint);
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev authored source");
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var drafts =
        DevInitialDraftCreationManualFactory.createOwner(
            true,
            NAMESPACE,
            dsl,
            transactions,
            new GrpcDevOperatorCustodyClient(
                Objects.requireNonNull(existingPrivateAccountChannel)));
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(worldEndpoint);
    var channels = withoutRetries();
    var source = new WorldAuthoredSourceIntakeClient(endpoints, requiredTls, channels, NAMESPACE);
    var version =
        new WorldAuthoredVersionIdentityClient(endpoints, requiredTls, channels, NAMESPACE);
    var mount = new WorldMountedAuthoringTargetClient(endpoints, requiredTls, channels);
    try {
      source.init();
      version.init();
      mount.init();
      return new Components(
          new OrdinaryDevAuthoredSourceDelivery(
              true,
              NAMESPACE,
              drafts,
              new GameAuthoredWorldSourceRepository(dsl),
              new GameAuthoredWorldSourceDeliveryRepository(dsl),
              source,
              version,
              mount,
              transactions),
          source,
          version,
          mount,
          drafts);
    } catch (IOException | RuntimeException failure) {
      try {
        close(mount, version, source);
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  /** A phase retry is always an explicit operator action, never a hidden transport retry. */
  static GrpcChannelFactory withoutRetries() {
    return new GrpcChannelFactory() {
      @Override
      public ManagedChannel buildChannel(
          String target, int defaultPort, CommonGrpcClientProperties props, boolean keepAlive)
          throws SSLException {
        return buildChannelWithoutRetries(target, defaultPort, props, keepAlive);
      }
    };
  }

  static void requireWorldEndpoint(String worldEndpoint) {
    if (worldEndpoint == null
        || !worldEndpoint.matches(
            "(?:localhost|127\\.0\\.0\\.1|world-management-service"
                + "(?:\\.playable-dev(?:\\.svc(?:\\.cluster\\.local)?)?)?):[1-9][0-9]{0,4}")
        || Integer.parseInt(worldEndpoint.substring(worldEndpoint.lastIndexOf(':') + 1)) > 65535) {
      throw new IllegalArgumentException(
          "An explicit private World authoring endpoint is required");
    }
  }

  private static void close(
      WorldMountedAuthoringTargetClient mount,
      WorldAuthoredVersionIdentityClient version,
      WorldAuthoredSourceIntakeClient source)
      throws IOException {
    try {
      mount.close();
    } catch (IOException failure) {
      try {
        closeVersionAndSource(version, source);
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    closeVersionAndSource(version, source);
  }

  private static void closeVersionAndSource(
      WorldAuthoredVersionIdentityClient version, WorldAuthoredSourceIntakeClient source)
      throws IOException {
    try {
      version.close();
    } catch (IOException failure) {
      try {
        source.close();
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    source.close();
  }

  /** Owns only the three new World channels; the installer retains its existing Account channel. */
  record Components(
      OrdinaryDevAuthoredSourceDelivery delivery,
      WorldAuthoredSourceIntakeClient source,
      WorldAuthoredVersionIdentityClient version,
      WorldMountedAuthoringTargetClient mount,
      DevInitialDraftCreationService drafts)
      implements AutoCloseable {
    @Override
    public void close() throws IOException {
      OrdinaryDevAuthoredSourceDeliveryFactory.close(mount, version, source);
    }
  }
}
