package net.firedevops.firemud.common.authoring;

import java.util.Objects;

/** Historical custody readback is not permission to dispatch; require a separate current grant. */
public record DevOperatorCustody(DevOperatorGrant grant, Outcome outcome, String receiptDigest) {
  public enum Outcome {
    HELD,
    COMMITTED,
    NOT_APPLIED
  }

  public DevOperatorCustody {
    Objects.requireNonNull(grant);
    Objects.requireNonNull(outcome);
    if (outcome == Outcome.HELD) {
      if (receiptDigest != null)
        throw new IllegalArgumentException("Held operation has no terminal receipt");
    } else {
      DevOperatorAction.requireDigest(receiptDigest);
    }
  }
}
