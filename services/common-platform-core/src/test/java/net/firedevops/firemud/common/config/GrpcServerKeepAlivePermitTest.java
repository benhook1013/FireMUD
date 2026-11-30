package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import org.junit.jupiter.api.Test;

class GrpcServerKeepAlivePermitTest {

  @Test
  void serversAdmitThePlatformChannelPingInterval() {
    Duration client = GrpcChannelFactory.KEEP_ALIVE_TIME;

    // Unset and the framework's five-minute default both fall back to the client interval.
    assertThat(CommonGrpcRequestBoundsAutoConfiguration.platformPermitTime(null)).isEqualTo(client);
    assertThat(CommonGrpcRequestBoundsAutoConfiguration.platformPermitTime(Duration.ofMinutes(5)))
        .isEqualTo(client);
    // A configured permit time at or below the client interval is kept.
    assertThat(CommonGrpcRequestBoundsAutoConfiguration.platformPermitTime(client))
        .isEqualTo(client);
    assertThat(CommonGrpcRequestBoundsAutoConfiguration.platformPermitTime(Duration.ofSeconds(10)))
        .isEqualTo(Duration.ofSeconds(10));
  }
}
