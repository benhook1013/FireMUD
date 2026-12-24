package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrdinaryFirstWalkLaunchRequestTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void canonicalBytesRoundTripAndDeriveOneStartSessionIdentity() {
    var request = request("first-walk", DIGEST, new UUID(0, 9));
    var decoded = OrdinaryFirstWalkLaunchRequest.decode(request.canonicalBytes());

    assertThat(decoded).isEqualTo(request);
    assertThat(decoded.digest()).isEqualTo(request.digest());
    assertThat(request.controlPlaneRequestId())
        .isEqualTo("first-walk-launch-" + request.operatorOperationId());
    var action = request.startSessionAction();
    assertThat(action.scope().targetNamespace()).isEqualTo("playable-dev");
    assertThat(action.scope().tenantId()).isEqualTo(request.canonicalTenantId());
    assertThat(action.target().ownerAccountId()).isEqualTo(request.creatorAccountId());
    assertThat(action.auditReason()).endsWith(request.digest());
  }

  @Test
  void operatorActionNamesOneLaunchAndCannotCarryAnotherShape() {
    var request = request("first-walk", DIGEST, new UUID(0, 9));
    var action = request.operatorAction(new UUID(0, 11), DIGEST);

    assertThat(action.kind()).isEqualTo(DevOperatorAction.Kind.LAUNCH_FIRST_WALK);
    assertThat(action.kind().targetService()).isEqualTo("game-session-service");
    assertThat(action.targetVersionId()).isEqualTo(request.canonicalVersionId());
    assertThat(action.requestDigest()).isEqualTo(request.digest());
    assertThat(request.operatorAction(new UUID(0, 11), DIGEST)).isEqualTo(action);
    for (UUID[] shape :
        new UUID[][] {{action.actorAccountId(), action.targetVersionId()}, {null, null}}) {
      assertThatThrownBy(() ->
              new DevOperatorAction(
                  action.kind(),
                  action.operatorOperationId(),
                  action.targetOperationId(),
                  action.tenantCreationOperationId(),
                  action.tenantId(),
                  action.actorAccountId(),
                  shape[0],
                  shape[1],
                  DIGEST,
                  action.requestDigest()))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void refusesNonCanonicalTruncatedTrailingAndForeignNamespaceBytes() {
    byte[] exact = request("first-walk", DIGEST, new UUID(0, 9)).canonicalBytes();
    byte[] foreign =
        new String(exact, StandardCharsets.ISO_8859_1)
            .replace("playable-dev", "playable-prd")
            .getBytes(StandardCharsets.ISO_8859_1);
    byte[] oversized = Arrays.copyOf(exact, OrdinaryFirstWalkLaunchRequest.MAX_CANONICAL_BYTES + 1);
    for (byte[] changed :
        new byte[][] {
          null,
          new byte[0],
          Arrays.copyOf(exact, exact.length - 1),
          Arrays.copyOf(exact, exact.length + 4),
          foreign,
          oversized
        }) {
      assertThatThrownBy(() -> OrdinaryFirstWalkLaunchRequest.decode(changed))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void refusesMissingOrInexactSelectors() {
    assertThatThrownBy(() -> request("Not A Slug", DIGEST, new UUID(0, 9)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> request("first-walk", "a".repeat(64), new UUID(0, 9)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> request("first-walk", DIGEST, new UUID(0, 0)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> request("first-walk", DIGEST, new UUID(0, 1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static OrdinaryFirstWalkLaunchRequest request(
      String realm, String releaseDigest, UUID sourceOperation) {
    return new OrdinaryFirstWalkLaunchRequest(
        new UUID(0, 1),
        new UUID(0, 2),
        new UUID(0, 3),
        new UUID(0, 4),
        7L,
        sourceOperation,
        new UUID(0, 6),
        new UUID(0, 7),
        DIGEST,
        "two-rooms",
        realm,
        "publish-workflow:1",
        releaseDigest);
  }
}
