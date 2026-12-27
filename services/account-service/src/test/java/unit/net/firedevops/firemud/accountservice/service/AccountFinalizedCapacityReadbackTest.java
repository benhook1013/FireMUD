package net.firedevops.firemud.accountservice.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecutionReadGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import org.junit.jupiter.api.Test;

class AccountFinalizedCapacityReadbackTest {
  @Test
  void bothRetainedFinalCarriersRejectAContradictoryTerminalReceipt() {
    var request = CapacityAdmissionTestFixture.playerRequest();
    var reservation =
        new TenantCapacityAdmission.Result(
            request.identity(),
            request.admissionAttemptId(),
            request.capacityRearmFence(),
            request.mutationDigest(),
            UUID.fromString("b3333333-3333-4333-8333-333333333333"),
            1,
            CapacityAdmissionTestFixture.NOW.plusSeconds(15),
            TenantCapacityAdmission.State.RESERVED,
            request.evidence().snapshotIdentity(),
            request.evidence().evaluationIdentity());
    var execution =
        new OriginalNewCapacityExecution(
            request,
            reservation,
            request.identity().admissionId(),
            "sha256:" + "a".repeat(64),
            "original-owner",
            7L);
    String finalHash = "b".repeat(64);
    String physical = "sha256:" + finalHash;
    String receiptDigest = "sha256:" + "c".repeat(64);
    String owner =
        TenantCapacityAdmission.expectedWorkload(
            request.targetNamespace(), request.context().owner());
    byte[] readback =
        concat(
            execution.terminalEvidence("COMMITTED", physical, receiptDigest),
            frames(ascii("replacement-owner"), ascii("8")));
    byte[] current =
        frames(
            ascii("account-capacity-owner-readback/v1"),
            CapacityAdmissionDigest.preimage(request),
            ascii(reservation.reservationId().toString()),
            ascii("1"),
            ascii(owner),
            ascii("COMMITTED"),
            ascii(UUID.nameUUIDFromBytes(readback).toString()),
            ascii("8"),
            ascii(physical),
            readback);
    long admissionAt = CapacityAdmissionTestFixture.NOW.toEpochMilli();
    var historical =
        new OriginalNewCapacityExecutionReadGrpcCodec.HistoricalFinalReadback(
            execution,
            UUID.fromString("d4444444-4444-4444-8444-444444444444"),
            finalHash,
            admissionAt,
            admissionAt + 60_000,
            "3",
            "sha256:" + "c".repeat(64),
            "sha256:" + "d".repeat(64));
    byte[] history =
        frames(
            ascii("account-capacity-historical-final/v1"),
            ascii(owner),
            OriginalNewCapacityExecutionReadGrpcCodec.toHistoricalResponse(
                    new OriginalNewCapacityExecutionReadGrpcCodec.Selector(request, reservation),
                    historical)
                .toByteArray());
    UUID id = UUID.fromString("e5555555-5555-4555-8555-555555555555");
    UUID lease = UUID.fromString("f6666666-6666-4666-8666-666666666666");
    var valid =
        new FinalizedCapacityTerminalReceipt(
            id, execution, BigInteger.ONE, finalHash, lease, BigInteger.ONE, "e".repeat(64));
    var wrong =
        new FinalizedCapacityTerminalReceipt(
            id, execution, BigInteger.ONE, "d".repeat(64), lease, BigInteger.ONE, "e".repeat(64));
    for (byte[] retained : new byte[][] {current, history}) {
      assertThat(AccountFinalizedCapacityReadback.matches(valid, retained)).isTrue();
      assertThat(AccountFinalizedCapacityReadback.matches(wrong, retained)).isFalse();
      assertThat(AccountFinalizedCapacityReadback.matches(valid, concat(retained, ascii("junk"))))
          .isFalse();
    }
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  private static byte[] frames(byte[]... fields) {
    var out = new ByteArrayOutputStream();
    for (byte[] field : fields) {
      out.writeBytes(ascii(Integer.toString(field.length)));
      out.write(':');
      out.writeBytes(field);
    }
    return out.toByteArray();
  }

  private static byte[] concat(byte[] left, byte[] right) {
    var out = new ByteArrayOutputStream();
    out.writeBytes(left);
    out.writeBytes(right);
    return out.toByteArray();
  }
}
