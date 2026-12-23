package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;

/** Structured actual GDS owner result, not proof of an authenticated transport by itself. */
public record DevInitialDraftCreationReceipt(
    DevInitialDraftCreationRequest request,
    TargetProof target,
    UUID genesisReceiptId,
    String reviewedBaseDigest,
    String originalGrantDigest,
    AuthoredWorldSourceEvidence source,
    UUID worldIntakeRequestId) {
  public DevInitialDraftCreationReceipt(
      DevInitialDraftCreationRequest request,
      TargetProof target,
      UUID genesisReceiptId,
      String reviewedBaseDigest,
      String originalGrantDigest) {
    this(request, target, genesisReceiptId, reviewedBaseDigest, originalGrantDigest, null, null);
  }

  public int schemaVersion() {
    return request.schemaVersion();
  }

  public DevInitialDraftCreationReceipt {
    Objects.requireNonNull(request);
    Objects.requireNonNull(target);
    DraftAuthorizationFenceBinding.requireUuid(genesisReceiptId);
    var tenant = request.tenantReceipt();
    if (!target.canonicalTenantId().equals(tenant.canonicalTenantId())
        || target.sourceGameRowId() != tenant.sourceGameRowId()
        || !target.sourceGameTenantKey().equals(tenant.sourceGameTenantKey())
        || !target.gameDesignVersionTenantKey().equals(tenant.sourceGameTenantKey())
        || !target.sourceProvenanceKind().equals(tenant.provenanceKind())
        || !GameTenantCreationDigest.isDigest(reviewedBaseDigest)
        || !GameTenantCreationDigest.isDigest(originalGrantDigest)) {
      throw new IllegalArgumentException("Initial Draft receipt differs from exact source tenant");
    }
    if (request.schemaVersion() == 1) {
      if (source != null || worldIntakeRequestId != null) {
        throw new IllegalArgumentException("Historical Draft cannot adopt source registration");
      }
    } else {
      Objects.requireNonNull(source);
      DraftAuthorizationFenceBinding.requireUuid(worldIntakeRequestId);
      if (!source.targetNamespace().equals(request.tenantOriginal().targetNamespace())
          || !source.registrationRequestId().equals(request.registrationRequestId())
          || !source.canonicalTenantId().equals(target.canonicalTenantId())
          || !source.tenantSlug().equals(request.tenantSlug())
          || !source.worldSlug().equals(request.worldSlug())
          || !source.worldDisplayName().equals(request.worldDisplayName())
          || source.sourceGameRowId() != target.sourceGameRowId()
          || !source.sourceGameTenantKey().equals(target.sourceGameTenantKey())
          || !source.provenanceKind().equals(target.sourceProvenanceKind())
          || worldIntakeRequestId.equals(source.operationId())
          || worldIntakeRequestId.equals(source.registrationRequestId())) {
        throw new IllegalArgumentException("Source receipt differs from exact original Draft");
      }
    }
  }

  public byte[] canonicalBytes() {
    var out = new ByteArrayOutputStream();
    DraftAuthorizationFenceBinding.frame(
        out, "dev-initial-draft-creation-receipt/v" + schemaVersion());
    DraftAuthorizationFenceBinding.frame(out, request.canonicalBytes());
    for (String value :
        new String[] {
          target.canonicalTenantId().toString(),
          target.canonicalVersionId().toString(),
          Long.toString(target.gameDesignVersionRowId()),
          target.gameDesignVersionTenantKey(),
          Long.toString(target.sourceGameRowId()),
          target.sourceGameTenantKey(),
          target.sourceProvenanceKind(),
          genesisReceiptId.toString(),
          reviewedBaseDigest,
          originalGrantDigest
        }) {
      DraftAuthorizationFenceBinding.frame(out, value);
    }
    if (schemaVersion() == 2) {
      for (String value :
          new String[] {
            Integer.toString(source.schemaVersion()),
            source.targetNamespace(),
            source.registrationRequestId().toString(),
            source.operationId().toString(),
            source.requestDigest(),
            source.canonicalTenantId().toString(),
            source.tenantSlug(),
            source.worldSlug(),
            source.worldDisplayName(),
            Long.toString(source.sourceGameRowId()),
            source.sourceGameTenantKey(),
            source.provenanceKind(),
            source.evidenceDigest(),
            worldIntakeRequestId.toString()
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
