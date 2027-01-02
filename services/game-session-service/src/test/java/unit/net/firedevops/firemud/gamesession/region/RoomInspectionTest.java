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
  void matchesWholeArticleOnlyAuthoredNamesAndAliases() {
    var subject =
        RoomSubject.newBuilder()
            .setName("An")
            .addNames("An")
            .addNames("traveler")
            .addNames("The")
            .setExamine("The traveler smiles.")
            .build();
    var subjects = List.of(subject, RoomSubject.newBuilder().setName("a lamp").build());

    for (String reference : List.of("An", "an", "traveler", "THE")) {
      assertThat(RoomInspection.output(reference, subjects, List.of()))
          .isEqualTo(PlayerOutput.message("The traveler smiles."));
    }
    assertThat(RoomInspection.output("a", subjects, List.of()))
        .isEqualTo(PlayerOutput.message("You don't see that here."));
  }

  @Test
  void acceptsEquivalentAsciiAndSupplementaryLetterNames() {
    String ascii = "A".repeat(70);
    String letter = new String(Character.toChars(0x10400));
    String supplementary = letter.repeat(70);
    for (String name : List.of(ascii, supplementary)) {
      var players = List.of(ConnectedActor.newBuilder().setName(name).build());
      assertThat(RoomInspection.hasReference(name)).isTrue();
      assertThat(RoomInspection.output(name, List.of(), players))
          .isEqualTo(PlayerOutput.message(name + " is here."));
    }
    assertThat(RoomInspection.hasReference("A".repeat(128))).isTrue();
    assertThat(RoomInspection.hasReference(letter.repeat(128))).isTrue();
    assertThat(RoomInspection.hasReference("A".repeat(129))).isFalse();
    assertThat(RoomInspection.hasReference(letter.repeat(129))).isFalse();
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
