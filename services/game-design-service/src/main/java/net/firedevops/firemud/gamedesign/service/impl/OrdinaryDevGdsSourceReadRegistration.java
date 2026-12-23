package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamedesign.draft.GameDesignDraftTerminalOutcomeRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignDraftTerminalReadGrpcService;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/** Actual owner-local readbacks required by first tenant/Draft and World authored-source intake. */
public final class OrdinaryDevGdsSourceReadRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevGdsSourceReadRegistration() {}

  public static Server createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      PlatformTransactionManager transactions) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var source = new GameAuthoredWorldSourceRepository(dsl);
    var worldRole = new OrdinaryDevGdsReadRoleGuard("world-management-service");
    var accountRole = new OrdinaryDevGdsReadRoleGuard("account-service");
    var sourceRead = new AuthoredWorldSourceReadGrpcService(source, NAMESPACE);
    var versionRead =
        new AuthoredWorldVersionStateGrpcService(
            new AuthoredWorldVersionStateService(transactions, source), NAMESPACE);
    var tenantRead =
        new OriginalTenantCreationOutcomeReadGrpcService(
            new GameTenantCreationOriginalOutcomeRepository(dsl),
            new GameTenantCreationRepository(dsl, new GameRepository(dsl)),
            NAMESPACE);
    var draftRead =
        new GameDesignDraftTerminalReadGrpcService(
            new GameDesignDraftTerminalOutcomeRepository(dsl), NAMESPACE);
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        NAMESPACE,
        address,
        OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_SOURCE_READ,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        List.of(
            ServerInterceptors.interceptForward(sourceRead, worldRole),
            ServerInterceptors.interceptForward(versionRead, worldRole),
            ServerInterceptors.interceptForward(tenantRead, accountRole),
            ServerInterceptors.interceptForward(draftRead, accountRole)));
  }
}
