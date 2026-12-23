package net.firedevops.firemud.common.authoring;

import java.util.Objects;

/**
 * Data returned by the exact target owner; callers still require authenticated independent
 * readback.
 */
public record DevOperatorTerminal(
    DevOperatorAction action, DevOperatorCustody.Outcome outcome, byte[] receiptBytes) {
  public DevOperatorTerminal {
    Objects.requireNonNull(action);
    Objects.requireNonNull(outcome);
    if (outcome == DevOperatorCustody.Outcome.HELD
        || receiptBytes == null
        || receiptBytes.length == 0
        || receiptBytes.length > 128 * 1024) {
      throw new IllegalArgumentException("Exact terminal owner receipt required");
    }
    receiptBytes = receiptBytes.clone();
  }

  @Override
  public byte[] receiptBytes() {
    return receiptBytes.clone();
  }

  public String receiptDigest() {
    return DevOperatorAction.sha256(receiptBytes);
  }
}
