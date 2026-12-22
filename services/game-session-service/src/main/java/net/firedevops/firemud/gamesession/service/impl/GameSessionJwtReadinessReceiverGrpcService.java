package net.firedevops.firemud.gamesession.service.impl;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.gamesession.config.GameSessionJwtReadinessProbeOwnerWorkloadGuard;
import net.firedevops.firemud.gamesession.service.GameSessionJwtReadinessReceiverEngine;
import net.firedevops.firemud.gamesession.service.GameSessionJwtReadinessReceiverProtoMapper;
import net.firedevops.firemud.gamesession.v1.GameSessionJwtReadinessReceiverServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReceiveReadinessProbeRequest;
import net.firedevops.firemud.gamesession.v1.ReceiveReadinessProbeResponse;

/**
 * Unregistered, non-authorizing receiver for one exact Game Session Pod. Explicit transport
 * composition must attach the authenticated peer-identity interceptor; ordinary scanning does not
 * expose this adapter.
 */
public final class GameSessionJwtReadinessReceiverGrpcService
    extends GameSessionJwtReadinessReceiverServiceGrpc
        .GameSessionJwtReadinessReceiverServiceImplBase {
  private static final String UNAVAILABLE = "Game Session readiness receiver is unavailable";

  private final GameSessionJwtReadinessReceiverEngine receiver;
  private final Runnable requireCurrentFixture;

  public GameSessionJwtReadinessReceiverGrpcService(
      GameSessionJwtReadinessReceiverEngine receiver) {
    this(receiver, () -> {});
  }

  public GameSessionJwtReadinessReceiverGrpcService(
      GameSessionJwtReadinessReceiverEngine receiver, Runnable requireCurrentFixture) {
    this.receiver = Objects.requireNonNull(receiver);
    this.requireCurrentFixture = Objects.requireNonNull(requireCurrentFixture);
  }

  @Override
  public void receiveReadinessProbe(
      ReceiveReadinessProbeRequest request,
      StreamObserver<ReceiveReadinessProbeResponse> responseObserver) {
    try {
      ReceiveReadinessProbeResponse receipt = receiver.receiveReadinessProbe(request);
      requireCurrentFixture.run();
      responseObserver.onNext(receipt);
      responseObserver.onCompleted();
    } catch (GameSessionJwtReadinessProbeOwnerWorkloadGuard.ReceiverCallerDeniedException denied) {
      responseObserver.onError(
          Status.PERMISSION_DENIED
              .withDescription("Authorized Account workload is required")
              .asRuntimeException());
    } catch (GameSessionJwtReadinessReceiverProtoMapper.InvalidReceiverRequestException invalid) {
      responseObserver.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Game Session readiness request is invalid")
              .asRuntimeException());
    } catch (AccountAsymmetricJwtVerifier.VerificationException rejected) {
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Current Account readiness probe was not verified")
              .asRuntimeException());
    } catch (RuntimeException unavailable) {
      responseObserver.onError(
          Status.UNAVAILABLE.withDescription(UNAVAILABLE).asRuntimeException());
    }
  }
}
