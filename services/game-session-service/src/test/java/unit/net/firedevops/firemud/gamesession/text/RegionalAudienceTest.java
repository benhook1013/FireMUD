package net.firedevops.firemud.gamesession.text;

import static net.firedevops.firemud.common.command.RegionCommandExamples.GET_LAMP;
import static net.firedevops.firemud.common.command.RegionCommandExamples.NORTH;
import static net.firedevops.firemud.common.command.RegionCommandExamples.PICKUP;
import static net.firedevops.firemud.common.command.RegionCommandExamples.ROUTE;
import static net.firedevops.firemud.common.command.RegionalWords.commandName;
import static net.firedevops.firemud.gamesession.text.RegionalAudience.observers;
import static net.firedevops.firemud.gamesession.text.RegionalText.render;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamelogic.v1.MovePlan;
import net.firedevops.firemud.gamelogic.v1.SpeechPlan;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import net.firedevops.firemud.gamesession.v1.PlayerAction;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import net.firedevops.firemud.gamesession.v1.RegionalLine;
import org.junit.jupiter.api.Test;

class RegionalAudienceTest {
  private static final ConnectedActor ASH = actor(NORTH.getPlayer().getCharacterId(), "Ash", 101);
  private static final ConnectedActor BRYN =
      actor(GET_LAMP.getPlayer().getCharacterId(), "Bryn", 101);

  private static ConnectedActor actor(String id, String name, long room) {
    return ConnectedActor.newBuilder()
        .setCharacterId(id)
        .setName(name)
        .setRoomInstanceId(room)
        .build();
  }

  private static ConnectedActor at(ConnectedActor actor, long room) {
    return actor.toBuilder().setRoomInstanceId(room).build();
  }

  @Test
  void onlyStayersSeeDepartureAndAllOtherArrivalsSeeArrival() {
    var alsoLeaving = actor(UUID.randomUUID().toString(), "Bryn", 101);
    var arriving = actor(UUID.randomUUID().toString(), "Bryn", 103);
    var waiting = actor(UUID.randomUUID().toString(), "Bryn", 102);
    var before = List.of(ASH, BRYN, alsoLeaving, arriving, waiting);
    var after = List.of(at(ASH, 102), BRYN, at(alsoLeaving, 103), at(arriving, 102), waiting);
    var lines = observers(before, after, ROUTE);
    assertThat(lines)
        .containsOnlyKeys(
            BRYN.getCharacterId(), arriving.getCharacterId(), waiting.getCharacterId());
    assertThat(render(lines.get(BRYN.getCharacterId()))).isEqualTo("Ash leaves north.");
    assertThat(render(lines.get(arriving.getCharacterId())))
        .isEqualTo("Ash arrives from the south.");
    assertThat(lines.get(waiting.getCharacterId())).isSameAs(lines.get(arriving.getCharacterId()));
    var unusual = ROUTE.toBuilder().setMove(NORTH.toBuilder().setDirection("arch")).build();
    assertThat(render(observers(before, after, unusual).get(waiting.getCharacterId())))
        .isEqualTo("Ash arrives.");
  }

  @Test
  void aPlayerWithAnUnconfirmedPlaceHearsNoRoomUntilTheirNextStep() {
    var lost = at(ASH, 0);
    var here = List.of(lost, BRYN);
    for (var kind : List.of(Kind.KIND_SAY, Kind.KIND_WHISPER))
      assertThat(observers(here, here, speech(kind, ASH.getCharacterId()))).isEmpty();
    assertThat(observers(here, here, speech(Kind.KIND_TELL, ASH.getCharacterId())))
        .containsOnlyKeys(ASH.getCharacterId());
    var lines = observers(here, List.of(at(ASH, 102), BRYN), ROUTE);
    assertThat(render(lines.get(BRYN.getCharacterId()))).isEqualTo("Ash leaves north.");
  }

  @Test
  void crowdLimitsApplyIndependentlyToEachRoomAndOnlyAtMoreThanOneHundred() {
    var many = new ArrayList<>(List.of(ASH, BRYN));
    while (many.size() < 100) many.add(actor(UUID.randomUUID().toString(), "Bryn", 101));
    assertThat(observers(many, many, PICKUP)).hasSize(99);
    many.add(actor(UUID.randomUUID().toString(), "Bryn", 101));
    assertThat(observers(many, many, PICKUP)).isEmpty();
    var other = actor(UUID.randomUUID().toString(), "Bryn", 102);
    var after = new ArrayList<>(List.of(at(ASH, 102), BRYN, other));
    assertThat(observers(many, after, ROUTE)).containsOnlyKeys(other.getCharacterId());
    while (after.size() < 102) after.add(actor(UUID.randomUUID().toString(), "Bryn", 102));
    assertThat(observers(List.of(ASH, BRYN), after, ROUTE)).containsOnlyKeys(BRYN.getCharacterId());
  }

