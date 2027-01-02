package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;

/**
 * Immutable inputs for the first Draft or a successor to a published Version, not Account
 * permission or a new Version identity.
 */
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
    String worldDisplayName,
    UUID predecessorVersionId) {
  static final String SUCCESSOR_DOMAIN = "dev-revised-draft-creation-request/v1";
  static final String CANONICAL_DOMAIN = "dev-initial-draft-creation-request/v2";

  public DevInitialDraftCreationRequest(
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
    this(
        operatorOperationId,
        targetOperationId,
        tenantOriginal,
        tenantReceipt,
        accountTenantCreationReceiptDigest,
        notes,
        registrationRequestId,
        tenantSlug,
        worldSlug,
        worldDisplayName,
        null);
  }

  public DevInitialDraftCreationRequest {
    if (predecessorVersionId != null) {
      DraftAuthorizationFenceBinding.requireUuid(predecessorVersionId);
      if (predecessorVersionId.equals(operatorOperationId)
          || predecessorVersionId.equals(targetOperationId)) {
        throw new IllegalArgumentException("Distinct successor operation required");
      }
    }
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
    requireSourceGameTenantKey(tenantReceipt.sourceGameTenantKey());
    requireDraftNotes(notes);
    DraftAuthorizationFenceBinding.requireUuid(registrationRequestId);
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

  /** Validate the source key carried into the canonical initial Draft target proof. */
  public static void requireSourceGameTenantKey(String sourceGameTenantKey) {
    DraftAuthorizationFenceBinding.text(sourceGameTenantKey);
    if (!sourceGameTenantKey.equals(sourceGameTenantKey.trim())
        || GameTenantCreationDigest.utf8ByteLength(sourceGameTenantKey) > 36) {
      throw new IllegalArgumentException("Initial Draft source tenant key exceeds owner bounds");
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
        predecessorVersionId,
        accountTenantCreationReceiptDigest,
        digest());
  }

  public byte[] canonicalBytes() {
    var out = new ByteArrayOutputStream();
    for (String value :
        new String[] {
          predecessorVersionId == null ? CANONICAL_DOMAIN : SUCCESSOR_DOMAIN,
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
          notes,
          registrationRequestId.toString(),
          tenantSlug,
          worldSlug,
          worldDisplayName
        }) {
      DraftAuthorizationFenceBinding.frame(out, value);
    }
    if (predecessorVersionId != null) {
      DraftAuthorizationFenceBinding.frame(out, predecessorVersionId.toString());
    }
    return out.toByteArray();
  }

  public String digest() {
    return DraftAuthorizationFenceBinding.digest(canonicalBytes());
  }
}
