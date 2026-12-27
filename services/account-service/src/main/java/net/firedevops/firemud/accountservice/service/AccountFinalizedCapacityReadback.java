package net.firedevops.firemud.accountservice.service;

import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecutionReadGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.gamesession.v1.ReadHistoricalOriginalNewCapacityFinalResponse;

/**
 * Checks the FINAL session and execution in the evidence saved by
 * AccountTenantCapacityRecoveryWorker.
 */
final class AccountFinalizedCapacityReadback {
  private AccountFinalizedCapacityReadback() {}

  static boolean matches(FinalizedCapacityTerminalReceipt receipt, byte[] retained) {
    if (retained == null || retained.length > 1024 * 1024) return false;
    var execution = receipt.execution();
    var request = execution.request();
    String owner =
        TenantCapacityAdmission.expectedWorkload(
            request.targetNamespace(), request.context().owner());
    try {
      var frames = new Frames(retained);
      String schema = frames.text();
      if ("account-capacity-historical-final/v1".equals(schema)) {
        if (!owner.equals(frames.text())) return false;
        var historical =
            OriginalNewCapacityExecutionReadGrpcCodec.fromHistoricalResponse(
                new OriginalNewCapacityExecutionReadGrpcCodec.Selector(
                    request, execution.reservation()),
                ReadHistoricalOriginalNewCapacityFinalResponse.parseFrom(frames.bytes()));
        return frames.done()
            && Arrays.equals(execution.canonicalBytes(), historical.execution().canonicalBytes())
            && receipt.finalSessionSha256().equals(historical.finalSessionSha256());
      }
      if (!"account-capacity-owner-readback/v1".equals(schema)
          || !Arrays.equals(CapacityAdmissionDigest.preimage(request), frames.bytes())
          || !execution.reservation().reservationId().toString().equals(frames.text())
          || !Long.toString(execution.reservation().reservationFence()).equals(frames.text())
          || !owner.equals(frames.text())
          || !"COMMITTED".equals(frames.text())) return false;
      String proofId = frames.text();
      String ownerFence = frames.text();
      String physical = "sha256:" + receipt.finalSessionSha256();
      if (!physical.equals(frames.text())) return false;
      byte[] readback = frames.bytes();
      if (!frames.done() || !UUID.nameUUIDFromBytes(readback).toString().equals(proofId))
        return false;
      var terminal = new Frames(readback);
      if (!"gs-original-new-capacity-result/v1".equals(terminal.text())
          || !execution.digest().equals(terminal.text())
          || !"COMMITTED".equals(terminal.text())
          || !physical.equals(terminal.text())) return false;
      String receiptDigest = terminal.text();
      int terminalEnd = terminal.offset;
      String currentOwner = terminal.text();
      String currentFence = terminal.text();
      // The wire codec checks the canonical bytes and the selected or successor owner.
      var verified =
          new OriginalNewCapacityExecutionReadGrpcCodec.Readback(
              execution,
              "COMMITTED",
              physical,
              receiptDigest,
              Arrays.copyOf(readback, terminalEnd),
              currentOwner,
              Long.parseLong(currentFence));
      return terminal.done()
          && ownerFence.equals(currentFence)
          && ownerFence.equals(Long.toString(verified.currentOwnerFence()));
    } catch (IllegalArgumentException | InvalidProtocolBufferException invalid) {
      return false;
    }
  }

  /** The recovery owner writes decimal-length-prefixed bytes with no trailing data. */
  private static final class Frames {
    private final byte[] input;
    private int offset;

    private Frames(byte[] input) {
      this.input = input;
    }

    private byte[] bytes() {
      int size = 0;
      int start = offset;
      while (offset < input.length && input[offset] >= '0' && input[offset] <= '9') {
        if (offset - start == 7) throw new IllegalArgumentException("Invalid retained frame");
        size = size * 10 + input[offset++] - '0';
      }
      if (offset == start
          || (offset - start > 1 && input[start] == '0')
          || offset >= input.length
          || input[offset++] != ':'
          || size > input.length - offset)
        throw new IllegalArgumentException("Invalid retained frame");
      byte[] value = Arrays.copyOfRange(input, offset, offset + size);
      offset += size;
      return value;
    }

    private String text() {
      return new String(bytes(), StandardCharsets.US_ASCII);
    }

    private boolean done() {
      return offset == input.length;
    }
  }
}
