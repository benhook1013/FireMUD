package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.Root;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc.CanonicalPlayerMovementServiceBlockingStub;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementSettlement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CanonicalWorldMovementClientTest {
  @TempDir Path directory;

  private enum Rpc {
    ROUTE,
    RECEIPT,
    COMMIT,
    SETTLE
  }

  @ParameterizedTest
  @EnumSource(Rpc.class)
  void selectedChannelSurvivesReloadBeforeEveryMovementRpcStarts(Rpc rpc) throws Exception {
    try (var f = new Fixture();
        var executor = Executors.newSingleThreadExecutor()) {
      var selected = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      when(f.stub.withMaxOutboundMessageSize(2048))
          .thenAnswer(invocation -> {
            selected.countDown();
            assertThat(resume.await(5L, TimeUnit.SECONDS)).isTrue();
            return f.stub;
          });
      when(f.stub.readMovementRoute(any())).thenReturn(f.route);
      when(f.stub.readMovementReceipt(any())).thenReturn(f.response);
      when(f.stub.commitMovement(any())).thenReturn(f.response);
      when(f.stub.settleMovement(any())).thenReturn(f.settlement().setApplied(f.response).build());
      var deadline = OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE);
      var pending =
          executor.submit(() ->
              switch (rpc) {
                case ROUTE -> f.client.readRoute(f.placement, f.plan.regionId(), "north");
                case RECEIPT -> f.client.readReceipt(f.move);
                case COMMIT -> f.client.commit(f.move);
                case SETTLE -> f.client.settle(f.move, deadline);
              });
      try {
        assertThat(selected.await(5L, TimeUnit.SECONDS)).isTrue();
        verify(f.stub, never()).readMovementRoute(any());
        verify(f.stub, never()).readMovementReceipt(any());
        verify(f.stub, never()).commitMovement(any());
        ReflectionTestUtils.invokeMethod(f.client, "reloadChannel");
        verify(f.original, never()).shutdown();
      } finally {
        resume.countDown();
      }
      var expected =
          switch (rpc) {
            case ROUTE -> Optional.of(f.route);
            case RECEIPT -> Optional.of(f.receipt);
            case COMMIT -> f.receipt;
            case SETTLE -> Optional.of(f.receipt);
          };
      assertThat(pending.get(5L, TimeUnit.SECONDS)).isEqualTo(expected);
      verify(f.original).shutdown();
      verify(f.replacement, never()).shutdown();
      verify(f.stub).withMaxOutboundMessageSize(2048);
      verify(f.stub).withMaxInboundMessageSize(1024);
      if (rpc != Rpc.SETTLE) verify(f.stub).withDeadlineAfter(10L, TimeUnit.SECONDS);
      switch (rpc) {
        case ROUTE -> {
          verify(f.stub).withMaxOutboundMessageSize(16 * 1024);
          verify(f.stub).readMovementRoute(any());
        }
        case RECEIPT -> verify(f.stub).readMovementReceipt(any());
        case COMMIT -> verify(f.stub).commitMovement(any());
        case SETTLE -> verify(f.stub).settleMovement(any());
      }
    }
  }

  @Test
  void onlyReadNotFoundMapsToEmptyAndBorrowedDeadlineIsNotExtended() throws Exception {
    try (var f = new Fixture()) {
      var missing = Status.NOT_FOUND.asRuntimeException();
      var unavailable = Status.UNAVAILABLE.asRuntimeException();
      when(f.stub.readMovementRoute(any())).thenThrow(missing, unavailable);
      when(f.stub.readMovementReceipt(any())).thenThrow(missing, unavailable);
      when(f.stub.commitMovement(any())).thenThrow(missing);
      assertThat(f.client.readRoute(f.placement, f.plan.regionId(), "north")).isEmpty();
      assertThat(f.client.readReceipt(f.move)).isEmpty();
      assertThatThrownBy(() -> f.client.readRoute(f.placement, f.plan.regionId(), "north"))
          .isSameAs(unavailable);
      assertThatThrownBy(() -> f.client.readReceipt(f.move)).isSameAs(unavailable);
      var deadline = OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE);
      assertThatThrownBy(() -> f.client.commit(f.move, deadline)).isSameAs(missing);
      var actual = ArgumentCaptor.forClass(Deadline.class);
      verify(f.stub).withDeadline(actual.capture());
      assertThat(actual.getValue().compareTo(deadline.toGrpcDeadline())).isLessThanOrEqualTo(0);
    }
  }

  @Test
  void onlyWorldsOwnExclusionOfThisExactMoveSettlesItAsNotApplied() throws Exception {
    try (var f = new Fixture()) {
      var deadline = OperationDeadline.start(Clock.systemUTC(), Long.MAX_VALUE);
      when(f.stub.settleMovement(any())).thenReturn(f.settlement().setExcluded(true).build());
      assertThat(f.client.settle(f.move, deadline)).isEmpty();
      var actual = ArgumentCaptor.forClass(Deadline.class);
      verify(f.stub).withDeadline(actual.capture());
      assertThat(actual.getValue().compareTo(deadline.toGrpcDeadline())).isLessThanOrEqualTo(0);
      for (var wrong :
          java.util.List.of(
              f.settlement(),
              f.settlement().setExcluded(false),
              f.settlement().setExcluded(true).setSchemaVersion(2),
              f.settlement().setExcluded(true).setEffectUuid(UUID.randomUUID().toString()),
              f.settlement().setExcluded(true).setRequestDigest("sha256:" + "a".repeat(64)))) {
        when(f.stub.settleMovement(any())).thenReturn(wrong.build());
        assertThatThrownBy(() -> f.client.settle(f.move, deadline))
            .isInstanceOf(IllegalStateException.class);
      }
      // "Not found" is not World's exclusion.
      var missing = Status.NOT_FOUND.asRuntimeException();
      when(f.stub.settleMovement(any())).thenThrow(missing);
      assertThatThrownBy(() -> f.client.settle(f.move, deadline)).isSameAs(missing);
    }
  }

  @Test
  void expiredDeadlineAndAmbientSqlCannotDispatchAnyMovementRpc() throws Exception {
    try (var f = new Fixture()) {
      var clock = Clock.systemUTC();
      var expired = OperationDeadline.start(clock, clock.millis() - 1);
      assertThatThrownBy(() -> f.client.commit(f.move, expired))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Movement operation deadline expired");
      assertThatThrownBy(() -> f.client.settle(f.move, expired))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Movement operation deadline expired");
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        assertThatThrownBy(() -> f.client.commit(f.move))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("World movement requires no ambient Game Session transaction");
        var live = OperationDeadline.start(clock, Long.MAX_VALUE);
        assertThatThrownBy(() -> f.client.settle(f.move, live))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("World movement requires no ambient Game Session transaction");
      } finally {
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
      verify(f.stub, never()).commitMovement(any());
      verify(f.stub, never()).settleMovement(any());
      verify(f.stub, never()).readMovementReceipt(any());
      verify(f.stub, never()).readMovementRoute(any());
    }
  }

  private final class Fixture implements AutoCloseable {
    final ManagedChannel original = mock(ManagedChannel.class);
    final ManagedChannel replacement = mock(ManagedChannel.class);
    final CanonicalPlayerMovementServiceBlockingStub stub =
        mock(CanonicalPlayerMovementServiceBlockingStub.class);
    final CanonicalMovementPlan plan =
        new CanonicalMovementPlan(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "SHARED",
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            7,
            "move-1",
            10,
            1,
            11);
    final UUID effect = UUID.fromString("12345678-1234-7123-8123-123456789abc");
    final RetainedMove move = new RetainedMove(plan, new Root(effect, plan.digest(), false));
    final WorldReceipt receipt = new WorldReceipt(effect, plan.digest(), 11, 2);
    final CanonicalWorldMovementReceipt response =
        CanonicalWorldMovementReceipt.newBuilder()
            .setSchemaVersion(1)
            .setEffectUuid(effect.toString())
            .setRequestDigest(plan.digest())
            .setToRoomInstanceId(11)
            .setToLocationVersion(2)
            .build();
    final CanonicalInitialPlayerLocationRequest placement =
        CanonicalInitialPlayerLocationRequest.newBuilder()
            .setPlacementOperationUuid(UUID.randomUUID().toString())
            .setCharacterUuid(plan.characterId().toString())
            .setActiveLifecycleEpoch(1)
            .build();
    final CanonicalWorldMovementRoute route =
        CanonicalWorldMovementRoute.newBuilder()
            .setSchemaVersion(1)
            .setPlacementOperationUuid(placement.getPlacementOperationUuid())
            .setCharacterUuid(placement.getCharacterUuid())
            .setDirection("north")
            .setOperationalRegionUuid(plan.regionId().toString())
            .setLifecycleEpoch(1)
            .setFromRoomInstanceId(10)
            .setFromLocationVersion(1)
            .setToRoomInstanceId(11)
            .build();
    final CanonicalWorldMovementClient client;

    Fixture() throws Exception {
      var tls = new CommonGrpcClientProperties();
      tls.setCertChain(Files.writeString(directory.resolve("client.crt"), "test-cert").toString());
      tls.setPrivateKey(Files.writeString(directory.resolve("client.key"), "test-key").toString());
      tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "test-ca").toString());
      var channels = mock(GrpcChannelFactory.class);
      when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean()))
          .thenReturn(original, replacement);
      when(stub.withMaxOutboundMessageSize(2048)).thenReturn(stub);
      when(stub.withMaxOutboundMessageSize(16 * 1024)).thenReturn(stub);
      when(stub.withMaxInboundMessageSize(1024)).thenReturn(stub);
      when(stub.withDeadlineAfter(10L, TimeUnit.SECONDS)).thenReturn(stub);
      when(stub.withDeadline(any())).thenReturn(stub);
      client =
          new CanonicalWorldMovementClient(
              new ServiceEndpointsProperties(), tls, channels, "world-test");
      client.init();
      ReflectionTestUtils.setField(client, "stub", stub);
    }

    CanonicalWorldMovementSettlement.Builder settlement() {
      return CanonicalWorldMovementSettlement.newBuilder()
          .setSchemaVersion(1)
          .setEffectUuid(effect.toString())
          .setRequestDigest(plan.digest());
    }

    @Override
    public void close() throws IOException {
      client.close();
    }
  }
}
