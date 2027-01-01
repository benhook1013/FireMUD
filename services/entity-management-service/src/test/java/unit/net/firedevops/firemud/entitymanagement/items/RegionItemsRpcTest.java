package net.firedevops.firemud.entitymanagement.items;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchRequest;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchResponse;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFacts;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsRequest;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

class RegionItemsRpcTest {
  private static final String NS = "spiffe://firemud/ns/playable-dev/sa/";

  @Test
  void methodGrantsDistinguishSessionFromLogicAndCheckTheNamespace() throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "item-test-ca",
            new IdentitySpec("entity", NS + "entity-management-service", true),
            new IdentitySpec("session", NS + "game-session-service", false),
            new IdentitySpec("logic", NS + "game-logic-service", false),
            new IdentitySpec("other", "spiffe://firemud/ns/dev/sa/game-session-service", false));
    var repository = mock(RegionItemRepository.class);
    // Without a connection. A statement would answer UNAVAILABLE, not one of the codes below.
    var sql = DSL.using(SQLDialect.POSTGRES);
    var setup = mock(WorldItemSetup.class);
    var facts = ReadItemFactsRequest.getDefaultInstance();
    var carried = ReadCarriedRequest.getDefaultInstance();
    var apply = ApplyItemBatchRequest.getDefaultInstance();
    var settle = RegionItemsServiceSettleRegionRequest.getDefaultInstance();
    when(repository.apply(apply.getBatch()))
        .thenReturn(ApplyItemBatchResponse.getDefaultInstance());
    when(repository.settle(settle))
        .thenReturn(RegionItemsServiceSettleRegionResponse.getDefaultInstance());
    var oversized =
        ItemFacts.newBuilder()
            .setCommandId("large")
            .addItems(ItemFact.newBuilder().setItemId("x".repeat(4 * 1024 * 1024)));
    var small = ItemFacts.newBuilder().setCommandId("small").build();
    when(repository.facts(facts))
        .thenReturn(ReadItemFactsResponse.newBuilder().addFacts(oversized).addFacts(small).build());
    var entity = pki.identity("entity");
    var builder =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(entity.privateKey(), entity.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build());
    RegionItemsRpc.bind(sql, repository, setup).forEach(builder::addService);
    var server = builder.build().start();
    try {
      for (var alias : new String[] {"other", "logic", "session"}) {
        var identity = pki.identity(alias);
        var channel =
            NettyChannelBuilder.forAddress("localhost", server.getPort())
                .sslContext(
                    GrpcSslContexts.forClient()
                        .trustManager(pki.caCertificate())
                        .keyManager(identity.privateKey(), identity.certificate())
                        .build())
                .build();
        try {
          var stub =
              RegionItemsServiceGrpc.newBlockingStub(channel)
                  .withDeadlineAfter(10, TimeUnit.SECONDS);
          if ("session".equals(alias)) {
            stub.applyItemBatch(apply);
            stub.settleRegion(settle);
            stub.setUpWorldItems(SetUpWorldItemsRequest.getDefaultInstance());
          } else {
            refused(
                () -> stub.setUpWorldItems(SetUpWorldItemsRequest.getDefaultInstance()),
                Status.Code.PERMISSION_DENIED);
            refused(() -> stub.applyItemBatch(apply), Status.Code.PERMISSION_DENIED);
            refused(() -> stub.settleRegion(settle), Status.Code.PERMISSION_DENIED);
          }
          if ("logic".equals(alias)) {
            var frames = stub.readItemFacts(facts);
            assertThat(frames.next().getFactsList())
                .containsExactly(oversized.clearItems().setUnreadable(true).build());
            assertThat(frames.next().getFactsList()).containsExactly(small);
            assertThat(frames.hasNext()).isFalse();
            refused(() -> stub.readCarried(carried), Status.Code.INVALID_ARGUMENT);
          } else {
            refused(() -> stub.readItemFacts(facts).hasNext(), Status.Code.PERMISSION_DENIED);
            refused(() -> stub.readCarried(carried), Status.Code.PERMISSION_DENIED);
          }
        } finally {
          channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
      }
    } finally {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void refused(Runnable call, Status.Code expected) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure -> assertThat(failure.getStatus().getCode()).isEqualTo(expected));
  }
}
