package net.firedevops.firemud.gamelogic.region;

import static net.firedevops.firemud.common.command.RegionCommandExamples.NORTH;
import static net.firedevops.firemud.common.command.RegionCommandExamples.OTHER;
import static net.firedevops.firemud.common.command.RegionCommandExamples.TURN;
import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import org.junit.jupiter.api.Test;

class RegionalPlanningTest {
  private static final ConnectedActor ASH =
      ConnectedActor.newBuilder()
          .setCharacterId(NORTH.getPlayer().getCharacterId())
          .setRoomInstanceId(101)
          .setName("Ash")
          .build();
  private static final ConnectedActor BRYN =
      ASH.toBuilder()
          .setName("Bryn")
          .setCharacterId(OTHER.getPlayer().getCharacterId())
          .setAway(true)
          .build();

  private static PickedMove speech(Kind kind, String target) {
    return NORTH.toBuilder()
        .clearDirection()
        .setPlace(
            net.firedevops.firemud.gamesession.v1.ActorPlace.newBuilder()
                .setRoomInstanceId(101)
                .setLocationVersion(3)
                .setLifecycleEpoch(1))
        .setAction(PlayerAction.newBuilder().setKind(kind).setTarget(target).setText("hello"))
        .build();
  }

  private static MovePlan speak(Kind kind, String target, List<ConnectedActor> actors) {
    var planner =
        new MovePlanner(
            query -> {
              throw new AssertionError();
            },
            region -> {
              throw new AssertionError();
            });
    var request =
        PlanMovesRequest.newBuilder()
            .setTurn(TURN)
            .addMoves(speech(kind, target))
            .addAllActors(actors)
            .build();
    var plan = planner.plan(request).getPlans(0);
    assertThat(plan.getPresentation().getText()).isEmpty();
    assertThat(plan.getPresentation().getKind()).isEqualTo(commandName(kind));
    assertThat(plan.hasStepDelayMs()).isFalse();
    return plan;
  }

  @Test
  void tellAndWhisperUseVisibleNamesOnlyAndNeverExposeAMissingTarget() {
    var remote = BRYN.toBuilder().setRoomInstanceId(102).build();
    var here = List.of(ASH, BRYN);
    var there = List.of(ASH, remote);
    var whisper = speak(Kind.KIND_WHISPER, "bRYn", here);
    assertThat(whisper.getSpeech().getListenersList()).containsExactly(BRYN.getCharacterId());
    assertThat(whisper.getPresentation().getTarget()).isEqualTo("Bryn");
    assertThat(whisper.getPresentation().getAway()).isTrue();
    assertThat(speak(Kind.KIND_TELL, "Bryn", there).getSpeech()).isEqualTo(whisper.getSpeech());
    assertThat(speak(Kind.KIND_WHISPER, "Bryn", there).getRefusalReason())
        .isEqualTo("NO_LOCAL_PERSON");
    assertThat(speak(Kind.KIND_SAY, "", there).getSpeech().getListenersCount()).isZero();
    // Names fold as they do in the name lookup, where a dotless i is another letter.
    var iris = BRYN.toBuilder().setName("Iris").build();
    assertThat(speak(Kind.KIND_WHISPER, "iRIS", List.of(ASH, iris)).hasSpeech()).isTrue();
    assertThat(speak(Kind.KIND_WHISPER, "\u0131r\u0131s", List.of(ASH, iris)).getRefusalReason())
        .isEqualTo("NO_LOCAL_PERSON");
    var hidden = speak(Kind.KIND_TELL, "Bryn", List.of(ASH));
    assertThat(hidden.getRefusalReason()).isEqualTo("NO_WORLD_PERSON");
    assertThat(hidden.hasSpeech()).isFalse();
    assertThat(hidden.getPresentation().getTarget()).isEmpty();
    assertThat(hidden.getPresentation().getAway()).isFalse();
    for (var kind : List.of(Kind.KIND_TELL, Kind.KIND_WHISPER)) {
      assertThat(speak(kind, "ASH", here).getRefusalReason()).isEqualTo("MUTTER");
      var duplicate = BRYN.toBuilder().setCharacterId(UUID.randomUUID().toString()).build();
      assertThat(speak(kind, "Bryn", List.of(ASH, BRYN, duplicate)).hasSpeech()).isFalse();
    }
  }

  @Test
  void roomSpeechIsAllOrNothingAtNinetyNineOtherPlayers() {
    var actors = new ArrayList<>(List.of(ASH));
    for (int i = 0; i < 99; i++)
      actors.add(BRYN.toBuilder().setCharacterId(UUID.randomUUID().toString()).build());
    var plan = speak(Kind.KIND_SAY, "", actors);
    assertThat(plan.getSpeech().getListenersList())
        .hasSize(99)
        .doesNotContain(ASH.getCharacterId());
    actors.add(BRYN);
    assertThat(speak(Kind.KIND_SAY, "", actors).getRefusalReason()).isEqualTo("TOO_MANY_LISTENERS");
  }
}
