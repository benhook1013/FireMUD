package net.firedevops.firemud.gamedesign.service.impl;

import static net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner.AUTOMATION_SCRIPTING;
import static net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner.ENTITY_MANAGEMENT;
import static net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner.GAME_LOGIC;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.sourceintake.GrpcAccountSelectedOwnerIntakeSettlementClient;
import net.firedevops.firemud.common.account.sourceintake.GrpcSelectedOwnerIntakeAuthorizationProducerClient;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeAuthorizationBinding;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeAuthorizationProducerEvidence;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeSettlementEvidence;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.PublishRequest;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.automation.sourceintake.AutomationSelectedSourceIntakeCommandEvidence;
import net.firedevops.firemud.common.entity.sourceintake.EntitySelectedSourceIntakeCommandEvidence;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeAuthorizationEvidence;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationOrderClient;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationOrderGrpcCodec;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationSettlementClient;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationSettlementGrpcCodec;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionBinding;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.common.publication.WorldSelectedDraftPublicationFreezeEvidence;
import net.firedevops.firemud.common.security.sourceintake.GrpcAutomationSelectedSourceIntakeCommandClient;
import net.firedevops.firemud.common.security.sourceintake.GrpcEntitySelectedSourceIntakeCommandClient;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelection;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelection.PublishIntent;
import net.firedevops.firemud.gamedesign.draft.AuthoredDraftPublishSelectionRepository;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperation;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationRepository;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftGameLogicIntakeCommandService;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftGameLogicReceiptRepository;
import net.firedevops.firemud.gamedesign.publication.SelectedDraftPublicationAdmissionService;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs the ordinary selected-publication owners once, in order, for one committed playable-dev
 * Draft. It adds no publication rule of its own: each owner still authorizes, retains and settles
 * its own part, and every identity comes from the operator's operation, so repeating the operation
 * continues it. An interrupted publication needs the original creator sign-in to continue, because
 * Account binds what it has already authorized to that sign-in.
 */
final class OrdinaryDevOneShotPublication {
  private static final Logger LOG = LoggerFactory.getLogger(OrdinaryDevOneShotPublication.class);
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;
  private static final String NOTES = "Playable-dev reviewed Draft";

  /** Named in the log when a publication stops, so the operator knows which owner to look at. */
  private enum Stage {
    SELECTION,
    GAME_LOGIC_INTAKE,
    ACCOUNT_ORDER,
    WORLD_FREEZE,
    ENTITY_INTAKE,
    AUTOMATION_INTAKE,
    RELEASE,
    ACCOUNT_SETTLEMENT
  }

  /** Clients that carry a creator credential or change another owner. */
  record OwnerCommands(
      SelectedDraftGameLogicIntakeCommandService gameLogic,
      AccountSelectedPublicationOrderClient order,
      SelectedDraftPublicationAdmissionService admission,
      GrpcSelectedOwnerIntakeAuthorizationProducerClient ownerIntake,
      GrpcEntitySelectedSourceIntakeCommandClient entity,
      GrpcAutomationSelectedSourceIntakeCommandClient automation,
      GrpcAccountSelectedOwnerIntakeSettlementClient ownerSettlement,
      AccountSelectedPublicationSettlementClient settlement) {
    OwnerCommands {
      Objects.requireNonNull(gameLogic);
      Objects.requireNonNull(order);
      Objects.requireNonNull(admission);
      Objects.requireNonNull(ownerIntake);
      Objects.requireNonNull(entity);
      Objects.requireNonNull(automation);
      Objects.requireNonNull(ownerSettlement);
      Objects.requireNonNull(settlement);
    }
  }

  private final VersionPublishCommandServiceImpl publisher;
  private final VersionRepository versions;
  private final AuthoredDraftPublishSelectionRepository selections;
  private final GameDesignPublicationOperationRepository operations;
  private final SelectedDraftGameLogicReceiptRepository gameLogicReceipts;
  private final OwnerCommands owners;

