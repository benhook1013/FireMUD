package net.firedevops.firemud.gamesession.region;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.firedevops.firemud.entitymanagement.v1.RoomSubject;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.v1.ConnectedActor;
import org.junit.jupiter.api.Test;

class RoomInspectionTest {
  @Test
  void matchesArticleOnlyAndOrdinaryVisiblePlayerNames() {
    var players =
        List.of(
            ConnectedActor.newBuilder().setName("The").build(),
            ConnectedActor.newBuilder().setName("Ash").build());
    var subjects = List.of(RoomSubject.newBuilder().setName("lamp").build());

    assertThat(RoomInspection.hasReference("The")).isTrue();
    assertThat(RoomInspection.output("the", subjects, players))
        .isEqualTo(PlayerOutput.message("The is here."));
    assertThat(RoomInspection.output("Ash", subjects, players))
        .isEqualTo(PlayerOutput.message("Ash is here."));
  }

  @Test
  void rejectsMissingReferenceAndDoesNotMatchEmptySubjectVocabulary() {
    var subjects = List.of(RoomSubject.newBuilder().setName("lamp").build());

    assertThat(RoomInspection.hasReference(" ")).isFalse();
    assertThat(RoomInspection.output(" ", subjects, List.of()))
        .isEqualTo(PlayerOutput.message("Usage: EXAMINE <name>"));
    assertThat(RoomInspection.output("the", subjects, List.of()))
        .isEqualTo(PlayerOutput.message("You don't see that here."));
  }
}
