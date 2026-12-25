package net.firedevops.firemud.gamedesign.service.impl;

import java.io.IOException;
import java.util.Objects;
import net.firedevops.firemud.common.account.sourceintake.GrpcAccountSelectedOwnerIntakeSettlementClient;
import net.firedevops.firemud.common.account.sourceintake.GrpcSelectedOwnerIntakeAuthorizationProducerClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamelogic.GrpcAccountGameLogicIntakeSettlementReadClient;
import net.firedevops.firemud.common.gamelogic.GrpcGameLogicIntakeAuthorizationClient;
import net.firedevops.firemud.common.gamelogic.GrpcGameLogicIntakeRetainClient;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadClient;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationOrderClient;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationSettlementClient;
import net.firedevops.firemud.common.publication.WorldSelectedDraftPublicationFreezeClient;
import net.firedevops.firemud.common.publication.WorldSelectedPublicationArtifactInventoryClient;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.common.security.sourceintake.GrpcAutomationSelectedSourceIntakeCommandClient;
import net.firedevops.firemud.common.security.sourceintake.GrpcEntitySelectedSourceIntakeCommandClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.common.world.WorldPublishedStartLocationClient;
import net.firedevops.firemud.gamedesign.client.AutomationScriptingClient;
import net.firedevops.firemud.gamedesign.client.EntityManagementClient;
import net.firedevops.firemud.gamedesign.client.GameLogicClient;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelectionRepository;
import net.firedevops.firemud.gamedesign.draft.DraftCommitCoordinatorRepository;
import net.firedevops.firemud.gamedesign.mapper.VersionMapper;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationRepository;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationService;
import net.firedevops.firemud.gamedesign.publication.GameDesignWorldPublicationTerminalProducer;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftGameLogicIntakeCommandService;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftGameLogicReceiptRepository;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftGameLogicReceiptService;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftPublicationAdmissionService;
import net.firedevops.firemud.gamedesign.repository.GameAssetRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTemplateRepository;
import net.firedevops.firemud.gamedesign.repository.PublishAttemptParticipantDigestRepository;
import net.firedevops.firemud.gamedesign.repository.PublishAttemptRepository;
import net.firedevops.firemud.gamedesign.repository.PublishedReleaseBundleRepository;
import net.firedevops.firemud.gamedesign.repository.RecordedParticipantDigestRepository;
import net.firedevops.firemud.gamedesign.repository.RevisionRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetArtifactRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.PublishAttemptService;
import net.firedevops.firemud.gamedesign.service.PublishGateService;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.gamedesign.service.RecordedParticipantDigestService;
import net.firedevops.firemud.gamedesign.service.VersionAssetArtifactService;
import org.jooq.DSLContext;
import org.mapstruct.factory.Mappers;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.target.SingletonTargetSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

/**
 * Composes the existing selected-publication owners for the private playable-dev phase. Every
 * remote owner is reached only through its own authenticated private listener, and the release
 * itself is written by the ordinary publication service.
 */
final class OrdinaryDevPublicationFactory {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;

  private OrdinaryDevPublicationFactory() {}

