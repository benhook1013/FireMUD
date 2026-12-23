package net.firedevops.firemud.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.publication.SelectedOwnerWorldInventoryReadEvidence;
import org.junit.jupiter.api.Test;

class OrdinaryDevAuthoringPrivateServerFactoryTest {
  @Test
  void requiresExactPurposeDescriptorsAndRetainsFiniteTransportCeilings() {
    assertThat(GrpcRequestBytePolicy.ordinaryDevWorldAuthoring().transportMaximumBytes())
        .isEqualTo(SelectedOwnerWorldInventoryReadEvidence.MAX_WIRE_BYTES);
  }

  @Test
  void privateOptInRejectsWildcardPublicOrOldFixtureNamespace() {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        true, "playable-dev", "127.0.0.1:23456");
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        true, "playable-dev", "10.12.23.45:23456");
    for (String address :
        List.of(
            "0.0.0.0:23456",
            "localhost:23456",
            "8.8.8.8:23456",
            "127.0.0.1:0",
            "10.0.256.1:23456")) {
      assertThatThrownBy(() ->
              OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
                  true, "playable-dev", address))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() ->
            OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
                false, "playable-dev", "127.0.0.1:23456"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
                true, "dev", "127.0.0.1:23456"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
