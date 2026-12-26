package net.firedevops.firemud.accountservice.service.session;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchResponse;
import net.firedevops.firemud.account.v1.FirstWalkLaunchAuthorizationServiceGrpc;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchResponse;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevOperatorAction.Kind;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a creator's current LAUNCH_FIRST_WALK hold into the one StartSession authorization for Game
 * Session, and settles that hold. The caller supplies only the operation; it never sends or
 * receives the creator's credential.
 */
final class AccountFirstWalkLaunchAuthorizationGrpcService
    extends FirstWalkLaunchAuthorizationServiceGrpc.FirstWalkLaunchAuthorizationServiceImplBase {
  private static final Logger LOG =
      LoggerFactory.getLogger(AccountFirstWalkLaunchAuthorizationGrpcService.class);

  private final AccountDevOperatorAuthority custody;
  private final AccountStartSessionOperatorAuthorizationService startSession;
  private final AccountHostedTermsService terms;

  AccountFirstWalkLaunchAuthorizationGrpcService(
      AccountDevOperatorAuthority custody,
      AccountStartSessionOperatorAuthorizationService startSession,
      AccountHostedTermsService terms) {
    this.custody = Objects.requireNonNull(custody);
    this.startSession = Objects.requireNonNull(startSession);
    this.terms = Objects.requireNonNull(terms);
  }

  @Override
  public void authorizeFirstWalkLaunch(
      AuthorizeFirstWalkLaunchRequest wire,
      StreamObserver<AuthorizeFirstWalkLaunchResponse> observer) {
    UUID operation = admit(wire, wire.getSchemaVersion(), wire.getOperatorOperationId(), observer);
    if (operation == null) return;
    final AuthorizeFirstWalkLaunchResponse response;
    try {
      var held = custody.requireCurrentLaunch(operation, terms.captureCurrentEnvironmentBoundary());
      var issued =
          startSession.issueFirstWalkLaunch(
              held.request(),
              held.grant().tokenJti(),
              () -> custody.requireUnexpired(held.grant()));
      response =
          AuthorizeFirstWalkLaunchResponse.newBuilder()
              .setSchemaVersion(1)
              .setOperatorOperationId(operation.toString())
              .setCanonicalLaunchRequest(ByteString.copyFrom(held.request().canonicalBytes()))
              .setOperatorAuthorizationReference(issued.operatorAuthorizationReference())
              .setOriginalAccountPostAuthorizationTuple(
                  ByteString.copyFrom(issued.originalAccountPostAuthorizationTuple()))
              .build();
    } catch (RuntimeException refused) {
      LOG.warn("First-walk launch {} was refused", operation, refused);
      unavailable(observer);
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  @Override
  public void settleFirstWalkLaunch(
      SettleFirstWalkLaunchRequest wire, StreamObserver<SettleFirstWalkLaunchResponse> observer) {
    UUID operation = admit(wire, wire.getSchemaVersion(), wire.getOperatorOperationId(), observer);
    if (operation == null) return;
    final SettleFirstWalkLaunchResponse response;
    try {
      var settled = custody.settleLaunch(operation);
      if (settled.outcome() != DevOperatorCustody.Outcome.COMMITTED) {
        throw new IllegalStateException("Launch operation is not committed");
      }
      response =
          SettleFirstWalkLaunchResponse.newBuilder()
              .setSchemaVersion(1)
              .setOperatorOperationId(operation.toString())
              .setReceiptDigest(settled.receiptDigest())
              .build();
    } catch (RuntimeException refused) {
      LOG.warn("First-walk launch {} was refused", operation, refused);
      unavailable(observer);
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private static UUID admit(
      Message wire, int schemaVersion, String operation, StreamObserver<?> observer) {
    if (!AccountDevOperatorCustodyGrpcService.allowed(Kind.LAUNCH_FIRST_WALK)) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return null;
    }
    try {
      UUID id = UUID.fromString(operation);
      if (schemaVersion == 1
          && wire.getUnknownFields().asMap().isEmpty()
          && id.toString().equals(operation)
          && !id.equals(new UUID(0L, 0L))) return id;
    } catch (IllegalArgumentException malformed) {
      // Answered below exactly like any other malformed selector.
    }
    observer.onError(
        Status.INVALID_ARGUMENT
            .withDescription("Exact first-walk launch operation required")
            .asRuntimeException());
    return null;
  }

  private static void unavailable(StreamObserver<?> observer) {
    // Never expose retained authority or remote errors. The hold is unchanged.
    observer.onError(
        Status.UNAVAILABLE
            .withDescription("Exact current first-walk launch operation unavailable")
            .asRuntimeException());
  }
}
