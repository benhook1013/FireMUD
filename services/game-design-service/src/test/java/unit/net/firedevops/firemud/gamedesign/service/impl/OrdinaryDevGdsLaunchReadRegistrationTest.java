package net.firedevops.firemud.gamedesign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.testing.AuthoringFixtures;
import net.firedevops.firemud.gamedesign.dto.CompleteLaunchBindingDto;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.service.CompleteLaunchBindingService;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GetCompleteLaunchBindingResponse;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;
import net.firedevops.firemud.gamedesign.v1.ResolveAuthoredWorldSourceRequest;
import net.firedevops.firemud.gamedesign.v1.WorldPendingLaunchReadScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Which caller each ordinary launch read serves, before any stored evidence is touched. */
class OrdinaryDevGdsLaunchReadRegistrationTest {
  private static final UUID TENANT = new UUID(0, 1);
  private static final GetLaunchDescriptorRequest BINDING =
      GetLaunchDescriptorRequest.newBuilder()
          .setRequestId(new UUID(0, 2).toString())
          .setCanonicalTenantId(TENANT.toString())
          .setWorldSlug("first-world")
          .setControlPlaneRequestId("first-walk-launch-" + new UUID(0, 3))
          .setExpectedRequestDigest("sha256:" + "a".repeat(64))
          .setExpectedResultDigest("sha256:" + "b".repeat(64))
          .build();
  private final GameDesignGrpcService gameDesign = mock(GameDesignGrpcService.class);
  private final CompleteLaunchBindingService bindings = mock(CompleteLaunchBindingService.class);
  private final GameAuthoredWorldSourceRepository sources =
      mock(GameAuthoredWorldSourceRepository.class);
  private final AtomicReference<GrpcPeerIdentity> peer = new AtomicReference<>();
  private Server server;
  private ManagedChannel channel;

  @AfterEach
  void stop() {
    if (channel != null) channel.shutdownNow();
    if (server != null) server.shutdownNow();
  }