  @Test
  void itemLinesStayLocalAndARefusalHasNoAudience() {
    var other = actor(UUID.randomUUID().toString(), "Bryn", 102);
    var before = List.of(ASH, BRYN, other);
    assertThat(observers(before, before, PICKUP)).containsOnlyKeys(ASH.getCharacterId());
    assertThat(
            observers(before, before, PICKUP.toBuilder().setRefusalReason("ITEM_CHANGED").build()))
        .isEmpty();
    assertThat(
            observers(
                before,
                before,
                PICKUP.toBuilder()
                    .setPresentation(PICKUP.getPresentation().toBuilder().setReason("ITEM_CHANGED"))
                    .build()))
        .isEmpty();
  }

  private static MovePlan speech(Kind kind, String... listeners) {
    var action = PlayerAction.newBuilder().setKind(kind).setText("hello");
    if (kind != Kind.KIND_SAY) action.setTarget("aSh");
    return MovePlan.newBuilder()
        .setMove(GET_LAMP.toBuilder().setAction(action))
        .setPresentation(RegionalLine.newBuilder().setKind(commandName(kind)).setText("hello"))
        .setSpeech(SpeechPlan.newBuilder().addAllListeners(List.of(listeners)))
        .build();
  }

  @Test
  void roomSpeechUsesOnlyTheSealedListenersStillPresentAtFinish() {
    var gone = actor(UUID.randomUUID().toString(), "Ash", 101);
    var newcomer = actor(UUID.randomUUID().toString(), "Ash", 101);
    var listeners = List.of(ASH, BRYN, newcomer);
    var say = speech(Kind.KIND_SAY, ASH.getCharacterId(), gone.getCharacterId());
    assertThat(observers(listeners, listeners, say)).containsOnlyKeys(ASH.getCharacterId());
    var privateLine = speech(Kind.KIND_TELL, gone.getCharacterId());
    assertThat(observers(listeners, listeners, privateLine)).isEmpty();
  }

  @Test
  void sealedSpeechIsHeardAfterItsSpeakerDisconnects() {
    for (var kind : List.of(Kind.KIND_SAY, Kind.KIND_WHISPER, Kind.KIND_TELL)) {
      var plan = speech(kind, ASH.getCharacterId()).toBuilder();
      plan.getPresentationBuilder().setActor("Bryn");
      var line = observers(List.of(ASH), List.of(ASH), plan.build()).get(ASH.getCharacterId());
      assertThat(line.getActor()).isEqualTo("Bryn");
      assertThat(line.getObserver()).isTrue();
    }
  }

  @Test
  void privateLinesNeverReachBystandersOrAReplacementListener() {
    var witness = actor(UUID.randomUUID().toString(), "Bryn", 101);
    var here = List.of(ASH, BRYN, witness);
    var there = List.of(at(ASH, 102), BRYN, witness);
    var whisper = speech(Kind.KIND_WHISPER, ASH.getCharacterId());
    var tell = speech(Kind.KIND_TELL, ASH.getCharacterId());
    assertThat(observers(here, here, whisper)).containsOnlyKeys(ASH.getCharacterId());
    assertThat(observers(there, there, whisper)).isEmpty();
    assertThat(observers(there, there, tell)).containsOnlyKeys(ASH.getCharacterId());
    assertThat(observers(List.of(BRYN, witness), here, tell)).isEmpty();
    assertThat(observers(here, here, speech(Kind.KIND_TELL, witness.getCharacterId()))).isEmpty();
    assertThat(
            observers(
                here,
                here,
                speech(Kind.KIND_WHISPER, ASH.getCharacterId(), witness.getCharacterId())))
        .isEmpty();
    assertThat(
            observers(here, here, whisper.toBuilder().setRefusalReason("NO_LOCAL_PERSON").build()))
        .isEmpty();
    var say =
        observers(
            here, there, speech(Kind.KIND_SAY, ASH.getCharacterId(), witness.getCharacterId()));
    assertThat(say).hasSize(2);
    assertThat(say.get(ASH.getCharacterId())).isSameAs(say.get(witness.getCharacterId()));
  }
}
