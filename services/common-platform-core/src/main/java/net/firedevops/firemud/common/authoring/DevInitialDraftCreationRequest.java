package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;

/** Original immutable initial-Draft inputs, not Account permission or a new Version identity. */
public record DevInitialDraftCreationRequest(
    UUID operatorOperationId,
    UUID targetOperationId,
    Binding tenantOriginal,
    FreshTenantCreationEvidence tenantReceipt,
    String accountTenantCreationReceiptDigest,
    String notes,
    UUID registrationRequestId,
    String tenantSlug,
    String worldSlug,
    String worldDisplayName) {
  /** Historical v1 only: never authorize a new source registration. */
  public DevInitialDraftCreationRequest(
      UUID operatorOperationId,
      UUID targetOperationId,
      Binding tenantOriginal,
      FreshTenantCreationEvidence tenantReceipt,
      String accountTenantCreationReceiptDigest,
      String notes) {
    this(
        operatorOperationId,
        targetOperationId,
        tenantOriginal,
        tenantReceipt,
        accountTenantCreationReceiptDigest,
        notes,
        null,
        null,
        null,
        null);
  }

  public int schemaVersion() {
    return registrationRequestId == null ? 1 : 2;
  }

  public DevInitialDraftCreationRequest {
    DraftAuthorizationFenceBinding.requireUuid(operatorOperationId);
    DraftAuthorizationFenceBinding.requireUuid(targetOperationId);
    Objects.requireNonNull(tenantOriginal);
    Objects.requireNonNull(tenantReceipt);
    if (operatorOperationId.equals(targetOperationId)
        || !"playable-dev".equals(tenantOriginal.targetNamespace())
        || !tenantOriginal.targetNamespace().equals(tenantReceipt.targetNamespace())
        || !tenantOriginal.creationRequestId().equals(tenantReceipt.creationRequestId())
        || !tenantOriginal.creationRequestDigest().equals(tenantReceipt.requestDigest())
        || !GameTenantCreationDigest.isDigest(accountTenantCreationReceiptDigest)) {
      throw new IllegalArgumentException("Exact genuine initial dev tenant creation required");
    }
    requireDraftNotes(notes);
    if (registrationRequestId == null) {
      if (tenantSlug != null || worldSlug != null || worldDisplayName != null) {
        throw new IllegalArgumentException("Partial source registration");
      }
    } else {
      if (!"NEW_GAME_ROW".equals(tenantReceipt.provenanceKind())
          || registrationRequestId.equals(operatorOperationId)
          || registrationRequestId.equals(targetOperationId)
          || registrationRequestId.equals(tenantOriginal.creationRequestId())
          || registrationRequestId.equals(tenantOriginal.accountAuthorizationOperationId())
          || registrationRequestId.equals(tenantReceipt.operationId())) {
        throw new IllegalArgumentException("Exact new-game source registration required");
      }
      requireSourceRegistrationInputs(
          tenantOriginal.targetNamespace(),
          registrationRequestId,
          tenantReceipt.canonicalTenantId(),
          tenantSlug,
          worldSlug,
          worldDisplayName);
    }
  }

  /** Validate exactly the notes that can be emitted in the canonical Draft request. */
  public static void requireDraftNotes(String notes) {
    DraftAuthorizationFenceBinding.text(notes);
    if (notes.codePointCount(0, notes.length()) > 255) {
      throw new IllegalArgumentException("Initial Draft notes exceed owner bounds");
    }
    GameTenantCreationDigest.utf8ByteLength(notes);
  }

  /** Validate source fields under both source-digest and canonical Draft framing rules. */
  public static void requireSourceRegistrationInputs(
      String namespace,
      UUID registrationRequestId,
      UUID canonicalTenantId,
      String tenantSlug,
      String worldSlug,
      String worldDisplayName) {
    if (!RealmEntryPolicy.isCanonicalSlug(worldSlug)) {
      throw new IllegalArgumentException("Exact new-game source registration required");
    }
    DraftAuthorizationFenceBinding.text(tenantSlug);
    DraftAuthorizationFenceBinding.text(worldSlug);
    DraftAuthorizationFenceBinding.text(worldDisplayName);
    AuthoredWorldSourceDigest.requestDigest(
        namespace,
        registrationRequestId,
        canonicalTenantId,
        tenantSlug,
        worldSlug,
        worldDisplayName);
  }

  public DevOperatorAction action() {
    return new DevOperatorAction(
        DevOperatorAction.Kind.CREATE_DRAFT,
        operatorOperationId,
        targetOperationId,
        tenantOriginal.accountAuthorizationOperationId(),
        tenantReceipt.canonicalTenantId(),
        tenantOriginal.initiatingAccountId(),
        null,
        null,
        accountTenantCreationReceiptDigest,
        digest(),
        schemaVersion());
  }

  public byte[] canonicalBytes() {
    var out = new ByteArrayOutputStream();
    for (String value :
        new String[] {
          "dev-initial-draft-creation-request/v" + schemaVersion(),
          operatorOperationId.toString(),
          targetOperationId.toString(),
          tenantOriginal.targetNamespace(),
          tenantOriginal.creationRequestId().toString(),
          tenantOriginal.accountAuthorizationOperationId().toString(),
          tenantOriginal.initiatingAccountId().toString(),
          tenantOriginal.creationRequestDigest(),
          tenantOriginal.accountAuthorizationDigest(),
          Integer.toString(tenantReceipt.schemaVersion()),
          tenantReceipt.targetNamespace(),
          tenantReceipt.creationRequestId().toString(),
          tenantReceipt.operationId().toString(),
          tenantReceipt.requestDigest(),
          tenantReceipt.canonicalTenantId().toString(),
          Long.toString(tenantReceipt.sourceGameRowId()),
          tenantReceipt.sourceGameTenantKey(),
          tenantReceipt.provenanceKind(),
          tenantReceipt.evidenceDigest(),
          accountTenantCreationReceiptDigest,
          notes
        }) {
      DraftAuthorizationFenceBinding.frame(out, value);
    }
    if (schemaVersion() == 2) {
      for (String value :
          new String[] {
            registrationRequestId.toString(), tenantSlug, worldSlug, worldDisplayName
          }) {
        DraftAuthorizationFenceBinding.frame(out, value);
      }
    }
    return out.toByteArray();
  }

  public String digest() {
    return DraftAuthorizationFenceBinding.digest(canonicalBytes());
  }
}
