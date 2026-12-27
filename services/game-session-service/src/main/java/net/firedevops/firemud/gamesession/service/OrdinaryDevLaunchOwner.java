package net.firedevops.firemud.gamesession.service;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Deadline;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionInput;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionRequest;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementInput;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadClient;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence;
import net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptEvidence;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceGrpcCodec;
import net.firedevops.firemud.common.world.CanonicalWorldInstancePreparationClient;
import net.firedevops.firemud.common.world.CanonicalWorldInstancePreparationGrpcCodec;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceActivation;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldOriginalStartSessionActivationTerminalEvidence;
import net.firedevops.firemud.common.world.WorldOriginalStartSessionProtectedActivationClient;
import net.firedevops.firemud.gamesession.client.GameDesignFreshTenantCreationClient;
import net.firedevops.firemud.gamesession.client.GameDesignPublishedRealmPolicyClient;
import net.firedevops.firemud.gamesession.client.WorldCanonicalInitialAdmissionHoldClient;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest;
import net.firedevops.firemud.gamesession.dto.CreateCanonicalLaunchPreparationRequest;
import net.firedevops.firemud.gamesession.repository.AccountInitialAdmissionProtectionBindingRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository.HumanLaunchAssociation;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionIntentRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalStartingInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionTemplateAssociationRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkCatalogPreparation;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkLaunchRepository.Launch;
import net.firedevops.firemud.gamesession.service.impl.ProtectedCanonicalInitialAdmissionCoordinator;
import org.springframework.lang.Nullable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drives one already redeemed StartSession attempt for a published {@code playable-dev} world to an
 * ACTIVE World instance, a RUNNING Game Session instance and the first public OPEN pointer.
 *
 * <p>Each step belongs to its existing owner and is found again by identifiers derived from the
 * operator operation, so running the sequence again repeats a step exactly or reads its committed
 * outcome. The original attempt must still be live until the first public OPEN commits. Nothing
 * here renews or replaces it. One that expires after World committed the activation but before that
 * OPEN can neither finish nor be refused, so that disposable installation has to be replaced.
 */
public final class OrdinaryDevLaunchOwner {
  private static final String NAMESPACE = OrdinaryFirstWalkLaunchRequest.NAMESPACE;
  private static final String ADMISSION_PREFIX = "first-walk-open-";
  private static final long REGISTRATION_READ_SECONDS = 15;

  private final Repositories repositories;
  private final Clients clients;
  private final TransactionTemplate write;
  private final GameSessionWorldCanonicalLifecycleVerifier verifier =
      new GameSessionWorldCanonicalLifecycleVerifier();

