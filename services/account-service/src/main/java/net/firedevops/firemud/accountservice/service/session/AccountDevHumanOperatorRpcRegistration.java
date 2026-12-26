package net.firedevops.firemud.accountservice.service.session;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.DevHumanAcceptCreatorTermsRequest;
import net.firedevops.firemud.account.v1.DevHumanAcceptCreatorTermsResponse;
import net.firedevops.firemud.account.v1.DevHumanAssignPreseededRequest;
import net.firedevops.firemud.account.v1.DevHumanAssignPreseededResponse;
import net.firedevops.firemud.account.v1.DevHumanAuthoringOperatorServiceGrpc;
import net.firedevops.firemud.account.v1.DevHumanClaimFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.DevHumanClaimFirstWalkLaunchResponse;
import net.firedevops.firemud.account.v1.DevHumanCommitReviewedDraftRequest;
import net.firedevops.firemud.account.v1.DevHumanCommitReviewedDraftResponse;
import net.firedevops.firemud.account.v1.DevHumanDeliverInitialDraftSourceRequest;
import net.firedevops.firemud.account.v1.DevHumanDeliverInitialDraftSourceResponse;
import net.firedevops.firemud.account.v1.DevHumanInitialDraftRequest;
import net.firedevops.firemud.account.v1.DevHumanInitialDraftResponse;
import net.firedevops.firemud.account.v1.DevHumanPrepareReviewedDraftRequest;
import net.firedevops.firemud.account.v1.DevHumanPrepareReviewedDraftResponse;
import net.firedevops.firemud.account.v1.DevHumanPrimary;
import net.firedevops.firemud.account.v1.DevHumanPublishCommittedDraftRequest;
import net.firedevops.firemud.account.v1.DevHumanPublishCommittedDraftResponse;
import net.firedevops.firemud.account.v1.DevHumanReadCreatorTermsRequest;
import net.firedevops.firemud.account.v1.DevHumanReadCreatorTermsResponse;
import net.firedevops.firemud.account.v1.DevHumanReadPreseededReceiptRequest;
import net.firedevops.firemud.account.v1.DevHumanRegisterHumanRequest;
import net.firedevops.firemud.account.v1.DevHumanRegisterHumanResponse;
import net.firedevops.firemud.account.v1.DevHumanTenantRequest;
import net.firedevops.firemud.account.v1.DevHumanTenantResponse;
import net.firedevops.firemud.accountservice.dto.CreateAccountRequest;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityGrpcCodec;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldContent.InvalidWorldContentException;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.logging.FailureCauses;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Explicit private human phase listener using the dedicated operator-only CA. No startup,
 * credential provisioning, public registration or secret-bearing logging interceptors.
 */
final class AccountDevHumanOperatorRpcRegistration {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(AccountDevHumanOperatorRpcRegistration.class);
  static final int MAX_REQUEST_BYTES = 32 * 1024;

  static final String CONTENT_REFUSED = "World content refused: ";

  /** Only the two reviewed Draft calls carry a content file. */
  static final int MAX_CONTENT_REQUEST_BYTES = MAX_REQUEST_BYTES + WorldContent.MAX_FILE_BYTES;

  private AccountDevHumanOperatorRpcRegistration() {}

