package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Explicit source-phase owner composition without any dependency on later publication. */
final class OrdinaryDevAuthoredSourceDeliveryFactory {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevAuthoredSourceDeliveryFactory() {}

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
    if (worldEndpoint == null
        || !worldEndpoint.matches("(?:localhost|127\\.0\\.0\\.1|world-management-service"
            + "(?:\\.playable-dev(?:\\.svc(?:\\.cluster\\.local)?)?)?):[1-9][0-9]{0,4}")
        || Integer.parseInt(worldEndpoint.substring(worldEndpoint.lastIndexOf(':') + 1)) > 65535) {
      throw new IllegalArgumentException("An explicit private World authoring endpoint is required");
    }
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev authored source");
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var drafts =
        DevInitialDraftCreationManualFactory.createOwner(
            true, NAMESPACE, dsl, transactions,
            new GrpcDevOperatorCustodyClient(Objects.requireNonNull(existingPrivateAccountChannel)));
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(worldEndpoint);
    var channels = new GrpcChannelFactory() {
      @Override
      public ManagedChannel buildChannel(
          String target, int defaultPort, CommonGrpcClientProperties props, boolean keepAlive)
          throws SSLException {
        return buildChannelWithoutRetries(target, defaultPort, props, keepAlive);
      }
    };
    var source = new WorldAuthoredSourceIntakeClient(endpoints, requiredTls, channels, NAMESPACE);
    var version = new WorldAuthoredVersionIdentityClient(endpoints, requiredTls, channels, NAMESPACE);
    try {
      source.init();
      version.init();
      return new Components(
          new OrdinaryDevAuthoredSourceDelivery(
              true, NAMESPACE, drafts, new GameAuthoredWorldSourceRepository(dsl),
              new GameAuthoredWorldSourceDeliveryRepository(dsl), source, version, transactions),
          source,
          version);
    } catch (IOException | RuntimeException failure) {
      try {
        close(version, source);
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private static void close(WorldAuthoredVersionIdentityClient version, WorldAuthoredSourceIntakeClient source)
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

  /** Owns only the two new World channels; the installer retains its existing Account channel. */
  record Components(
      OrdinaryDevAuthoredSourceDelivery delivery,
      WorldAuthoredSourceIntakeClient source,
      WorldAuthoredVersionIdentityClient version)
      implements AutoCloseable {
    @Override
    public void close() throws IOException {
      OrdinaryDevAuthoredSourceDeliveryFactory.close(version, source);
    }
  }
}
