package net.firedevops.firemud.common.command;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import net.firedevops.firemud.entitymanagement.v1.RoomSubject;
import org.junit.jupiter.api.Test;

class InspectionNamesTest {
  @Test
  void articleOnlyAuthoredNamesAndAliasesMatchExactly() {
    var subject =
        RoomSubject.newBuilder()
            .setName("An")
            .addNames("traveler")
            .addNames("The")
            .build();
    var subjects = List.of(subject, RoomSubject.newBuilder().setName("a lamp").build());

    for (String reference : List.of("An", "an", "traveler", "THE")) {
      assertThat(InspectionNames.match(reference, subjects, ""))
          .isEqualTo(new InspectionNames.Match(0, ""));
    }
    assertThat(InspectionNames.match("a", subjects, ""))
        .isEqualTo(new InspectionNames.Match(-1, "You don't see that here."));
  }
}