  OrdinaryDevOneShotPublication(
      boolean enabled,
      String namespace,
      VersionPublishCommandServiceImpl publisher,
      VersionRepository versions,
      AuthoredDraftPublishSelectionRepository selections,
      GameDesignPublicationOperationRepository operations,
      SelectedDraftGameLogicReceiptRepository gameLogicReceipts,
      OwnerCommands owners) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) {
      throw new IllegalArgumentException("Explicit playable-dev publication required");
    }
    this.publisher = Objects.requireNonNull(publisher);
    this.versions = Objects.requireNonNull(versions);
    this.selections = Objects.requireNonNull(selections);
    this.operations = Objects.requireNonNull(operations);
    this.gameLogicReceipts = Objects.requireNonNull(gameLogicReceipts);
    this.owners = Objects.requireNonNull(owners);
  }

  /** The caller has already proved that this exact Draft operation committed. */
  void publish(PublishRequest publish, String creatorCredential) {
    outsideSql();
    var intent = intent(publish);
    var request = at(publish, Stage.SELECTION, () -> publisher.reserveSelection(intent));
    var selection =
        selections
            .read(
                intent.canonicalTenantId(), intent.canonicalVersionId(), intent.publishRequestId())
            .orElseThrow(() -> new IllegalStateException("Selected publication unavailable"))
            .selection();

    var prior = operations.read(request.publishWorkflowId());
    if (prior.isPresent()) {
      requireExactOperation(selection, request, prior.orElseThrow().operation());
      if (!"PENDING".equals(prior.orElseThrow().outcome())) {
        // Already terminal: hand the retained result to World and Account again. Nothing here is
        // newly authorized, so the credential is not used.
        var replay =
            at(publish, Stage.RELEASE, () -> publisher.reconcileFullVersionPublish(request));
        run(publish, Stage.ACCOUNT_SETTLEMENT, () -> settle(selection, request, replay));
        return;
      }
    }

    run(
        publish,
        Stage.GAME_LOGIC_INTAKE,
        () -> retainGameLogic(publish, selection, creatorCredential));
    var accountBinding =
        at(
            publish,
            Stage.ACCOUNT_ORDER,
            () ->
                owners
                    .order()
                    .authorize(
                        AccountSelectedPublicationOrderGrpcCodec.Request.create(
                            NAMESPACE,
                            AuthoredDraftPublishSelectionBinding.fromStored(
                                selection.canonicalJson(), selection.digest()),
                            creatorCredential)));
    var reserved =
        at(
            publish,
            Stage.WORLD_FREEZE,
            () -> owners.admission().admitAndReserve(intent, accountBinding));
    requireExactOperation(selection, request, reserved.operation());

    // World is frozen, so Entity and Automation can now prove their selected content is empty.
    var freeze = reserved.operation().inventory().freezeEvidence();
    run(
        publish,
        Stage.ENTITY_INTAKE,
        () ->
            retainEmpty(
                publish,
                selection,
                ENTITY_MANAGEMENT,
                creatorCredential,
                original -> retainEntity(original, freeze)));
    run(
        publish,
        Stage.AUTOMATION_INTAKE,
        () ->
            retainEmpty(
                publish,
                selection,
                AUTOMATION_SCRIPTING,
                creatorCredential,
                original -> retainAutomation(original, freeze)));

    var terminal =
        at(publish, Stage.RELEASE, () -> publisher.reconcileFullVersionPublishMechanics(request));
    run(publish, Stage.ACCOUNT_SETTLEMENT, () -> settle(selection, request, terminal));
  }

  /** A retained selection keeps its original epoch, which publishing itself advances. */
  private PublishIntent intent(PublishRequest publish) {
    var reviewed = publish.committed().reviewed();
    var target = reviewed.target();
    var retained =
        selections.readByPublishRequest(target.canonicalTenantId(), publish.publishRequestId());
    var epoch =
        retained
            .map(snapshot -> snapshot.selection().intent().expectedVersionStateEpoch())
            .orElseGet(() ->
                Long.toString(
                    versions
                        .findByCanonicalTenantIdAndCanonicalVersionId(
                            target.canonicalTenantId(), target.canonicalVersionId())
                        .orElseThrow(
                            () -> new IllegalStateException("Committed Version unavailable"))
                        .getVersionStateEpoch()));
    return new PublishIntent(
        target.canonicalTenantId(),
        target.canonicalVersionId(),
        publish.publishRequestId(),
        epoch,
        NOTES,
        reviewed.requestId(),
        reviewed.commitId(),
        reviewed.digest());
  }

  private void retainGameLogic(
      PublishRequest publish, AuthoredDraftPublishSelection selection, String credential) {
    var intakeId = publish.intakeRequestId(GAME_LOGIC);
    var target = selection.target();
    var prior =
        gameLogicReceipts.readForPublication(
            PublicationDigestRequestBinding.full(
                target.canonicalTenantId().toString(),
                Long.toString(target.gameDesignVersionRowId()),
                publish.publishRequestId()));
    var retained =
        prior.orElseGet(() ->
            owners
                .gameLogic()
                .authorizeAndRetain(
                    selection,
                    GameLogicIntakeAuthorizationEvidence.Request.create(
                        NAMESPACE, intakeId, publish.committed().reviewed()),
                    credential));
    if (!intakeId.equals(retained.authorization().intakeRequestId())
        || !Arrays.equals(selection.canonicalBytes(), retained.selection().canonicalBytes())) {
      throw new IllegalStateException("Retained Game Logic intake differs");
    }
  }

  private void retainEmpty(
      PublishRequest publish,
      AuthoredDraftPublishSelection selection,
      Owner owner,
      String credential,
      OwnerIntake intake) {
    var original =
        owners
            .ownerIntake()
            .authorize(
                SelectedOwnerIntakeAuthorizationProducerEvidence.Request.create(
                    NAMESPACE,
                    publish.intakeRequestId(owner),
                    owner,
                    publish.committed().reviewed()),
                credential)
            .binding();
    byte[] retained = intake.retain(original);
    // Account reads the owner's terminal itself; it must be the one this owner just returned.
    var settled =
        owners
            .ownerSettlement()
            .settle(SelectedOwnerIntakeSettlementEvidence.Request.create(NAMESPACE, original))
            .receipt();
    if (!Arrays.equals(retained, settled.ownerReceiptBytes())) {
      throw new IllegalStateException("Account settled a different owner intake");
    }
  }

  private byte[] retainEntity(
      SelectedOwnerIntakeAuthorizationBinding original,
      WorldSelectedDraftPublicationFreezeEvidence freeze) {
    return owners
        .entity()
        .retain(
            EntitySelectedSourceIntakeCommandEvidence.Request.create(NAMESPACE, original, freeze))
        .receipt()
        .canonicalBytes();
  }

  private byte[] retainAutomation(
      SelectedOwnerIntakeAuthorizationBinding original,
      WorldSelectedDraftPublicationFreezeEvidence freeze) {
    return owners
        .automation()
        .retain(
            AutomationSelectedSourceIntakeCommandEvidence.Request.create(
                NAMESPACE, original, freeze))
        .receipt()
        .canonicalBytes();
  }

  private void settle(
      AuthoredDraftPublishSelection selection,
      PublishWorkflowRequest request,
      PublishWorkflowSnapshot terminal) {
    if (terminal == null || !terminal.isTerminal()) {
      throw new IllegalStateException("Publication terminal remains unresolved");
    }
    // Verify the independently retained owner row, not the returned snapshot alone.
    var readback =
        operations
            .read(request.publishWorkflowId())
            .orElseThrow(() -> new IllegalStateException("Publication terminal unavailable"));
    requireExactOperation(selection, request, readback.operation());
    if (!(terminal.isSucceeded() ? "PUBLISHED" : "NO_PUBLICATION").equals(readback.outcome())
        || readback.terminalEvidenceBytes() == null
        || terminal.versionId() != readback.operation().versionId()
        || !terminal.publishWorkflowId().equals(request.publishWorkflowId())) {
      throw new IllegalStateException("Publication terminal readback differs");
    }
    requireSameTerminal(
        owners
            .settlement()
            .settle(
                AccountSelectedPublicationSettlementGrpcCodec.Request.create(
                    NAMESPACE, readback.operation().canonicalBytes())),
        readback.terminalEvidenceBytes(),
        terminal.isSucceeded());
  }

  /** Both owner terminals must match this one, not only each other. */
  static void requireSameTerminal(byte[] receipt, byte[] terminal, boolean published) {
    var reader = new DraftAuthorizationFenceBinding.FrameReader(receipt);
    reader.expect("account-selected-publication-settlement/v1");
    reader.bytes(); // The authenticated client already checked the Account binding,
    reader.bytes(); // and the original operation.
    byte[] gameDesign = reader.bytes();
    String worldOutcome = reader.text();
    byte[] world = reader.bytes();
    reader.requireEnd();
    if (!Arrays.equals(terminal, gameDesign)
        || !Arrays.equals(terminal, world)
        || !(published ? "PUBLISHED" : "ABORTED").equals(worldOutcome)) {
      throw new IllegalStateException("Account settlement differs from the retained terminal");
    }
  }

  private static void requireExactOperation(
      AuthoredDraftPublishSelection selection,
      PublishWorkflowRequest request,
      GameDesignPublicationOperation operation) {
    if (!request.publishWorkflowId().equals(operation.workflowId())
        || !selection.digest().equals(operation.selectionDigest())
        || !Arrays.equals(
            selection.canonicalBytes(), operation.account().input().selection().canonicalBytes())) {
      throw new IllegalStateException("Publication operation differs from its selection");
    }
  }

  private static <T> T at(PublishRequest publish, Stage stage, Supplier<T> step) {
    try {
      return step.get();
    } catch (RuntimeException stopped) {
      LOG.warn(
          "Playable-dev publication {} stopped at {} ({})",
          publish.publishOperationId(),
          stage,
          stopped.getClass().getSimpleName());
      throw stopped;
    }
  }

  private static void run(PublishRequest publish, Stage stage, Runnable step) {
    at(
        publish,
        stage,
        () -> {
          step.run();
          return stage;
        });
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Publication requires independent owner transactions");
    }
  }

  @FunctionalInterface
  private interface OwnerIntake {
    byte[] retain(SelectedOwnerIntakeAuthorizationBinding original);
  }
}
