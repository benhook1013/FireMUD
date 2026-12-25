package net.firedevops.firemud.common.testing;

import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;

/** One internally consistent playable-dev initial Draft receipt. It proves no owner operation. */
public final class DevInitialDraftReceiptFixture {
  private static final String NAMESPACE = "playable-dev";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final String TENANT_KEY = "dev-tenant";
  private static final String PROVENANCE = "NEW_GAME_ROW";

  private DevInitialDraftReceiptFixture() {}

  public static DevInitialDraftCreationReceipt create() {
    UUID request = UUID.randomUUID();
    UUID birthOperation = UUID.randomUUID();
    UUID tenant = UUID.randomUUID();
    var birth =
        new FreshTenantCreationEvidence(
            1,
            NAMESPACE,
            request,
            birthOperation,
            DIGEST,
            tenant,
            1L,
            TENANT_KEY,
            PROVENANCE,
            GameTenantCreationDigest.evidenceDigest(
                NAMESPACE, request, birthOperation, DIGEST, tenant, 1L, TENANT_KEY, PROVENANCE));
    UUID registration = UUID.randomUUID();
    var original =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            new Binding(NAMESPACE, request, UUID.randomUUID(), UUID.randomUUID(), DIGEST, DIGEST),
            birth,
            DIGEST,
            "Draft",
            registration,
            "tenant",
            "two-room",
            "Two Room");
    UUID sourceOperation = UUID.randomUUID();
    String sourceRequest =
        AuthoredWorldSourceDigest.requestDigest(
            NAMESPACE, registration, tenant, "tenant", "two-room", "Two Room");
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            NAMESPACE,
            registration,
            sourceOperation,
            sourceRequest,
            tenant,
            "tenant",
            "two-room",
            "Two Room",
            1L,
            TENANT_KEY,
            PROVENANCE,
            AuthoredWorldSourceDigest.evidenceDigest(
                NAMESPACE,
                registration,
                sourceOperation,
                sourceRequest,
                tenant,
                "tenant",
                "two-room",
                "Two Room",
                1L,
                TENANT_KEY,
                PROVENANCE));
    return new DevInitialDraftCreationReceipt(
        original,
        new TargetProof(tenant, UUID.randomUUID(), 2L, TENANT_KEY, 1L, TENANT_KEY, PROVENANCE),
        UUID.randomUUID(),
        DIGEST,
        DIGEST,
        source,
        UUID.randomUUID());
  }
}
