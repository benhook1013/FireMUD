package net.firedevops.firemud.gamesession.service;

import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import net.firedevops.firemud.account.v1.AccountJwtReadinessProbeOwnerServiceGrpc;
import net.firedevops.firemud.account.v1.GetCurrentReadinessProbeOwnerRequest;
import net.firedevops.firemud.account.v1.GetCurrentReadinessProbeOwnerResponse;
import net.firedevops.firemud.account.v1.GetCurrentReadinessReceiverMetadataRequest;
import net.firedevops.firemud.account.v1.GetCurrentReadinessReceiverMetadataResponse;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Direct mTLS-only client for the exact Account readiness owner read; attaches no bearer token. */
public final class GameSessionJwtReadinessProbeOwnerClient
    implements GameSessionJwtReadinessProbeOwnerReadPort,
        GameSessionJwtReadinessReceiverMetadataReadPort {
  private static final int DEFAULT_ACCOUNT_PORT = 6565;
  private static final long DEADLINE_SECONDS = 15L;
  private static final long SHUTDOWN_SECONDS = 2L;

  private final ServiceEndpointsProperties endpoints;
  private final CommonGrpcClientProperties tlsProperties;
  private final GrpcChannelFactory channelFactory;
  private final String workloadNamespace;
  private final boolean requireCallingAccountLeaf;

  public GameSessionJwtReadinessProbeOwnerClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      String workloadNamespace) {
    this(endpoints, tlsProperties, channelFactory, workloadNamespace, false);
  }

  GameSessionJwtReadinessProbeOwnerClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      String workloadNamespace,
      boolean requireCallingAccountLeaf) {
    this.requireCallingAccountLeaf = requireCallingAccountLeaf;
    this.endpoints = Objects.requireNonNull(endpoints).copy();
    this.tlsProperties = Objects.requireNonNull(tlsProperties).copy();
    this.channelFactory = Objects.requireNonNull(channelFactory);
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)
        || this.tlsProperties.isPlaintext()
        || blank(this.tlsProperties.getCertChain())
        || blank(this.tlsProperties.getPrivateKey())
        || blank(this.tlsProperties.getCaCert())) {
      throw new IllegalArgumentException("Protected Account mTLS client configuration is required");
    }
    this.workloadNamespace = workloadNamespace;
  }

  @Override
  public GetCurrentReadinessProbeOwnerResponse readCurrent(
      GetCurrentReadinessProbeOwnerRequest request) {
    Objects.requireNonNull(request, "Current Account owner read request is required");
    return callAccount(service -> service.getCurrentReadinessProbeOwner(request));
  }

  @Override
  public GetCurrentReadinessReceiverMetadataResponse readCurrent(
      GetCurrentReadinessReceiverMetadataRequest request) {
    Objects.requireNonNull(request, "Current Account receiver metadata request is required");
    return callAccount(service -> service.getCurrentReadinessReceiverMetadata(request));
  }

  private <T> T callAccount(
      Function<
              AccountJwtReadinessProbeOwnerServiceGrpc
                  .AccountJwtReadinessProbeOwnerServiceBlockingStub,
              T>
          call) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new OwnerReadUnavailableException();
    }
    ManagedChannel channel = null;
    try {
      String target = endpoints.getAccountService();
      if (blank(target)) {
        target = "account-service:" + DEFAULT_ACCOUNT_PORT;
      }
      String expectedAccountUri =
          "spiffe://firemud/ns/" + workloadNamespace + "/sa/account-service";
      String expectedLeaf = null;
      if (requireCallingAccountLeaf) {
        var caller = GrpcPeerIdentity.current();
        var evidence = GrpcPeerCertificateEvidence.current();
        if (caller == null || !expectedAccountUri.equals(caller.uri()) || evidence == null) {
          throw new OwnerReadUnavailableException();
        }
        expectedLeaf = evidence.leafSha256();
      }
      channel = channelFactory.buildChannel(target, DEFAULT_ACCOUNT_PORT, tlsProperties, false);
      var accountChannel =
          ClientInterceptors.intercept(
              channel,
              new GrpcServerPeerIdentityClientInterceptor(expectedAccountUri, expectedLeaf));
      return call.apply(
          AccountJwtReadinessProbeOwnerServiceGrpc.newBlockingStub(accountChannel)
              .withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS));
    } catch (RuntimeException | javax.net.ssl.SSLException unavailable) {
      throw new OwnerReadUnavailableException();
    } finally {
      if (channel != null) {
        channel.shutdownNow();
        try {
          if (!channel.awaitTermination(SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
            throw new OwnerReadUnavailableException();
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new OwnerReadUnavailableException();
        }
      }
    }
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  public static final class OwnerReadUnavailableException extends RuntimeException {
    public OwnerReadUnavailableException() {
      super("Current Account readiness owner evidence is unavailable");
    }
  }
}
