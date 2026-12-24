package net.firedevops.firemud.gamedesign.service.impl;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.account.sourceintake.GrpcSelectedOwnerIntakeSourceReadClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamelogic.GrpcGameLogicIntakeSourceReadClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedMtls;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelectionRepository;
import net.firedevops.firemud.gamedesign.draft.DraftCommitCoordinatorRepository;
import net.firedevops.firemud.gamedesign.draft.GameDesignSelectedDraftPublicationReadGrpcService;
import net.firedevops.firemud.gamedesign.publication.GameDesignGameplayRuleSourceReadGrpcService;
import net.firedevops.firemud.gamedesign.publication.GameDesignGameplayRuleSourceReadService;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationRepository;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationService;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationTerminalReadGrpcService;
import net.firedevops.firemud.gamedesign.publication.GameDesignSelectedOwnerIntakeSourceGrpcService;
import net.firedevops.firemud.gamedesign.publication.GameDesignSelectedOwnerIntakeSourceReadService;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.publication.GameplayRuleSourceRepository;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Explicit unstarted listener for the Game Design reads one publication needs: the immutable
 * selection, the selected sources and the publication terminal. Default-off and read-only.
 */
public final class OrdinaryDevGdsPublicationRegistration {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevGdsPublicationRegistration() {}

  /**
   * @param accountEndpoint Account's private publication listener, which must still permit a read
   *     before Game Design discloses any selected source
   */
  public static OrdinaryDevPrivateListener createUnstarted(
      boolean enabled,
      String namespace,
      String address,
      KeyManagerFactory keys,
      TrustManagerFactory trust,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String accountEndpoint,
      CommonGrpcClientProperties tls)
      throws IOException {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(enabled, namespace, address);
    OrdinaryDevPrivateListener.requireOwnerEndpoint("account-service", accountEndpoint);
    var requiredTls = FileBackedMtls.require(tls, "Ordinary dev Game Design publication");
    Objects.requireNonNull(dsl);
    Objects.requireNonNull(transactions);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(accountEndpoint);
    var channels = new GrpcChannelFactory();
    return OrdinaryDevPrivateListener.open(clients -> {
      var rulePermission =
          clients.open(
              new GrpcGameLogicIntakeSourceReadClient(endpoints, requiredTls, channels, NAMESPACE),
              GrpcGameLogicIntakeSourceReadClient::init);
      var ownerPermission =
          clients.open(
              new GrpcSelectedOwnerIntakeSourceReadClient(
                  endpoints, requiredTls, channels, NAMESPACE),
              GrpcSelectedOwnerIntakeSourceReadClient::init);
      return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
          true,
          NAMESPACE,
          address,
          OrdinaryDevAuthoringPrivateServerFactory.Purpose.GDS_PUBLICATION,
          keys,
          trust,
          logging,
          metrics,
          tracing,
          List.of(
              new GameDesignSelectedDraftPublicationReadGrpcService(
                      new AuthoredDraftPublishSelectionRepository(
                          dsl, new DraftCommitCoordinatorRepository(dsl)),
                      NAMESPACE)
                  .bindService(),
              new GameDesignPublicationTerminalReadGrpcService(
                      new GameDesignPublicationOperationService(
                          new GameDesignPublicationOperationRepository(dsl), transactions),
                      NAMESPACE)
                  .bindService(),
              new GameDesignGameplayRuleSourceReadGrpcService(
                      new GameDesignGameplayRuleSourceReadService(
                          new GameplayRuleSourceRepository(dsl),
                          transactions,
                          rulePermission,
                          NAMESPACE),
                      NAMESPACE)
                  .bindService(),
              new GameDesignSelectedOwnerIntakeSourceGrpcService(
                      new GameDesignSelectedOwnerIntakeSourceReadService(
                          new GameDesignSourceRepository(dsl),
                          transactions,
                          ownerPermission,
                          NAMESPACE),
                      NAMESPACE)
                  .bindService()));
    });
  }
}