  static Server createUnstarted(
      boolean enabled,
      String namespace,
      String privateAddress,
      KeyManagerFactory accountServerKeys,
      TrustManagerFactory operatorOnlyTrust,
      AccountDevHumanAuthoringPhaseRunner runner) {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        enabled, namespace, privateAddress);
    var service = new OperatorService(Objects.requireNonNull(runner));
    var policy = GrpcRequestBytePolicy.ordinary();
    var factory =
        new BoundedGrpcServerFactory(
            privateAddress,
            List.of(),
            Objects.requireNonNull(accountServerKeys),
            Objects.requireNonNull(operatorOnlyTrust),
            TlsServerCredentials.ClientAuth.REQUIRE,
            policy,
            MAX_CONTENT_REQUEST_BYTES);
    var gate = gate(runner.assignmentAvailable(), runner.registrationAvailable());
    factory.addService(ServerInterceptors.interceptForward(service, gate));
    return factory.createServer();
  }

  /** Admits only the exact operator, and only to these methods. */
  static AccountDevOperatorInvocation gate(boolean assignment, boolean registration) {
    var methods =
        new HashSet<>(
            Set.of(
                DevHumanAuthoringOperatorServiceGrpc.getReadCreatorTermsMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getAcceptCreatorTermsMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getCreateTenantMethod().getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getCreateInitialDraftMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getDeliverInitialDraftSourceMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getPrepareReviewedDraftMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getCommitReviewedDraftMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getPublishCommittedDraftMethod()
                    .getFullMethodName(),
                DevHumanAuthoringOperatorServiceGrpc.getClaimFirstWalkLaunchMethod()
                    .getFullMethodName()));
    if (assignment) {
      methods.add(
          DevHumanAuthoringOperatorServiceGrpc.getAssignPreseededMethod().getFullMethodName());
      methods.add(
          DevHumanAuthoringOperatorServiceGrpc.getReadPreseededReceiptMethod().getFullMethodName());
    }
    if (registration) {
      methods.add(
          DevHumanAuthoringOperatorServiceGrpc.getRegisterHumanMethod().getFullMethodName());
    }
    return new AccountDevOperatorInvocation(methods);
  }

  static final class OperatorService
      extends DevHumanAuthoringOperatorServiceGrpc.DevHumanAuthoringOperatorServiceImplBase {
    private final AccountDevHumanAuthoringPhaseRunner runner;

    OperatorService(AccountDevHumanAuthoringPhaseRunner runner) {
      this.runner = runner;
    }

    @Override
    public void registerHuman(
        DevHumanRegisterHumanRequest wire, StreamObserver<DevHumanRegisterHumanResponse> out) {
      if (!authorized(out)) return;
      final AccountDevHumanRegistrationOwner.Registration registration;
      try {
        envelope(wire, wire.getSchemaVersionList());
        registration =
            new AccountDevHumanRegistrationOwner.Registration(
                uuid(single(wire.getOperationIdList())),
                new CreateAccountRequest(
                    single(wire.getUsernameList()),
                    single(wire.getEmailList()),
                    single(wire.getSecretList())));
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var account = runner.registerHuman(registration);
        out.onNext(
            DevHumanRegisterHumanResponse.newBuilder()
                .addSchemaVersion(1)
                .addOperationId(registration.operationId().toString())
                .addAccountId(account.toString())
                .build());
        out.onCompleted();
      } catch (AccountDevHumanRegistrationOwner.NotRegistered refused) {
        out.onError(
            Status.FAILED_PRECONDITION
                .withDescription(
                    "Nothing was registered: the name, address or operation is taken, or the"
                        + " installation already has its eight accounts")
                .asRuntimeException());
      } catch (RuntimeException unresolved) {
        unavailable(out, unresolved);
      }
    }

    @Override
    public void readCreatorTerms(
        DevHumanReadCreatorTermsRequest wire,
        StreamObserver<DevHumanReadCreatorTermsResponse> out) {
      if (!authorized(out)) return;
      final AccountControlUiIssuanceService.AccountSignInRequest signIn;
      try {
        envelope(wire, wire.getSchemaVersionList());
        signIn = accountSignIn(single(wire.getPrimaryList()));
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var shown = runner.showCreatorTerms(signIn);
        out.onNext(
            DevHumanReadCreatorTermsResponse.newBuilder()
                .addSchemaVersion(1)
                .addAccountId(shown.accountId().toString())
                .addCreatorPartyId(shown.creatorPartyId().toString())
                .addTermsVersionId(shown.termsVersionId().toString())
                .addDocumentDigest(shown.documentDigest())
                .addDocument(ByteString.copyFrom(shown.document()))
                .addOperatorLegalIdentity(shown.operatorLegalIdentity())
                .addOperatorIdentityVersion(shown.operatorIdentityVersion())
                .addAdultStatement(shown.adultStatement())
                .addAdultStatementDigest(shown.adultStatementDigest())
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void acceptCreatorTerms(
        DevHumanAcceptCreatorTermsRequest wire,
        StreamObserver<DevHumanAcceptCreatorTermsResponse> out) {
      if (!authorized(out)) return;
      final AccountControlUiIssuanceService.AccountSignInRequest signIn;
      final AccountDevCreatorTermsInstallation.Answer answer;
      try {
        envelope(wire, wire.getSchemaVersionList());
        signIn = accountSignIn(single(wire.getPrimaryList()));
        answer =
            new AccountDevCreatorTermsInstallation.Answer(
                uuid(single(wire.getAcceptanceRequestIdList())),
                uuid(single(wire.getCreatorPartyIdList())),
                uuid(single(wire.getTermsVersionIdList())),
                single(wire.getDocumentDigestList()),
                single(wire.getOperatorLegalIdentityList()),
                single(wire.getOperatorIdentityVersionList()),
                single(wire.getAdultStatementDigestList()),
                single(wire.getConfirmsAdultStatementList()),
                single(wire.getAcceptsTermsList()));
        // A missing or negative answer is never an acceptance.
        if (!answer.confirmsAdultStatement() || !answer.acceptsTerms()) throw invalid();
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var accepted = runner.acceptCreatorTerms(signIn, answer);
        out.onNext(
            DevHumanAcceptCreatorTermsResponse.newBuilder()
                .addSchemaVersion(1)
                .addAcceptanceRequestId(accepted.actionRequestId().toString())
                .addAcceptanceEvidenceId(accepted.evidenceId().toString())
                .addCreatorPartyId(accepted.creatorPartyId().toString())
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void createTenant(
        DevHumanTenantRequest wire, StreamObserver<DevHumanTenantResponse> out) {
      if (!authorized(out)) return;
      final AccountControlUiIssuanceService.AccountSignInRequest primary;
      final AccountDevHumanAuthoringPhaseRunner.TenantInputs original;
      final String recentSecret, notes, tenantSlug, worldSlug, worldDisplayName;
      final UUID operatorId, targetId, registrationId;
      try {
        envelope(wire, wire.getSchemaVersionList());
        primary = accountSignIn(single(wire.getPrimaryList()));
        recentSecret = secret(single(wire.getReauthenticationSecretList()));
        original =
            new AccountDevHumanAuthoringPhaseRunner.TenantInputs(
                uuid(single(wire.getRequestIdList())),
                uuid(single(wire.getCreationOperationIdList())),
                uuid(single(wire.getGameDesignCreationRequestIdList())),
                uuid(single(wire.getPolicyOperationIdList())),
                uuid(single(wire.getReauthenticationRequestIdList())),
                uuid(single(wire.getExpectedCreatorAccountIdList())),
                single(wire.getSourceGameTenantKeyList()),
                single(wire.getNameList()),
                optional(wire.getDescriptionList()),
                uuid(single(wire.getCreatorPartyIdList())),
                uuid(single(wire.getConsentOperationIdList())),
                single(wire.getConsentStatementVersionList()),
                single(wire.getAffirmativeConsentList()));
        operatorId = uuid(single(wire.getDraftOperatorOperationIdList()));
        targetId = uuid(single(wire.getDraftTargetOperationIdList()));
        notes = single(wire.getDraftNotesList());
        registrationId = uuid(single(wire.getSourceRegistrationRequestIdList()));
        tenantSlug = single(wire.getTenantSlugList());
        worldSlug = single(wire.getWorldSlugList());
        worldDisplayName = single(wire.getWorldDisplayNameList());
        // Validate the original selector before starting tenant creation. The real tenant UUID
        // is assigned by the owner, so this preflight uses only the already non-nil request ID.
        DevInitialDraftCreationRequest.requireDraftNotes(notes);
        DevInitialDraftCreationRequest.requireSourceRegistrationInputs(
            "playable-dev", registrationId, operatorId, tenantSlug, worldSlug, worldDisplayName);
        if (registrationId.equals(operatorId)
            || registrationId.equals(targetId)
            || registrationId.equals(original.gameDesignCreationRequestId())
            || registrationId.equals(original.creationOperationId())) throw invalid();
        if (operatorId.equals(targetId)) throw invalid();
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var phase = runner.createTenant(primary, original, recentSecret);
        var response =
            DevHumanTenantResponse.newBuilder()
                .addSchemaVersion(1)
                .addCreationOperationId(original.creationOperationId().toString())
                .addState(phase.state().name());
        if (phase.state() == AccountTenantCreationCoordinator.State.COMPLETED) {
          var birth = Objects.requireNonNull(phase.birth());
          var exact =
              new DevInitialDraftCreationRequest(
                  operatorId,
                  targetId,
                  birth.original(),
                  birth.receipt(),
                  birth.accountCompletionDigest(),
                  notes,
                  registrationId,
                  tenantSlug,
                  worldSlug,
                  worldDisplayName);
          response.addInitialDraftRequest(ByteString.copyFrom(exact.canonicalBytes()));
        }
        out.onNext(response.build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void createInitialDraft(
        DevHumanInitialDraftRequest wire, StreamObserver<DevHumanInitialDraftResponse> out) {
      if (!authorized(out)) return;
      final DevInitialDraftCreationRequest original;
      final AccountControlUiIssuanceService.Request login;
      try {
        envelope(wire, wire.getSchemaVersionList());
        original = initial(single(wire.getInitialDraftRequestList()));
        login = selected(primary(single(wire.getPrimaryList())), original);
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var receipt = runner.resumeInitialDraft(login, original);
        out.onNext(
            DevHumanInitialDraftResponse.newBuilder()
                .addSchemaVersion(1)
                .addInitialDraftReceipt(ByteString.copyFrom(receipt.canonicalBytes()))
                .build());
        out.onCompleted();
      } catch (AccountDevAuthoringPhaseDriver.InitialDraftNotApplied refused) {
        out.onNext(
            DevHumanInitialDraftResponse.newBuilder()
                .addSchemaVersion(1)
                .addRefusal(DevHumanInitialDraftResponse.Refusal.NOT_APPLIED)
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void deliverInitialDraftSource(
        DevHumanDeliverInitialDraftSourceRequest wire,
        StreamObserver<DevHumanDeliverInitialDraftSourceResponse> out) {
      if (!authorized(out)) return;
      final DevInitialDraftCreationReceipt initial;
      final AccountControlUiIssuanceService.Request login;
      try {
        envelope(wire, wire.getSchemaVersionList());
        initial = initialReceipt(single(wire.getInitialDraftReceiptList()));
        login = selected(primary(single(wire.getPrimaryList())), initial.request());
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var result = runner.deliverInitialDraftSource(login, initial);
        byte[] receipt = WorldAuthoredVersionIdentityGrpcCodec.toResponse(result).toByteArray();
        if (receipt.length == 0
            || receipt.length > WorldAuthoredVersionIdentityGrpcCodec.MAX_RESPONSE_WIRE_BYTES) {
          throw invalid();
        }
        out.onNext(
            DevHumanDeliverInitialDraftSourceResponse.newBuilder()
                .addSchemaVersion(1)
                .addWorldIdentityReceipt(ByteString.copyFrom(receipt))
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (authenticationDenied(out, unresolved)) return;
        // No local success or new source claim on uncertainty; retry the same retained initial
        // receipt.
        out.onError(
            Status.UNAVAILABLE
                .withDescription(
                    "Exact initial Draft source delivery unavailable; retain original receipt and World target")
                .asRuntimeException());
      }
    }

    @Override
    public void prepareReviewedDraft(
        DevHumanPrepareReviewedDraftRequest wire,
        StreamObserver<DevHumanPrepareReviewedDraftResponse> out) {
      if (!authorized(out)) return;
      final DevInitialDraftCreationReceipt initial;
      final AccountControlUiIssuanceService.Request login;
      final UUID operation;
      final WorldContent content;
      try {
        envelope(wire, wire.getSchemaVersionList(), MAX_CONTENT_REQUEST_BYTES);
        initial = initialReceipt(single(wire.getInitialDraftReceiptList()));
        operation = reviewedOperation(single(wire.getCommitOperationIdList()), initial);
        login = selected(primary(single(wire.getPrimaryList())), initial.request());
        content = content(single(wire.getWorldContentList()));
      } catch (InvalidWorldContentException refused) {
        contentRefused(out, refused);
        return;
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var reviewed = runner.prepareReviewedDraft(login, initial, operation, content);
        out.onNext(
            DevHumanPrepareReviewedDraftResponse.newBuilder()
                .addSchemaVersion(1)
                .addCommitOperationId(operation.toString())
                .addReviewedDraft(ByteString.copyFrom(reviewed.canonicalBytes()))
                .addReviewedDraftDigest(reviewed.digest())
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void commitReviewedDraft(
        DevHumanCommitReviewedDraftRequest wire,
        StreamObserver<DevHumanCommitReviewedDraftResponse> out) {
      if (!authorized(out)) return;
      final DevInitialDraftCreationReceipt initial;
      final AccountControlUiIssuanceService.Request login;
      final UUID operation;
      final String reviewedDigest;
      final WorldContent content;
      try {
        envelope(wire, wire.getSchemaVersionList(), MAX_CONTENT_REQUEST_BYTES);
        initial = initialReceipt(single(wire.getInitialDraftReceiptList()));
        operation = reviewedOperation(single(wire.getCommitOperationIdList()), initial);
        reviewedDigest = single(wire.getReviewedDraftDigestList());
        if (!GameTenantCreationDigest.isDigest(reviewedDigest)) throw invalid();
        login = selected(primary(single(wire.getPrimaryList())), initial.request());
        content = content(single(wire.getWorldContentList()));
      } catch (InvalidWorldContentException refused) {
        contentRefused(out, refused);
        return;
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var result = runner.commitReviewedDraft(login, initial, operation, content, reviewedDigest);
        out.onNext(
            DevHumanCommitReviewedDraftResponse.newBuilder()
                .addSchemaVersion(1)
                .addCommitOperationId(result.commitOperationId().toString())
                .addOutcome(result.outcome().name())
                .addCommitId(result.commitId().toString())
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void publishCommittedDraft(
        DevHumanPublishCommittedDraftRequest wire,
        StreamObserver<DevHumanPublishCommittedDraftResponse> out) {
      if (!authorized(out)) return;
      final DevInitialDraftCreationReceipt initial;
      final AccountControlUiIssuanceService.Request login;
      final UUID commit;
      final UUID publish;
      try {
        envelope(wire, wire.getSchemaVersionList());
        initial = initialReceipt(single(wire.getInitialDraftReceiptList()));
        commit = reviewedOperation(single(wire.getCommitOperationIdList()), initial);
        publish = reviewedOperation(single(wire.getPublishOperationIdList()), initial);
        if (publish.equals(commit)) throw invalid();
        login = selected(primary(single(wire.getPrimaryList())), initial.request());
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var result = runner.publishCommittedDraft(login, initial, commit, publish);
        out.onNext(
            DevHumanPublishCommittedDraftResponse.newBuilder()
                .addSchemaVersion(1)
                .addPublishOperationId(result.publishOperationId().toString())
                .addOutcome(result.outcome().name())
                .addPublishRequestId(result.publishRequestId())
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void claimFirstWalkLaunch(
        DevHumanClaimFirstWalkLaunchRequest wire,
        StreamObserver<DevHumanClaimFirstWalkLaunchResponse> out) {
      if (!authorized(out)) return;
      final DevInitialDraftCreationReceipt initial;
      final AccountControlUiIssuanceService.Request login;
      final OrdinaryFirstWalkLaunchRequest launch;
      try {
        envelope(wire, wire.getSchemaVersionList());
        initial = initialReceipt(single(wire.getInitialDraftReceiptList()));
        launch =
            OrdinaryFirstWalkLaunchRequest.decode(
                single(wire.getCanonicalLaunchRequestList()).toByteArray());
        login = selected(primary(single(wire.getPrimaryList())), initial.request());
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var held = runner.claimFirstWalkLaunch(login, initial, launch);
        out.onNext(
            DevHumanClaimFirstWalkLaunchResponse.newBuilder()
                .addSchemaVersion(1)
                .addOperatorOperationId(launch.operatorOperationId().toString())
                .addValidBeforeEpochMillis(held.grant().validBeforeEpochMillis())
                .addOutcome(held.outcome().name())
                .build());
        out.onCompleted();
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    /** Refuses an ID that the initial Draft already uses, for a commit or a publication. */
    private static UUID reviewedOperation(String text, DevInitialDraftCreationReceipt initial) {
      UUID operation = uuid(text);
      DevReviewedDraftGrpcCodec.requireOperation(operation, initial);
      return operation;
    }

    private static WorldContent content(ByteString file) {
      return WorldContent.parse(file.toByteArray());
    }

    /** The rule names an entry's key and never repeats its text. */
    private static void contentRefused(
        StreamObserver<?> out, InvalidWorldContentException refused) {
      out.onError(
          Status.INVALID_ARGUMENT
              .withDescription(CONTENT_REFUSED + refused.getMessage())
              .asRuntimeException());
    }

    @Override
    public void assignPreseeded(
        DevHumanAssignPreseededRequest wire, StreamObserver<DevHumanAssignPreseededResponse> out) {
      if (!authorized(out)) return;
      final UUID operation;
      final UUID player;
      final String name, email, primarySecret;
      try {
        envelope(wire, wire.getSchemaVersionList());
        operation = uuid(single(wire.getOperatorOperationIdList()));
        name = single(wire.getCharacterNameList());
        email = single(wire.getPrimaryEmailList());
        primarySecret = secret(single(wire.getPrimarySecretList()));
        player = uuid(single(wire.getPlayerAccountIdList()));
        if (!AccountDevFirstWalkAssignmentOwner.validName(name)
            || email.isBlank()
            || email.length() > 254) throw invalid();
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var result = runner.assignPreseeded(operation, player, name, email, primarySecret);
        var response =
            DevHumanAssignPreseededResponse.newBuilder()
                .addSchemaVersion(1)
                .addOperatorOperationId(result.operationId().toString())
                .addOutcome(result.outcome().name());
        if (result.receipt() != null)
          response
              .addCommittedReceipt(result.receipt().toByteString())
              .addCommittedReceiptDigest(result.receiptDigest());
        out.onNext(response.build());
        out.onCompleted();
      } catch (AccountDevOperatorAuthority.PlayerNotEligible refused) {
        refused(out, operation, DevHumanAssignPreseededResponse.Refusal.PLAYER_NOT_ELIGIBLE);
      } catch (AccountDevOperatorAuthority.NameTaken refused) {
        refused(out, operation, DevHumanAssignPreseededResponse.Refusal.NAME_TAKEN);
      } catch (AccountDevOperatorAuthority.AssignmentNotApplied refused) {
        notApplied(out);
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    @Override
    public void readPreseededReceipt(
        DevHumanReadPreseededReceiptRequest wire,
        StreamObserver<DevHumanAssignPreseededResponse> out) {
      if (!authorized(out)) return;
      final UUID operation;
      try {
        envelope(wire, wire.getSchemaVersionList());
        operation = uuid(single(wire.getOperatorOperationIdList()));
      } catch (RuntimeException malformed) {
        invalid(out);
        return;
      }
      try {
        var result = runner.readPreseededReceipt(operation);
        out.onNext(
            DevHumanAssignPreseededResponse.newBuilder()
                .addSchemaVersion(1)
                .addOperatorOperationId(result.operationId().toString())
                .addOutcome(result.outcome().name())
                .addCommittedReceipt(result.receipt().toByteString())
                .addCommittedReceiptDigest(result.receiptDigest())
                .build());
        out.onCompleted();
      } catch (AccountDevOperatorAuthority.AssignmentNotApplied refused) {
        notApplied(out);
      } catch (RuntimeException unresolved) {
        if (!authenticationDenied(out, unresolved)) unavailable(out, unresolved);
      }
    }

    private static void refused(
        StreamObserver<DevHumanAssignPreseededResponse> out,
        UUID operation,
        DevHumanAssignPreseededResponse.Refusal refusal) {
      out.onNext(
          DevHumanAssignPreseededResponse.newBuilder()
              .addSchemaVersion(1)
              .addOperatorOperationId(operation.toString())
              .addRefusal(refusal)
              .build());
      out.onCompleted();
    }

    private static void notApplied(StreamObserver<?> out) {
      out.onError(
          Status.FAILED_PRECONDITION
              .withDescription(
                  "The character was not assigned and never will be; retry with a new operation id")
              .asRuntimeException());
    }

    private static DevInitialDraftCreationReceipt initialReceipt(ByteString bytes) {
      var receipt = DevInitialDraftCreationGrpcCodec.decodeReceipt(bytes.toByteArray());
      return receipt;
    }

    private static boolean authorized(StreamObserver<?> out) {
      try {
        AccountDevOperatorInvocation.requireCurrent();
        return true;
      } catch (RuntimeException denied) {
        out.onError(Status.PERMISSION_DENIED.asRuntimeException());
        return false;
      }
    }

    private static void envelope(Message wire, List<Integer> schema) {
      envelope(wire, schema, MAX_REQUEST_BYTES);
    }

    private static void envelope(Message wire, List<Integer> schema, int maximum) {
      if (wire == null
          || wire.getSerializedSize() > maximum
          || !wire.getUnknownFields().asMap().isEmpty()
          || single(schema) != 1) throw invalid();
    }

    private static AccountControlUiIssuanceService.AccountSignInRequest accountSignIn(
        DevHumanPrimary wire) {
      var p = primary(wire);
      return new AccountControlUiIssuanceService.AccountSignInRequest(
          p.id(),
          p.email(),
          p.secret(),
          p.context(),
          AccountDevOperatorInvocation.requireCurrent());
    }

    private static Primary primary(DevHumanPrimary wire) {
      if (!wire.getUnknownFields().asMap().isEmpty()) throw invalid();
      String email = single(wire.getEmailList());
      if (email.isBlank() || email.length() > 254) throw invalid();
      return new Primary(
          uuid(single(wire.getRequestIdList())),
          uuid(single(wire.getCallerContextIdList())),
          email,
          secret(single(wire.getSecretList())));
    }

    private record Primary(UUID id, UUID context, String email, String secret) {
      @Override
      public String toString() {
        return "DevHumanPrimary[redacted]";
      }
    }

    private static String secret(String value) {
      if (value.isEmpty() || value.length() > 1024) throw invalid();
      return value;
    }

    private static AccountControlUiIssuanceService.Request selected(
        Primary p, DevInitialDraftCreationRequest original) {
      return new AccountControlUiIssuanceService.Request(
          p.id(), p.email(), p.secret(), original.action().tenantId(), p.context());
    }

    private static DevInitialDraftCreationRequest initial(ByteString bytes) {
      return DevInitialDraftCreationGrpcCodec.decodeRequest(bytes.toByteArray());
    }

    private static UUID uuid(String text) {
      UUID id = UUID.fromString(text);
      if (id.equals(new UUID(0, 0)) || !id.toString().equals(text)) throw invalid();
      return id;
    }

    private static <T> T single(List<T> values) {
      if (values.size() != 1) throw invalid();
      return values.getFirst();
    }

    private static <T> T optional(List<T> values) {
      if (values.size() > 1) throw invalid();
      return values.isEmpty() ? null : values.getFirst();
    }

    private static IllegalArgumentException invalid() {
      return new IllegalArgumentException("Exact bounded developer authoring request required");
    }

    private static void invalid(StreamObserver<?> out) {
      out.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Exact bounded developer authoring request required")
              .asRuntimeException());
    }

    private static boolean authenticationDenied(StreamObserver<?> out, RuntimeException failure) {
      if (!(failure instanceof AuthenticationException denied)
          || (!AuthenticationErrorCodes.INVALID_CREDENTIALS.equals(denied.getCode())
              && !AuthenticationErrorCodes.ACCOUNT_LOCKED.equals(denied.getCode()))) {
        return false;
      }
      // Keep credential and account-state denials indistinguishable. Other codes may
      // describe dependency/authority failure, not an authenticated credential decision.
      out.onError(
          Status.UNAUTHENTICATED
              .withDescription("Developer authoring authentication failed")
              .asRuntimeException());
      return true;
    }

    private static void unavailable(StreamObserver<?> out, RuntimeException unresolved) {
      // Exception types, status codes and our own frames only.
      LOGGER.warn("Developer authoring phase unresolved causes={}", FailureCauses.of(unresolved));
      // Never relay secrets, owner exception text or claim a terminal outcome on uncertainty.
      out.onError(
          Status.UNAVAILABLE
              .withDescription("Exact developer authoring phase unavailable")
              .asRuntimeException());
    }
  }
}