  static OrdinaryDevOneShotPublication create(
      OrdinaryDevPrivateListener.Clients clients,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      String worldEndpoint,
      OrdinaryDevGdsReviewedDraftRegistration.PublicationInputs inputs,
      CommonGrpcClientProperties tls)
      throws IOException {
    Objects.requireNonNull(inputs);
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(inputs.accountEndpoint());
    endpoints.setWorldManagementService(worldEndpoint);
    endpoints.setGameLogicService(inputs.gameLogicEndpoint());
    endpoints.setEntityManagementService(inputs.entityEndpoint());
    endpoints.setAutomationScriptingService(inputs.automationEndpoint());
    var channels = new GrpcChannelFactory();

    var ruleAuthorization =
        clients.open(
            new GrpcGameLogicIntakeAuthorizationClient(endpoints, tls, channels, NAMESPACE),
            GrpcGameLogicIntakeAuthorizationClient::init);
    var ruleRetention =
        clients.open(
            new GrpcGameLogicIntakeRetainClient(endpoints, tls, channels, NAMESPACE),
            GrpcGameLogicIntakeRetainClient::init);
    var ruleSettlement =
        clients.open(
            new GrpcAccountGameLogicIntakeSettlementReadClient(endpoints, tls, channels, NAMESPACE),
            GrpcAccountGameLogicIntakeSettlementReadClient::init);
    var order =
        clients.open(
            new AccountSelectedPublicationOrderClient(endpoints, tls, channels, NAMESPACE),
            AccountSelectedPublicationOrderClient::init);
    var heldOrder =
        clients.open(
            new AccountPublicationAuthorizationReadClient(endpoints, tls, channels, NAMESPACE),
            AccountPublicationAuthorizationReadClient::init);
    var settlement =
        clients.open(
            new AccountSelectedPublicationSettlementClient(endpoints, tls, channels, NAMESPACE),
            AccountSelectedPublicationSettlementClient::init);
    var ownerIntake =
        clients.open(
            new GrpcSelectedOwnerIntakeAuthorizationProducerClient(
                endpoints, tls, channels, NAMESPACE),
            GrpcSelectedOwnerIntakeAuthorizationProducerClient::init);
    var ownerSettlement =
        clients.open(
            new GrpcAccountSelectedOwnerIntakeSettlementClient(endpoints, tls, channels, NAMESPACE),
            GrpcAccountSelectedOwnerIntakeSettlementClient::init);
    var entityIntake =
        clients.open(
            new GrpcEntitySelectedSourceIntakeCommandClient(endpoints, tls, channels, NAMESPACE),
            GrpcEntitySelectedSourceIntakeCommandClient::init);
    var automationIntake =
        clients.open(
            new GrpcAutomationSelectedSourceIntakeCommandClient(
                endpoints, tls, channels, NAMESPACE),
            GrpcAutomationSelectedSourceIntakeCommandClient::init);
    var freeze =
        clients.open(
            new WorldSelectedDraftPublicationFreezeClient(endpoints, tls, channels, NAMESPACE),
            WorldSelectedDraftPublicationFreezeClient::init);
    var inventory =
        clients.open(
            new WorldSelectedPublicationArtifactInventoryClient(
                endpoints, tls, channels, NAMESPACE),
            WorldSelectedPublicationArtifactInventoryClient::init);
    var start =
        clients.open(
            new WorldPublishedStartLocationClient(endpoints, tls, channels, NAMESPACE),
            WorldPublishedStartLocationClient::init);
    var worldSource =
        clients.open(
            new WorldAuthoredSourceIntakeClient(endpoints, tls, channels, NAMESPACE),
            WorldAuthoredSourceIntakeClient::init);
    var operations = new GameDesignPublicationOperationRepository(dsl);
    var worldTerminal =
        clients.own(
            GameDesignWorldPublicationTerminalProducer.usingFileBackedMtls(
                new GameDesignPublicationOperationService(operations, transactions),
                endpoints,
                tls,
                channels,
                NAMESPACE));
    var gate =
        // The selected path reads Game Design's and World's digests from the reserved operation,
        // so their ordinary digest clients stay absent.
        new PublishGateServiceImpl(
            null,
            null,
            clients.open(
                new EntityManagementClient(
                    endpoints, tls, channels, BlockingGrpcStubCustomizer.noop()),
                EntityManagementClient::init),
            clients.open(
                new GameLogicClient(endpoints, tls, channels, NAMESPACE), GameLogicClient::init),
            clients.open(
                new AutomationScriptingClient(
                    endpoints, tls, channels, BlockingGrpcStubCustomizer.noop()),
                AutomationScriptingClient::init),
            dsl,
            transactions,
            NAMESPACE);

    var selections =
        new AuthoredDraftPublishSelectionRepository(dsl, new DraftCommitCoordinatorRepository(dsl));
    return new OrdinaryDevOneShotPublication(
        true,
        NAMESPACE,
        publisher(dsl, transactions, selections, gate, worldTerminal, inputs.publicBaseUrl()),
        new VersionRepository(dsl),
        selections,
        operations,
        new SelectedDraftGameLogicReceiptRepository(dsl),
        new OrdinaryDevOneShotPublication.OwnerCommands(
            new SelectedDraftGameLogicIntakeCommandService(
                dsl,
                ruleAuthorization,
                new SelectedDraftGameLogicReceiptService(
                    dsl, transactions, ruleRetention, ruleSettlement, NAMESPACE),
                NAMESPACE),
            order,
            new SelectedDraftPublicationAdmissionService(
                dsl, transactions, heldOrder, freeze, inventory, start, worldSource, NAMESPACE),
            ownerIntake,
            entityIntake,
            automationIntake,
            ownerSettlement,
            settlement));
  }

  private static VersionPublishCommandServiceImpl publisher(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      AuthoredDraftPublishSelectionRepository selections,
      PublishGateService gate,
      GameDesignWorldPublicationTerminalProducer worldTerminal,
      String publicBaseUrl) {
    var mapper = new ObjectMapper();
    var versions = new VersionRepository(dsl);
    var games = new GameRepository(dsl);
    var attempts = new PublishAttemptRepository(dsl);
    var artifacts = new VersionAssetArtifactRepository(dsl);
    var assetSelections = new VersionAssetPublicationRepository(dsl);
    var releases = new PublishedReleaseBundleRepository(dsl);
    var release =
        transactional(
            PublishedReleaseBundleService.class,
            new PublishedReleaseBundleServiceImpl(releases, versions, mapper),
            transactions);
    var export =
        new OrdinaryDevEmptyAssetExportService(
            new VersionAssetPublicationServiceImpl(transactions, assetSelections),
            new VersionAssetExportCandidateServiceImpl(
                versions, games, attempts, artifacts, assetSelections, transactions, mapper),
            publicBaseUrl);
    return new VersionPublishCommandServiceImpl(
        versions,
        games,
        attempts,
        Mappers.getMapper(VersionMapper.class),
        export,
        transactional(
            PublishAttemptService.class,
            new PublishAttemptServiceImpl(
                attempts, new PublishAttemptParticipantDigestRepository(dsl)),
            transactions),
        gate,
        new ControlPlaneDigestServiceImpl(
            new GameTemplateRepository(dsl),
            new GameAssetRepository(dsl),
            new RevisionRepository(dsl),
            mapper),
        transactional(
            VersionAssetArtifactService.class,
            // Purge, launch and remap owners serve asset lifecycle calls this phase never makes.
            new VersionAssetArtifactServiceImpl(
                artifacts, null, versions, releases, null, null, export, release, mapper),
            transactions),
        release,
        transactional(
            RecordedParticipantDigestService.class,
            new RecordedParticipantDigestServiceImpl(new RecordedParticipantDigestRepository(dsl)),
            transactions),
        selections,
        new ObjectProvider<>() {
          @Override
          public GameDesignWorldPublicationTerminalProducer getObject() {
            return worldTerminal;
          }
        });
  }

  /** These owners declare their transactions by annotation, which only a Spring proxy applies. */
  private static <T> T transactional(
      Class<T> contract, T target, PlatformTransactionManager transactions) {
    var proxy = new ProxyFactory(contract, new SingletonTargetSource(target));
    proxy.addAdvice(
        new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
    return contract.cast(proxy.getProxy(contract.getClassLoader()));
  }
}
