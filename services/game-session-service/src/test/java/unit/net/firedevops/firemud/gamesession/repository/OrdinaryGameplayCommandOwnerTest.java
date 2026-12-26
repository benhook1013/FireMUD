package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner.VerifiedAdmission;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayCommandOwner.MoveOutcome;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OrdinaryGameplayCommandOwnerTest {
  private final UUID transition = UUID.randomUUID();
  private final VerifiedAdmission admission = mock(VerifiedAdmission.class);
  private final GameplayCommandRepository commands = mock(GameplayCommandRepository.class);

  @BeforeEach
  void admitted() {
    when(admission.originalTransitionId()).thenReturn(transition);
    when(admission.finalSessionSha256()).thenReturn("a".repeat(64));
    when(admission.regionId()).thenReturn(UUID.randomUUID());
    when(commands.withStatementTimeout(anyInt())).thenReturn(commands);
  }

  @Test
  void anUnreadableOutcomeOfARetainedMoveIsPendingAndLaterReadsStillCount() {
    var retained = new GameplayCommand();
    retained.setId(7L);
    when(commands.save(any())).thenReturn(retained);
    var applied = new GameplayCommand();
    applied.setCompletedAt(Clock.systemUTC().instant());
    applied.setExecutionOutcome("APPLIED");
    when(commands.findCanonicalMove(anyLong(), any(), any()))
        .thenThrow(new DataAccessException("unavailable"))
        .thenThrow(new DataAccessException("unavailable"))
        .thenReturn(Optional.of(applied));

    assertThat(move(Duration.ZERO)).isEqualTo(MoveOutcome.PENDING);
    assertThat(move(Duration.ofSeconds(10))).isEqualTo(MoveOutcome.APPLIED);
  }

  @Test
  void anUnansweredSaveIsPendingOnlyWhenTheMoveWasRetained() {
    var unanswered = new DataAccessException("unavailable");
    when(commands.save(any())).thenThrow(unanswered);

    when(commands.hasUnsettledCanonicalMove(transition)).thenReturn(false, true);
    assertThat(move(Duration.ZERO)).isEqualTo(MoveOutcome.PENDING);

    when(commands.hasUnsettledCanonicalMove(transition)).thenReturn(false);
    assertThatThrownBy(() -> move(Duration.ZERO)).isSameAs(unanswered);
  }

  private MoveOutcome move(Duration wait) {
    return new OrdinaryGameplayCommandOwner(
            commands, region -> true, null, target -> Map.of(), wait, Clock.systemUTC())
        .move(
            admission,
            mock(CanonicalPlayableTarget.class),
            new TextCommand(TextCommandType.MOVE, List.of("NORTH"), "MOVE NORTH"),
            () -> true);
  }
}
