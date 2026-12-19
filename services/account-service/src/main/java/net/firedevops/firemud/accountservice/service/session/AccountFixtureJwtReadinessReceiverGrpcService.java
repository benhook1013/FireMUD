package net.firedevops.firemud.accountservice.service.session;

import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.account.v1.AccountFixtureJwtReadinessReceiverServiceGrpc;
import net.firedevops.firemud.account.v1.ReceiveOwnPodReadinessProbeRequest;
import net.firedevops.firemud.account.v1.ReceiveOwnPodReadinessProbeResponse;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessProbeOwnerWorkloadGuard;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessProbeOwnerWorkloadGuard.OwnerReadDeniedException;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.InventoryPlanConflictException;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.MissingPlanException;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.MissingPublicationEvidenceException;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.StaleOperationException;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.BindingMismatchException;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.MissingDesiredStateException;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.MissingGenerationObservationException;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.MissingGenerationOperationException;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource.InventoryUnavailableException;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationException;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier.VerificationUnavailableException;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceUnavailableException;
import org.jooq.exception.DataAccessException;
import org.springframework.transaction.TransactionSystemException;

/** Explicit fixture binding, never a scanned gRPC service. */
final class AccountFixtureJwtReadinessReceiverGrpcService
    extends AccountFixtureJwtReadinessReceiverServiceGrpc
        .AccountFixtureJwtReadinessReceiverServiceImplBase {
  private final AccountJwtReadinessProbeOwnerWorkloadGuard guard;
  private final AccountJwtReadinessProbeOwnerProtoMapper mapper;
  private final ObservationVerifier verifier;

  private AccountFixtureJwtReadinessReceiverGrpcService(
      AccountJwtReadinessProbeOwnerWorkloadGuard guard,
      AccountJwtReadinessProbeOwnerProtoMapper mapper,
      ObservationVerifier verifier) {
    this.guard = Objects.requireNonNull(guard);
    this.mapper = Objects.requireNonNull(mapper);
    this.verifier = Objects.requireNonNull(verifier);
  }

  static ServerServiceDefinition bindFixture(
      AccountJwtReadinessProbeOwnerWorkloadGuard guard,
      AccountJwtReadinessProbeOwnerProtoMapper mapper,
      AccountFixtureJwtReadinessProbeEngine verifier) {
    return bindFixture(guard, mapper, verifier::verify);
  }

  static ServerServiceDefinition bindFixture(
      AccountJwtReadinessProbeOwnerWorkloadGuard guard,
      AccountJwtReadinessProbeOwnerProtoMapper mapper,
      ObservationVerifier verifier) {
    return ServerInterceptors.intercept(
        new AccountFixtureJwtReadinessReceiverGrpcService(guard, mapper, verifier),
        new GrpcPeerIdentityInterceptor());
  }

  @FunctionalInterface
  interface ObservationVerifier {
    AccountFixtureJwtReadinessProbeEngine.Observation verify(
        AccountJwtReadinessProbeOwnerSelector selector,
        String compact,
        net.firedevops.firemud.account.v1.ReadinessReceiverLocalIdentity identity);
  }

  @Override
  public void receiveOwnPodReadinessProbe(
      ReceiveOwnPodReadinessProbeRequest request,
      StreamObserver<ReceiveOwnPodReadinessProbeResponse> response) {
    try {
      var caller = guard.requireAccountFixtureReceiverCaller();
      if (!request.hasExactProbe() || !request.getUnknownFields().asMap().isEmpty()) {
        response.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      var observed =
          verifier.verify(
              mapper.parse(request.getExactProbe()),
              request.getCompactJwt(),
              request.getExactProbe().getProtectedLocalIdentity());
      var latest = guard.requireAccountFixtureReceiverCaller();
      if (!caller.accountBinding().equals(latest.accountBinding())) {
        response.onError(Status.FAILED_PRECONDITION.asRuntimeException());
        return;
      }
      response.onNext(
          ReceiveOwnPodReadinessProbeResponse.newBuilder()
              .setVerifiedOwner(mapper.toResponse(observed.owner()))
              .setVerifiedKid(observed.verifiedKid())
              .setObservedAtEpochSeconds(observed.observedAtEpochSecond())
              .build());
      response.onCompleted();
    } catch (OwnerReadDeniedException denied) {
      response.onError(Status.PERMISSION_DENIED.asRuntimeException());
    } catch (AccountJwtReadinessProbeOwnerProtoMapper.InvalidOwnerReadRequestException invalid) {
      response.onError(Status.INVALID_ARGUMENT.asRuntimeException());
    } catch (VerificationUnavailableException | SourceUnavailableException unavailable) {
      response.onError(
          Status.UNAVAILABLE
              .withDescription("Fixture JWKS source unavailable")
              .asRuntimeException());
    } catch (InventoryUnavailableException unavailable) {
      response.onError(
          Status.UNAVAILABLE
              .withDescription("Fixture validator inventory unavailable")
              .asRuntimeException());
    } catch (DataAccessException
        | org.springframework.dao.DataAccessException
        | TransactionSystemException failure) {
      Status status =
          AccountInstalledFixtureReadiness.isStorageUnavailable(failure)
              ? Status.UNAVAILABLE.withDescription("Fixture owner storage unavailable")
              : Status.INTERNAL.withDescription("Fixture owner storage read failed");
      response.onError(status.asRuntimeException());
    } catch (ReceiverUnavailableException
        | VerificationException
        | MissingPlanException
        | MissingPublicationEvidenceException
        | InventoryPlanConflictException
        | StaleOperationException
        | BindingMismatchException
        | MissingDesiredStateException
        | MissingGenerationObservationException
        | MissingGenerationOperationException rejected) {
      response.onError(Status.FAILED_PRECONDITION.asRuntimeException());
    } catch (RuntimeException failure) {
      Status status;
      if (AccountInstalledFixtureReadiness.isStorageUnavailable(failure)) {
        status = Status.UNAVAILABLE.withDescription("Fixture owner storage unavailable");
      } else if (AccountJwtJwksTrustedSource.isSourceRejected(failure)) {
        status = Status.FAILED_PRECONDITION;
      } else {
        status = Status.INTERNAL.withDescription("Fixture readiness probe failed");
      }
      response.onError(status.asRuntimeException());
    }
  }
}
