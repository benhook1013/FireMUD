package net.firedevops.firemud.common.authoring;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;

/** Retained Game Design result of one initial Draft request: created, or refused for good. */
public sealed interface DevInitialDraftOutcome {
  DevInitialDraftCreationRequest request();

  String originalGrantDigest();

  DevOperatorCustody.Outcome outcome();

  byte[] canonicalBytes();

  default String digest() {
    return DraftAuthorizationFenceBinding.digest(canonicalBytes());
  }

  record Created(DevInitialDraftCreationReceipt receipt) implements DevInitialDraftOutcome {
    public Created {
      Objects.requireNonNull(receipt);
    }

    @Override
    public DevInitialDraftCreationRequest request() {
      return receipt.request();
    }

    @Override
    public String originalGrantDigest() {
      return receipt.originalGrantDigest();
    }

    @Override
    public DevOperatorCustody.Outcome outcome() {
      return DevOperatorCustody.Outcome.COMMITTED;
    }

    @Override
    public byte[] canonicalBytes() {
      return receipt.canonicalBytes();
    }
  }

  /** The original grant expired unused, and Game Design will never apply this request. */
  record Refused(
      DevInitialDraftCreationRequest request,
      String originalGrantDigest,
      long expiredGrantEpochMillis)
      implements DevInitialDraftOutcome {
    static final String CANONICAL_DOMAIN = "dev-initial-draft-refusal/v1";

    public Refused {
      Objects.requireNonNull(request);
      if (!GameTenantCreationDigest.isDigest(originalGrantDigest) || expiredGrantEpochMillis <= 0) {
        throw new IllegalArgumentException("Exact expired initial Draft grant required");
      }
    }

    @Override
    public DevOperatorCustody.Outcome outcome() {
      return DevOperatorCustody.Outcome.NOT_APPLIED;
    }

    @Override
    public byte[] canonicalBytes() {
      var out = new ByteArrayOutputStream();
      DraftAuthorizationFenceBinding.frame(out, CANONICAL_DOMAIN);
      DraftAuthorizationFenceBinding.frame(out, request.canonicalBytes());
      DraftAuthorizationFenceBinding.frame(out, originalGrantDigest);
      DraftAuthorizationFenceBinding.frame(out, Long.toString(expiredGrantEpochMillis));
      return out.toByteArray();
    }
  }
}
