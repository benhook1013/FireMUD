package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.CallOptions;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.v1.OrdinaryLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.PingRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

class OrdinaryFirstWalkWorldConfigurationTest {
  private static final int[] PORTS = {
    FirstWalkPorts.WORLD_AUTHORING,
    FirstWalkPorts.WORLD_LAUNCH,
    FirstWalkPorts.WORLD_READ,
    FirstWalkPorts.WORLD_PLAYER,
    FirstWalkPorts.WORLD_LOOK,
    FirstWalkPorts.WORLD_OPERATOR
  };
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withBean(
              WorldDraftDesignDigestService.class, () -> mock(WorldDraftDesignDigestService.class))
          .withBean(ObjectMapper.class, ObjectMapper::new)
          .withBean(RoomService.class, () -> mock(RoomService.class))
          .withUserConfiguration(OrdinaryFirstWalkWorldConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(
                directory,
                OrdinaryFirstWalkWorldConfiguration.SERVICE,
                "game-session-service",
                "game-logic-service")
            .set("firemud.first-walk.world-deployment-uid", "77777777-7777-4777-8777-777777777777")
            .set("firemud.first-walk.world-image", "firemud/world@sha256:" + "c".repeat(64));
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
  }

  @Test
  void bindsItsSixPrivateListenersAndReleasesThem() {
    FirstWalkStartupContract.exactWhenOn(runner, install, PORTS);
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(runner, install, PORTS);
    FirstWalkStartupContract.refusesWithout(
        runner,
        install,
        "pod-ip",
        "mount-root",
        "cluster-uid",
        "namespace-uid",
        "generation",
        "target-sha256",
        "world-deployment-uid",
        "world-image");
    FirstWalkStartupContract.refuses(
        runner,
        install,
        "another installation's target",
        new String[] {"firemud.first-walk.namespace-uid=88888888-8888-4888-8888-888888888888"},
        PORTS);
  }

  @Test
  void refusesTheWorkloadCaAsTheOperatorCa() throws Exception {
    Files.copy(
        Path.of(install.tls().getCaCert()),
        install.root().resolve("operator/ca.crt"),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    FirstWalkStartupContract.refuses(
        runner, install, "workload CA as operator CA", new String[0], PORTS);
  }

  /** The operator listener trusts only the install tool's CA, so a workload cannot even connect. */
  @Test
  void aWorkloadCertificateCannotReachTheOperatorListener() {
    runner
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(pingAsGameSession(FirstWalkPorts.WORLD_OPERATOR))
              .isEqualTo(Status.Code.UNAVAILABLE);
          // The same certificate completes the handshake on a workload listener, where an
          // unregistered method is refused by the server itself.
          assertThat(pingAsGameSession(FirstWalkPorts.WORLD_PLAYER))
              .isNotIn(Status.Code.OK, Status.Code.UNAVAILABLE);
        });
  }

  private Status.Code pingAsGameSession(int port) throws Exception {
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                "127.0.0.1:" + port,
                port,
                install.caller(directory.resolve("caller"), "game-session-service"),
                true);
    try {
      ClientCalls.blockingUnaryCall(
          channel,
          WorldManagementServiceGrpc.getPingMethod(),
          CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
          PingRequest.getDefaultInstance());
      return Status.Code.OK;
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    } finally {
      channel.shutdownNow();
    }
  }

  /** Only Game Logic reaches LOOK; its empty request is refused before any read. */
  @Test
  void admitsOnlyGameLogicToLookOverRealMtls() {
    runner
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(lookAs("game-logic-service")).isEqualTo(Status.Code.INVALID_ARGUMENT);
          assertThat(lookAs("game-session-service")).isEqualTo(Status.Code.PERMISSION_DENIED);
        });
  }

  private Status.Code lookAs(String caller) throws Exception {
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                "127.0.0.1:" + FirstWalkPorts.WORLD_LOOK,
                FirstWalkPorts.WORLD_LOOK,
                install.caller(directory.resolve("look-" + caller), caller),
                true);
    try {
      OrdinaryLookWorldServiceGrpc.newBlockingStub(channel)
          .withDeadlineAfter(10, TimeUnit.SECONDS)
          .readOrdinaryLookRoom(ReadOrdinaryLookRoomRequest.getDefaultInstance());
      return Status.Code.OK;
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    } finally {
      channel.shutdownNow();
    }
  }
}
