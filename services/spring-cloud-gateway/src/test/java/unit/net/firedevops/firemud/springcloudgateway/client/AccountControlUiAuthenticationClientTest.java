package net.firedevops.firemud.springcloudgateway.client;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Status;
import org.junit.jupiter.api.Test;

class AccountControlUiAuthenticationClientTest {
  @Test
  void distinguishesUnimplementedContractFromRetryableAuthorityOutage() {
    assertThat(
            AccountControlUiAuthenticationClient.authenticationRpcFailure(
                Status.Code.UNIMPLEMENTED))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasNoCause();
    for (Status.Code code :
        new Status.Code[] {Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED}) {
      assertThat(AccountControlUiAuthenticationClient.authenticationRpcFailure(code))
          .isExactlyInstanceOf(
              AccountControlUiAuthenticationClient.AuthenticationUnavailableException.class)
          .hasNoCause();
    }
  }
}
