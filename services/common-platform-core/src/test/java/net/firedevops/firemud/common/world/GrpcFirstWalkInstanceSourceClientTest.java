package net.firedevops.firemud.common.world;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.ManagedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GrpcFirstWalkInstanceSourceClientTest {
  /** {@code GrpcChannelFactoryTest} covers what that channel does with a resolver's own policy. */
  @Test
  void eachReadUsesTheChannelThatNeverRetries(@TempDir Path directory) throws Exception {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(Files.writeString(directory.resolve("tls.crt"), "certificate").toString());
    tls.setPrivateKey(Files.writeString(directory.resolve("tls.key"), "key").toString());
    tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "ca").toString());
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService("127.0.0.1:6570");
    var channels = mock(GrpcChannelFactory.class);
    when(channels.buildChannelWithoutRetries(eq("127.0.0.1:6570"), anyInt(), eq(tls), anyBoolean()))
        .thenReturn(mock(ManagedChannel.class));
    try (var client = new GrpcFirstWalkInstanceSourceClient(endpoints, tls, channels)) {
      client.init();
      verify(channels).buildChannelWithoutRetries(any(), anyInt(), any(), anyBoolean());
      verifyNoMoreInteractions(channels);
    }
  }
}
