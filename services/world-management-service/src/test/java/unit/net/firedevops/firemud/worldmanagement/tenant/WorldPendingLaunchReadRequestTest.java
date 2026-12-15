package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import java.time.Instant;
import java.util.UUID;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.OriginalOperation;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundle;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundleFixture;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundleFixture.Values;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.operator.StartSessionPreAuthorizationReservationTuple;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;
import org.junit.jupiter.api.Test;

class WorldPendingLaunchReadRequestTest {
  private static final UUID TENANT = uuid("11111111-1111-4111-8111-111111111111");

  @Test
  void appendsExactOriginalOperationWithoutChangingBaseSelector() throws Exception {
    var tuple = originalTuple();
    var original =
        new OriginalOperation(
            tuple.canonicalBytes(),
            uuid("14141414-1414-4414-8414-141414141414"),
            uuid("12121212-1212-4121-8121-121212121212"),
            37L);
    var instance = uuid("23232323-2323-4323-8323-232323232323");
    String descriptor = "fixture-launch";
    String releaseDigest = "sha256:" + "c".repeat(64);
    var base =
        GetLaunchDescriptorRequest.newBuilder()
            .setRequestId("12345678-1234-4234-8234-123456789abc")
            .setCanonicalTenantId(TENANT.toString())
            .setWorldSlug("fixture-world")
            .setControlPlaneRequestId(tuple.controlPlaneRequestId())
            .setExpectedRequestDigest("sha256:" + "d".repeat(64))
            .setExpectedResultDigest("sha256:" + "e".repeat(64))
            .build();

    var mapped =
        WorldPendingLaunchReadRequest.bind(base, instance, descriptor, releaseDigest, original);
    var decoded = GetLaunchDescriptorRequest.parseFrom(mapped.toByteArray());
    assertThat(decoded.toBuilder().clearWorldPendingOperation().build()).isEqualTo(base);
    assertThat(decoded.hasWorldPendingOperation()).isTrue();
    var scope = decoded.getWorldPendingOperation();
    assertThat(scope.getGameInstanceUuid()).isEqualTo(instance.toString());
    assertThat(scope.getLaunchDescriptorId()).isEqualTo(descriptor);
    assertThat(scope.getReleaseAttestationEvidenceDigest()).isEqualTo(releaseDigest);
    assertThat(scope.getPostAuthorizationExecutionTuple())
        .isEqualTo(ByteString.copyFrom(original.originalPostAuthorizationTuple()));
    assertThat(scope.getOwnerMutationId()).isEqualTo(original.ownerMutationId().toString());
    assertThat(scope.getOwnerAttemptId()).isEqualTo(original.ownerAttemptId().toString());
    assertThat(scope.getOwnerFence()).isEqualTo(original.ownerFence());
  }

  private static StartSessionPostAuthorizationExecutionTuple originalTuple() {
    var preTuple =
        StartSessionPreAuthorizationReservationTuple.createHuman(
            "pending-launch-mapper-test",
            uuid("a4f5f4eb-8243-4d42-903a-33495456a622"),
            new StartSessionOperatorAction(
                StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_ID,
                StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_VERSION,
                new StartSessionOperatorAction.Scope(TENANT, "test"),
                new StartSessionOperatorAction.Target(
                    91L, uuid("36aa9ce5-0ebc-4c14-9f6b-d160edc6059a")),
                StartSessionOperatorAction.ExpectedVersion.ABSENT,
                new StartSessionOperatorAction.Mutation(
                    StartSessionOperatorAction.ClientIp.absent()),
                "synthetic pending launch mapper test"));
    byte[] bundle =
        StartSessionAuthorityEvidenceBundleFixture.canonicalBytes(
            preTuple,
            new Values(
                uuid("f5d044bd-7e5f-4e2d-9859-9025cbdcc60f"),
                "sha256:" + "a".repeat(64),
                "17",
                "CURRENT",
                Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2020-01-02T00:00:00Z"),
                1L,
                2L,
                3L,
                4L,
                5L,
                23L,
                uuid("a681bba7-c215-4cf1-a35b-14348912cbdc"),
                "2",
                "3"));
    return StartSessionPostAuthorizationExecutionTuple.createHuman(
        preTuple,
        "spiffe://firemud/ns/test/sa/logging-admin-service",
        "arfp/v1/test-key/" + "b".repeat(64),
        uuid("7c005b65-fcb1-4ac9-a714-f3d0f449edcf"),
        19L,
        bundle,
        new StartSessionAuthorityEvidenceBundle.BundleReference(
            StartSessionAuthorityEvidenceBundle.BUNDLE_VERSION,
            "17",
            "23",
            "18446744073709551615"));
  }

  private static UUID uuid(String value) {
    return UUID.fromString(value);
  }
}
