package net.firedevops.firemud.gamesession.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.LOOK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import io.grpc.Status;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksResponse;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class TypedLooksTest {
  private final RegionLookClient client = mock(RegionLookClient.class);
  private final TypedLooks reads = new TypedLooks(client);
  private final Deadline deadline = Deadline.after(10, TimeUnit.SECONDS);
  private final ResolveRegionLookResponse answer =
      ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(123).build();

  @Test
  void onlyOverlappingReadsWithTheSameEvidenceShareTheNextCall() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var other = LOOK.toBuilder().setPreferredLocale("mi").build();
    var newer =
        LOOK.toBuilder()
            .setFloor(
                LOOK.getFloor().toBuilder().setRegionEpoch(2 + LOOK.getFloor().getRegionEpoch()))
            .build();
    when(client.look(any(), any()))
        .thenAnswer(call -> {
          if (call.getArgument(0).equals(LOOK)) {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw Status.UNAVAILABLE.asRuntimeException();
          }
          return answer;
        });
    when(client.looks(any(), any()))
        .thenAnswer(call -> {
          ResolveRegionLooksRequest batch = call.getArgument(0);
          assertThat(batch.getLooksList()).containsExactly(other, LOOK);
          return ResolveRegionLooksResponse.newBuilder()
              .addAnswers(ResolveRegionLookResponse.getDefaultInstance())
              .addAnswers(answer)
              .build();
        });
    var first = reads.submit(LOOK, deadline);
    try {
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var cancelled = reads.submit(LOOK, deadline);
      var missing = reads.submit(other, deadline);
      var valid = reads.submit(LOOK, deadline);
      cancelled.cancel(false);
      var expired = reads.submit(LOOK, Deadline.after(-1, TimeUnit.SECONDS));
      assertThat(reads.look(newer, deadline)).isEqualTo(answer);
      assertThat(valid).isNotDone();
      release.countDown();
      assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(answer);
      assertThat(missing.get(5, TimeUnit.SECONDS))
          .isEqualTo(ResolveRegionLookResponse.getDefaultInstance());
      assertThat(valid.get(5, TimeUnit.SECONDS)).isEqualTo(answer);
      assertThat(expired).isCompletedExceptionally();
      verify(client, times(2)).look(any(), any());
      verify(client).looks(any(), any());
    } finally {
      release.countDown();
    }
  }

  @Test
  void checksTheCallersTransactionBeforeChangingThreads() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThatThrownBy(() -> reads.look(LOOK, deadline))
          .isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }
}