  /** Game Session's own owners and local services. */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "The carried owners are shared services, used as given.")
  public record Repositories(
      OrdinaryFirstWalkLaunchRepository launches,
      GameSessionStartSessionOperatorAttemptRepository attempts,
      GameSessionStartSessionTemplateAssociationRepository templates,
      GameSessionStartSessionLaunchDescriptorContinuationService descriptors,
      OrdinaryFirstWalkCatalogPreparation catalogs,
      GameSessionCanonicalLaunchPreparationService preparation,
      GameSessionCanonicalStartingInstanceRepository starting,
      CanonicalGameInstanceLaunchAssociationRepository associations,
      CanonicalInitialAdmissionIntentRepository intents,
      AccountInitialAdmissionProtectionBindingRepository protections,
      ProtectedCanonicalInitialAdmissionCoordinator admissions) {}

  /** Pinned clients of the other owners. */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP",
      justification = "The carried owners are shared services, used as given.")
  public record Clients(
      AuthoredWorldSourceClient sources,
      GameDesignFreshTenantCreationClient tenants,
      GameDesignPublishedRealmPolicyClient policies,
      StartSessionTemplateAssociationReadClient templates,
      GrpcFirstWalkIssuerCohortSourceClient registration,
      CanonicalWorldInstancePreparationClient worldPreparation,
      WorldOriginalStartSessionProtectedActivationClient worldActivation,
      WorldCanonicalInitialAdmissionHoldClient worldHold,
      AccountStartSessionAdmissionProtectionSettlementClient accountSettlement,
      WorldStartingItems startingItems) {}

  public OrdinaryDevLaunchOwner(
      String namespace,
      Repositories repositories,
      Clients clients,
      PlatformTransactionManager transactions) {
    if (!NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Ordinary launch exists only in playable-dev");
    }
    this.repositories = Objects.requireNonNull(repositories, "repositories");
    this.clients = Objects.requireNonNull(clients, "clients");
    write = new TransactionTemplate(Objects.requireNonNull(transactions, "transactions"));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Runs or resumes the launch while its caller still holds the original claim. */
  public OrdinaryFirstWalkLaunchResult launch(
      AttemptClaim claim, OrdinaryFirstWalkLaunchRequest request) {
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(request, "request");
    requireIndependent();
    if (!NAMESPACE.equals(claim.targetNamespace())
        || !request.controlPlaneRequestId().equals(claim.controlPlaneRequestId())) {
      throw unavailable("claim belongs to another launch");
    }
    var retained =
        repositories
            .launches()
            .read(request.operatorOperationId())
            .orElseGet(() -> repositories.launches().open(claim, request));
    if (!claim.ownerAttemptId().equals(retained.ownerAttemptId())
        || claim.ownerFence() != retained.ownerFence()) {
      throw unavailable("claim belongs to another launch");
    }
    return run(retained, claim, request);
  }

  /**
   * Resumes a retained launch after a restart. It refuses when the restart came before the original
   * template selection was pinned: only the lost original claim may make that selection, so such an
   * attempt stays reconciliation-only.
   */
  public OrdinaryFirstWalkLaunchResult continueRetained(OrdinaryFirstWalkLaunchRequest request) {
    Objects.requireNonNull(request, "request");
    requireIndependent();
    return run(
        repositories
            .launches()
            .read(request.operatorOperationId())
            .orElseThrow(() -> unavailable("no retained launch")),
        null,
        request);
  }

  /** The retained terminal receipt, if this launch has finished. */
  public Optional<OrdinaryFirstWalkLaunchResult> read(UUID operatorOperationId) {
    return repositories
        .launches()
        .read(operatorOperationId)
        .map(Launch::receipt)
        .map(OrdinaryFirstWalkLaunchResult::decode);
  }

  private OrdinaryFirstWalkLaunchResult run(
      Launch retained, @Nullable AttemptClaim claim, OrdinaryFirstWalkLaunchRequest request) {
    if (!retained.request().equals(request)) {
      throw unavailable("operation is retained for a different request");
    }
    if (retained.receipt() != null) {
      return OrdinaryFirstWalkLaunchResult.decode(retained.receipt());
    }
    var original = original(retained);
    pinTemplate(original, claim, request);
    var launch =
        repositories
            .associations()
            .readWithCatalog(request.controlPlaneRequestId())
            .orElseGet(() -> start(original, claim, request));
    if (launch.association().isRunOwnedFixture()
        || !NAMESPACE.equals(launch.association().targetNamespace())) {
      throw unavailable("launch association is not an ordinary one");
    }
    var activationInput = retained.activation();
    if (activationInput == null) activationInput = retainActivation(original, launch, request);
    var activation = activate(launch, activationInput);
    var hold = holdAdmission(launch, activation, request);
    return complete(retained, launch, activation, hold, request);
  }

  private Original original(Launch retained) {
    var attempt =
        repositories
            .attempts()
            .readHistoricalOwnerAttempt(
                retained.originalTuple(), retained.ownerAttemptId(), retained.ownerFence())
            .orElseThrow(() -> unavailable("original attempt is missing"));
    return new Original(
        retained.originalTuple(),
        attempt.ownerMutationId(),
        attempt.ownerAttemptId(),
        attempt.ownerFence());
  }

  private void pinTemplate(
      Original original, @Nullable AttemptClaim claim, OrdinaryFirstWalkLaunchRequest request) {
    var pinned =
        repositories
            .templates()
            .readHistoricalPinnedAssociation(
                original.tuple(), original.attemptId(), original.fence());
    if (pinned.isPresent()) {
      requireRequestedTemplate(pinned.orElseThrow().result(), request);
      return;
    }
    if (claim == null) {
      throw unavailable("original template selection was never pinned; reconciliation only");
    }
    var selected =
        clients
            .templates()
            .read(
                new StartSessionTemplateAssociationReadEvidence.Request(
                    StartSessionTemplateAssociationReadEvidence.SCHEMA_VERSION,
                    NAMESPACE,
                    id(request, "template-read"),
                    original.tuple().canonicalBytes(),
                    original.attemptId(),
                    original.fence(),
                    new StartSessionTemplateAssociationReadEvidence.InitialConfigured()));
    requireRequestedTemplate(selected, request);
    inOwnerTransaction(
        () -> repositories.templates().pinInitialOrValidateExactReplay(claim, selected));
  }

  private static void requireRequestedTemplate(
      StartSessionTemplateAssociationReadEvidence.Result selected,
      OrdinaryFirstWalkLaunchRequest request) {
    var association = selected.association();
    if (!NAMESPACE.equals(association.targetNamespace())
        || !request.canonicalTenantId().equals(association.canonicalTenantId())
        || request.gameTemplateId() != association.templateId()
        || !request.canonicalVersionId().equals(association.canonicalVersionId())
        || !request.publishWorkflowId().equals(association.publishWorkflowId())
        || !request.worldIntakeRequestId().equals(association.intakeRequestId())
        || !request.sourceOperationId().equals(association.sourceOperationId())
        || !request.worldSlug().equals(association.worldSlug())) {
      throw unavailable("configured template selects another published world");
    }
  }

  /** Prepares the realm catalog and launch descriptor, then creates the one STARTING instance. */
  private HumanLaunchAssociation start(
      Original original, @Nullable AttemptClaim claim, OrdinaryFirstWalkLaunchRequest request) {
    var registration =
        clients
            .registration()
            .readCurrent(
                UUID.randomUUID(), Deadline.after(REGISTRATION_READ_SECONDS, TimeUnit.SECONDS));
    var prepared =
        repositories
            .catalogs()
            .prepare(
                request,
                clients
                    .sources()
                    .read(
                        new AuthoredWorldSourceGrpcCodec.ReadRequest(
                            NAMESPACE,
                            id(request, "source-read"),
                            request.sourceOperationId(),
                            request.canonicalTenantId(),
                            request.worldSlug())),
                clients
                    .tenants()
                    .resolveCreation(
                        request.tenantCreationRequestId(), request.tenantCreationRequestDigest()),
                clients
                    .policies()
                    .listPublishedRealmEntryPolicies(
                        request.canonicalTenantId(), request.canonicalVersionId()));
    repositories.descriptors().continueOriginalEvidence(original.tuple());

    var catalog = prepared.catalog();
    var launchRequest =
        new CreateCanonicalLaunchPreparationRequest(
            request.controlPlaneRequestId(),
            original.tuple().preAuthorizationTuple().actor().accountId(),
            NAMESPACE,
            request.canonicalTenantId(),
            catalog.realmId(),
            catalog.creationRequestId(),
            catalog.catalogRevision(),
            catalog.sourceIntakeReceipt().operationId(),
            request.gameTemplateId(),
            false,
            null,
            false,
            null,
            false,
            null,
            true,
            GameSessionCanonicalLaunchPreparationService.EMPTY_RUNTIME_FLAGS);
    if (claim == null) requireLiveOriginalAttempt(original);
    var binding =
        repositories
            .preparation()
            .readCompleteBinding(
                claim == null
                    ? repositories.preparation().prepare(launchRequest)
                    : repositories.preparation().prepareAuthorized(claim, launchRequest));
    var current =
        clients
            .registration()
            .read(
                new FirstWalkIssuerCohortSourceCodec.Request(
                    UUID.randomUUID(), registration.request().identity()));
    if (!registration.cohortDigest().equals(current.cohortDigest())) {
      throw unavailable("World registration changed");
    }
    // The starting owner checks the live original attempt and both of its pins again.
    inOwnerTransaction(() ->
        repositories
            .starting()
            .createStarting(
                prepared.tenant(),
                binding,
                request.creatorAccountId(),
                request.controlPlaneRequestId(),
                original.tuple().mutationDigest(),
                original.tuple()));
    return repositories
        .associations()
        .readWithCatalog(request.controlPlaneRequestId())
        .orElseThrow(() -> unavailable("committed STARTING instance is missing"));
  }

  private void requireLiveOriginalAttempt(Original original) {
    inOwnerTransaction(() ->
        repositories
            .attempts()
            .readCurrentOriginalAttempt(
                new OriginalStartSessionCurrentAttemptEvidence.Request(
                    UUID.randomUUID(),
                    NAMESPACE,
                    original.tuple().canonicalBytes(),
                    original.attemptId(),
                    original.mutationId(),
                    original.fence())));
  }

  /** Obtains World PREPARING and retains the exact activation it authorizes before sending it. */
  private AccountStartSessionActivationProtectionAcquisitionInput retainActivation(
      Original original, HumanLaunchAssociation launch, OrdinaryFirstWalkLaunchRequest request) {
    var association = launch.association();
    var binding = association.launchBindingEvidence();
    var readId = id(request, "world-prepare");
    var lifecycleRequest =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            readId,
            NAMESPACE,
            association.canonicalTenantId(),
            association.worldSlug(),
            association.gameInstanceUuid(),
            association.playableStateNamespaceId(),
            association.playableStateScope().name(),
            association.publicProduction(),
            association.controlPlaneRequestId(),
            binding.releaseAttestation().canonicalVersionId(),
            binding.descriptor().requestDigest(),
            binding.descriptor().resultDigest(),
            binding.releaseAttestation().evidenceDigest());
    var preparing =
        clients
            .worldPreparation()
            .prepare(
                new CanonicalGameInstanceLaunchAssociationReadEvidence.Request(
                    readId,
                    NAMESPACE,
                    association.canonicalTenantId(),
                    association.worldSlug(),
                    association.gameInstanceUuid(),
                    association.controlPlaneRequestId(),
                    association.launchDescriptorId(),
                    binding.descriptor().requestDigest(),
                    binding.descriptor().resultDigest(),
                    binding.releaseAttestation().evidenceDigest()),
                new CanonicalWorldInstancePreparationGrpcCodec.OriginalOperationInput(
                    original.tuple().canonicalBytes(),
                    original.mutationId(),
                    original.attemptId(),
                    original.fence()),
                lifecycleRequest);
    verifier.verifyPreparing(
        new GameSessionWorldCanonicalLifecycleVerifier.Expected(lifecycleRequest, binding),
        preparing);
    // Before the activation is retained, a launch that can't place its items can still be refused
    // and started again.
    clients
        .startingItems()
        .place(
            association.canonicalTenantId(),
            association.gameInstanceUuid(),
            binding.releaseAttestation().canonicalVersionId());
    return repositories
        .launches()
        .retainActivation(
            request.operatorOperationId(),
            new AccountStartSessionActivationProtectionAcquisitionInput(
                original.tuple().canonicalBytes(),
                original.mutationId(),
                original.attemptId(),
                original.fence(),
                new WorldCanonicalInstanceActivation.Request(
                    id(request, "world-activation"), preparing)));
  }

  private WorldOriginalStartSessionActivationTerminalEvidence activate(
      HumanLaunchAssociation launch,
      AccountStartSessionActivationProtectionAcquisitionInput input) {
    var association = launch.association();
    var preparing = input.worldActivationRequest().preparing();
    var expected =
        new GameSessionWorldCanonicalLifecycleVerifier.Expected(
            preparing.request(), association.launchBindingEvidence());
    if (!association.gameInstanceUuid().equals(preparing.request().canonicalGameInstanceId())) {
      throw unavailable("retained activation belongs to another instance");
    }
    var terminal = clients.worldActivation().activate(input);
    if (terminal.outcome() != WorldCanonicalInstanceActivation.Outcome.COMMITTED
        || !Arrays.equals(
            input.worldActivationRequest().canonicalRequestBytes(),
            terminal.activationResult().request().canonicalRequestBytes())) {
      throw unavailable("World did not commit the retained activation");
    }
    verifier.verifyActiveAfterPreparing(
        verifier.verifyPreparing(expected, preparing),
        expected,
        terminal.activationResult().lifecycleEvidence());
    return terminal;
  }

  /** Reserves the first OPEN intent and attaches World's hold for it. */
  private WorldCanonicalInitialAdmissionHold.HoldIdentity holdAdmission(
      HumanLaunchAssociation launch,
      WorldOriginalStartSessionActivationTerminalEvidence activation,
      OrdinaryFirstWalkLaunchRequest request) {
    var active = activation.activationResult().lifecycleEvidence();
    var lifecycleRequest = active.request();
    String admissionId = ADMISSION_PREFIX + request.operatorOperationId();
    var holdRequest =
        new WorldCanonicalInitialAdmissionHold.Request(
            NAMESPACE,
            lifecycleRequest.canonicalTenantId(),
            lifecycleRequest.worldSlug(),
            launch.canonicalRealmId(),
            lifecycleRequest.playableStateNamespaceId(),
            lifecycleRequest.playableStateScope(),
            lifecycleRequest.canonicalGameInstanceId(),
            lifecycleRequest.canonicalVersionId(),
            active.lifecycleEpoch(),
            admissionId,
            CanonicalInitialAdmissionRequest.computeRequestDigest(
                NAMESPACE,
                lifecycleRequest.canonicalTenantId(),
                lifecycleRequest.worldSlug(),
                launch.canonicalRealmId(),
                lifecycleRequest.playableStateNamespaceId(),
                lifecycleRequest.playableStateScope(),
                lifecycleRequest.canonicalGameInstanceId(),
                lifecycleRequest.canonicalVersionId(),
                active.lifecycleEpoch(),
                launch.catalogRevision(),
                CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER,
                null,
                admissionId),
            WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
            launch.catalogRevision(),
            null);
    var retained = repositories.intents().read(NAMESPACE, admissionId);
    var intent =
        retained.isPresent()
            ? retained.orElseThrow()
            : inOwnerTransaction(
                () -> repositories.intents().reserveHumanStarting(holdRequest, lifecycleRequest));
    if (!Arrays.equals(
        holdRequest.canonicalRequestBytes(), intent.holdRequest().canonicalRequestBytes())) {
      throw unavailable("retained first OPEN intent differs");
    }
    if (intent.holdIdentity() != null) return intent.holdIdentity();
    var identity = clients.worldHold().acquire(holdRequest, lifecycleRequest);
    return inOwnerTransaction(
            () -> repositories.intents().attachHumanStarting(holdRequest, identity))
        .holdIdentity();
  }

  /** Commits RUNNING and the first OPEN, settles World and Account, then retains the receipt. */
  private OrdinaryFirstWalkLaunchResult complete(
      Launch retained,
      HumanLaunchAssociation launch,
      WorldOriginalStartSessionActivationTerminalEvidence activation,
      WorldCanonicalInitialAdmissionHold.HoldIdentity hold,
      OrdinaryFirstWalkLaunchRequest request) {
    var source = activation.accountProtectionEvidence().request();
    var held = hold.request();
    var proof =
        repositories
            .admissions()
            .bind(
                new CanonicalInitialAdmissionRequest(
                    held.targetNamespace(),
                    held.canonicalTenantId(),
                    held.worldSlug(),
                    held.realmId(),
                    held.playableStateNamespaceId(),
                    held.playableStateScope(),
                    held.canonicalGameInstanceId(),
                    held.canonicalVersionId(),
                    held.activeLifecycleEpoch(),
                    held.expectedCatalogRevision(),
                    CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER,
                    held.expectedPriorPointerVersion(),
                    held.initialAdmissionRequestId(),
                    held.initialAdmissionRequestDigest(),
                    hold.holdId(),
                    hold.holdFence(),
                    hold.holdBindingDigest()),
                AccountStartSessionAdmissionProtectionRequest.create(
                    source.originalPostAuthorizationTupleBytes(),
                    source.accountRedemptionProjectionBytes(),
                    source.gameSessionOwnerMutationId(),
                    source.gameSessionOwnerAttemptId(),
                    source.gameSessionOwnerFence(),
                    source.originalLeaseExpiresAt(),
                    source.accountWorldParticipationId(),
                    source.accountWorldParticipationFence(),
                    hold));
    if (!proof.provesCommit() || !Long.valueOf(1L).equals(proof.committedPointerVersion())) {
      throw unavailable("first OPEN did not commit at pointer version 1");
    }
    var protection =
        repositories
            .protections()
            .read(NAMESPACE, held.initialAdmissionRequestId())
            .orElseThrow(() -> unavailable("retained Account protection is missing"))
            .protection();
    requireSameTerminal(clients.worldHold().settle(hold), hold, proof);
    var settlement =
        clients
            .accountSettlement()
            .settle(
                new AccountStartSessionAdmissionProtectionSettlementInput(
                    NAMESPACE,
                    id(request, "account-admission-settlement"),
                    protection.accountProtectionId(),
                    protection.accountProtectionFence()));
    requireSameTerminal(settlement.terminal(), hold, proof);
    if (!Arrays.equals(protection.canonicalBytes(), settlement.protection().canonicalBytes())) {
      throw unavailable("Account settled another protection");
    }
    var result =
        new OrdinaryFirstWalkLaunchResult(
            request.operatorOperationId(),
            request.controlPlaneRequestId(),
            request.digest(),
            DraftAuthorizationFenceBinding.digest(retained.originalTuple().canonicalBytes()),
            launch.association().gameInstanceUuid(),
            held.realmId(),
            proof.committedPointerVersion(),
            activation.terminalDigest(),
            hold.holdId(),
            proof.proofDigest(),
            protection.accountProtectionId(),
            settlement.digest());
    repositories.launches().complete(request.operatorOperationId(), result.canonicalBytes());
    return result;
  }

  private static void requireSameTerminal(
      GameSessionCanonicalInitialAdmissionOwnerProof settled,
      WorldCanonicalInitialAdmissionHold.HoldIdentity hold,
      CanonicalInitialAdmissionOwnerProof proof) {
    if (settled.outcome() != GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED
        || !Arrays.equals(hold.canonicalBytes(), settled.holdIdentity().canonicalBytes())
        || !proof.committedPointerVersion().equals(settled.committedPointerVersion())
        || !proof.proofDigest().equals(settled.proofDigest())) {
      throw unavailable("owner settled another first OPEN terminal");
    }
  }

  private <T> T inOwnerTransaction(Supplier<T> work) {
    return Objects.requireNonNull(write.execute(status -> work.get()));
  }

  private static UUID id(OrdinaryFirstWalkLaunchRequest request, String purpose) {
    return UUID.nameUUIDFromBytes(
        ("ordinary-first-walk-launch/v1:" + purpose + ":" + request.operatorOperationId())
            .getBytes(StandardCharsets.UTF_8));
  }

  private static void requireIndependent() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable("an owner transaction is already open");
    }
  }

  private static IllegalStateException unavailable(String reason) {
    return new IllegalStateException("Ordinary first-walk launch unavailable: " + reason);
  }

  private record Original(
      StartSessionPostAuthorizationExecutionTuple tuple,
      UUID mutationId,
      UUID attemptId,
      long fence) {}
}