  @Test
  void onlyWorldReachesTheGuardedCompleteBindingAndGameSessionReadsItsOwnLaunch() throws Exception {
    var stub = GameDesignServiceGrpc.newBlockingStub(channel());
    doAnswer(
            call -> {
              StreamObserver<GetCompleteLaunchBindingResponse> observer = call.getArgument(1);
              observer.onNext(GetCompleteLaunchBindingResponse.getDefaultInstance());
              observer.onCompleted();
              return null;
            })
        .when(gameDesign)
        .getCompleteLaunchBinding(any(), any());

    peer("world-management-service", "playable-dev");
    assertThat(stub.getCompleteLaunchBinding(BINDING))
        .isEqualTo(GetCompleteLaunchBindingResponse.getDefaultInstance());
    verify(gameDesign).getCompleteLaunchBinding(eq(BINDING), any());
    verifyNoInteractions(bindings);

    peer("game-session-service", "playable-dev");
    for (var changed :
        new GetLaunchDescriptorRequest[] {
          BINDING.toBuilder().setControlPlaneRequestId("operator-launch").build(),
          BINDING.toBuilder().setCanonicalTenantId("not-a-uuid").build(),
          BINDING.toBuilder().setCanonicalTenantId(new UUID(0, 0).toString()).build(),
          BINDING.toBuilder().setRequestId(new UUID(0, 0).toString()).build(),
          BINDING.toBuilder()
              .setWorldPendingOperation(WorldPendingLaunchReadScope.getDefaultInstance())
              .build()
        }) {
      refuses(Status.Code.INVALID_ARGUMENT, () -> stub.getCompleteLaunchBinding(changed));
    }
    verifyNoInteractions(bindings);

    when(bindings.getCompleteLaunchBinding(any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalArgumentException("private detail"));
    refuses(Status.Code.FAILED_PRECONDITION, () -> stub.getCompleteLaunchBinding(BINDING));
    verify(bindings)
        .getCompleteLaunchBinding(
            new UUID(0, 2),
            TENANT,
            "first-world",
            BINDING.getControlPlaneRequestId(),
            BINDING.getExpectedRequestDigest(),
            BINDING.getExpectedResultDigest());
  }

  @Test
  void gameSessionReceivesTheCompleteBindingOnlyFromPlayableDev() throws Exception {
    var stub = GameDesignServiceGrpc.newBlockingStub(channel());
    peer("game-session-service", "playable-dev");
    for (String namespace : new String[] {"playable-dev", "test"}) {
      var binding = binding(namespace);
      var descriptor = binding.descriptor();
      var request =
          BINDING.toBuilder()
              .setCanonicalTenantId(descriptor.canonicalTenantId().toString())
              .setWorldSlug(descriptor.worldSlug())
              .setExpectedRequestDigest(descriptor.requestDigest())
              .setExpectedResultDigest(descriptor.resultDigest())
              .build();
      when(bindings.getCompleteLaunchBinding(any(), any(), any(), any(), any(), any()))
          .thenReturn(binding);

      if ("playable-dev".equals(namespace)) {
        var response = stub.getCompleteLaunchBinding(request);
        assertThat(response.getRequestId()).isEqualTo(request.getRequestId());
        assertThat(response.getLaunchDescriptor().getAuthoredWorldBinding().getResultDigest())
            .isEqualTo(descriptor.resultDigest());
        assertThat(response.getReleaseAttestation().getEvidenceDigest())
            .isEqualTo(binding.releaseAttestation().evidenceDigest());
      } else {
        refuses(Status.Code.FAILED_PRECONDITION, () -> stub.getCompleteLaunchBinding(request));
      }
    }
  }

  @Test
  void otherWorkloadsNeverReachTheLaunchDescriptors() throws Exception {
    var stub = GameDesignServiceGrpc.newBlockingStub(channel());
    for (var refused :
        new String[][] {
          {"account-service", "playable-dev"},
          {"world-management-service", "firemud"},
          {"game-session-service", "firemud"}
        }) {
      peer(refused[0], refused[1]);
      refuses(Status.Code.PERMISSION_DENIED, () -> stub.getCompleteLaunchBinding(BINDING));
    }
    verifyNoInteractions(gameDesign, bindings);
  }

  @Test
  void theOrdinaryLaunchSourceReadServesOnlyGameSessionInPlayableDev() throws Exception {
    var stub = AuthoredWorldSourceReadServiceGrpc.newBlockingStub(channel());
    var request =
        ResolveAuthoredWorldSourceRequest.newBuilder()
            .setRequestId(new UUID(0, 2).toString())
            .setOperationId(new UUID(0, 4).toString())
            .setCanonicalTenantId(TENANT.toString())
            .setWorldSlug("first-world")
            .build();
    for (var refused :
        new String[][] {
          {"world-management-service", "playable-dev"},
          {"account-service", "playable-dev"},
          {"game-session-service", "firemud"}
        }) {
      peer(refused[0], refused[1]);
      refuses(Status.Code.PERMISSION_DENIED, () -> stub.resolveAuthoredWorldSource(request));
    }
    verifyNoInteractions(sources);

    peer("game-session-service", "playable-dev");
    when(sources.read(new UUID(0, 4), TENANT, "first-world", "playable-dev"))
        .thenReturn(Optional.empty());
    refuses(Status.Code.NOT_FOUND, () -> stub.resolveAuthoredWorldSource(request));
    verify(sources).read(new UUID(0, 4), TENANT, "first-world", "playable-dev");
  }

  private io.grpc.Channel channel() throws Exception {
    server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .addService(
                ServerInterceptors.intercept(
                    OrdinaryDevGdsLaunchReadRegistration.guardedLaunchDescriptors(
                        gameDesign, bindings),
                    new Peer()))
            .addService(
                ServerInterceptors.intercept(
                    AuthoredWorldSourceReadGrpcService.forOrdinaryLaunch(sources), new Peer()))
            .build()
            .start();
    channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
    return channel;
  }

  private void peer(String service, String namespace) {
    peer.set(
        new GrpcPeerIdentity(
            "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service));
  }

  private static void refuses(Status.Code code, Runnable call) {
    assertThatThrownBy(call::run)
        .isInstanceOf(StatusRuntimeException.class)
        .satisfies(failure -> {
          assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(code);
          assertThat(failure).hasMessageNotContaining("private detail");
        });
  }

  private final class Peer implements ServerInterceptor {
    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
        ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
      return Contexts.interceptCall(
          Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer.get()),
          call,
          headers,
          next);
    }
  }

  /** The shared fixture's launch, moved to this namespace and an ordinary launch request. */
  private static CompleteLaunchBindingDto binding(String namespace) throws Exception {
    var retained = AuthoringFixtures.lifecycleEvidence("PREPARING", 1L).launchBinding();
    var base = retained.descriptor();
    var descriptor =
        AuthoredWorldLaunchDescriptorEvidence.create(
            new AuthoredWorldLaunchDescriptorEvidence.Request(
                namespace,
                BINDING.getControlPlaneRequestId(),
                base.canonicalTenantId(),
                base.worldSlug(),
                base.authoredWorldSourceOperationId(),
                base.authoredWorldSourceEvidenceDigest(),
                base.gameTemplateId(),
                false,
                null,
                false,
                null,
                false,
                null,
                false,
                null),
            base.launchDescriptorId(),
            base.versionId(),
            false,
            null,
            "{}",
            base.generationConfigRevision(),
            9L,
            base.versionStateEpoch(),
            base.publishedReleaseBundleRef(),
            false,
            null);
    var release = retained.releaseAttestation();
    var participants =
        release.participantDigests().stream()
            .map(participant ->
                new AuthoredWorldReleaseAttestationEvidence.Participant(
                    participant.participantKey(),
                    participant.scopeValue(),
                    participant.baseVersionIdPresent(),
                    participant.baseVersionId(),
                    participant.appliedCommitId(),
                    participant.contentDigest(),
                    AuthoredWorldReleaseAttestationEvidence.supportedParticipantDigestSchema(
                        participant.participantKey(),
                        AuthoredWorldReleaseAttestationEvidence.SCHEMA_VERSION),
                    participant.abilitySchemaDigestPresent(),
                    participant.abilitySchemaDigest()))
            .toList();
    return new CompleteLaunchBindingDto(
        descriptor,
        AuthoredWorldReleaseAttestationEvidence.create(
            namespace,
            descriptor.resultDigest(),
            release.canonicalTenantId(),
            release.canonicalVersionId(),
            release.worldSlug(),
            release.authoredWorldSourceOperationId(),
            release.authoredWorldSourceEvidenceDigest(),
            release.launchDescriptorId(),
            release.publishedReleaseBundleRef(),
            release.versionStateEpoch(),
            release.publishWorkflowId(),
            release.commitId(),
            participants,
            release.manifestHash(),
            release.manifestSchemaVersion(),
            release.requiredManifestAssetKeys(),
            release.artifactDigests(),
            release.commandDefinitions(),
            release.generationConfigRevision()));
  }
}
