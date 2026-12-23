package net.firedevops.firemud.common.authoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import org.junit.jupiter.api.Test;

class DevInitialDraftCreationV2Test {
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @Test
  void exactV2SourceAndHistoricalV1RoundTripWithoutAdoption() {
    UUID tenant = UUID.randomUUID(), request = UUID.randomUUID(), op = UUID.randomUUID();
    var original =
        new Binding("playable-dev", request, UUID.randomUUID(), UUID.randomUUID(), DIGEST, DIGEST);
    var birth =
        new FreshTenantCreationEvidence(
            1,
            "playable-dev",
            request,
            op,
            DIGEST,
            tenant,
            1L,
            "dev-tenant",
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "playable-dev", request, op, DIGEST, tenant, 1L, "dev-tenant", "NEW_GAME_ROW"));
    UUID operator = UUID.randomUUID(), target = UUID.randomUUID(), registration = UUID.randomUUID();
    var v1 = new DevInitialDraftCreationRequest(operator, target, original, birth, DIGEST, "Draft");
    var v2 =
        new DevInitialDraftCreationRequest(
            operator,
            target,
            original,
            birth,
            DIGEST,
            "Draft",
            registration,
            "tenant",
            "two-room",
            "Two Room");
    var changed =
        new DevInitialDraftCreationRequest(
            operator,
            target,
            original,
            birth,
            DIGEST,
            "Draft",
            registration,
            "tenant",
            "two-room",
            "Different Name");
    assertThat(v1.schemaVersion()).isEqualTo(1);
    assertThat(v2.schemaVersion()).isEqualTo(2);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationRequest(
                operator,
                target,
                original,
                birth,
                DIGEST,
                "Draft",
                registration,
                "tenant",
                "w".repeat(65),
                "Two Room"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(v2.digest()).isNotEqualTo(v1.digest()).isNotEqualTo(changed.digest());
    assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(v1.canonicalBytes())).isEqualTo(v1);
    assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(v2.canonicalBytes())).isEqualTo(v2);
    assertThat(DevOperatorCustodyGrpcCodec.decodeAction(v1.action().canonicalBytes()))
        .isEqualTo(v1.action());
    assertThat(DevOperatorCustodyGrpcCodec.decodeAction(v2.action().canonicalBytes()))
        .isEqualTo(v2.action());
    var version =
        new TargetProof(
            tenant, UUID.randomUUID(), 2L, "dev-tenant", 1L, "dev-tenant", "NEW_GAME_ROW");
    UUID sourceOp = UUID.randomUUID(), intake = UUID.randomUUID(), genesis = UUID.randomUUID();
    String sourceRequest =
        AuthoredWorldSourceDigest.requestDigest(
            "playable-dev", registration, tenant, "tenant", "two-room", "Two Room");
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            "playable-dev",
            registration,
            sourceOp,
            sourceRequest,
            tenant,
            "tenant",
            "two-room",
            "Two Room",
            1L,
            "dev-tenant",
            "NEW_GAME_ROW",
            AuthoredWorldSourceDigest.evidenceDigest(
                "playable-dev",
                registration,
                sourceOp,
                sourceRequest,
                tenant,
                "tenant",
                "two-room",
                "Two Room",
                1L,
                "dev-tenant",
                "NEW_GAME_ROW"));
    var receipt =
        new DevInitialDraftCreationReceipt(v2, version, genesis, DIGEST, DIGEST, source, intake);
    assertThat(DevInitialDraftCreationGrpcCodec.decodeReceipt(receipt.canonicalBytes()))
        .isEqualTo(receipt);
    var old = new DevInitialDraftCreationReceipt(v1, version, genesis, DIGEST, DIGEST);
    assertThat(DevInitialDraftCreationGrpcCodec.decodeReceipt(old.canonicalBytes())).isEqualTo(old);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationReceipt(
                v1, version, genesis, DIGEST, DIGEST, source, intake))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new DevInitialDraftCreationReceipt(
                changed, version, genesis, DIGEST, DIGEST, source, intake))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
