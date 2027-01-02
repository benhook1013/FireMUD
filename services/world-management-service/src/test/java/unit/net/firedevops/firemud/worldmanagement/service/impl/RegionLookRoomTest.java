package net.firedevops.firemud.worldmanagement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomsResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import org.junit.jupiter.api.Test;

class RegionLookRoomTest {
  @Test
  void boundedAnswersKeepCompleteViewsAndEveryPosition() {
    var first =
        ReadLookRoomResponse.newBuilder()
            .setRoom(
                LookRoomSnapshot.newBuilder()
                    .setSnapshot(RoomSnapshot.newBuilder().setRoomName("Garden")))
            .build();
    var next =
        ReadLookRoomResponse.newBuilder()
            .setRoom(
                LookRoomSnapshot.newBuilder()
                    .setSnapshot(
                        RoomSnapshot.newBuilder()
                            .setRoomName("Hall")
                            .setLongDescription("A quiet room")))
            .build();
    var corrected = ReadLookRoomResponse.newBuilder().setCorrectedRoomInstanceId(7).build();
    var empty = ReadLookRoomResponse.getDefaultInstance();
    var answers =
        List.of(
            Optional.of(first),
            Optional.of(next),
            Optional.<ReadLookRoomResponse>empty(),
            Optional.of(corrected));
    var complete =
        ReadLookRoomsResponse.newBuilder()
            .addAllAnswers(List.of(first, next, empty, corrected))
            .build();
    assertThat(RegionLookRoom.boundedAnswers(answers, complete.getSerializedSize()))
        .isEqualTo(complete);
    int budget =
        ReadLookRoomsResponse.newBuilder()
            .addAllAnswers(List.of(first, empty, empty, corrected))
            .build()
            .getSerializedSize();
    var result = RegionLookRoom.boundedAnswers(answers, budget);
    assertThat(result.getAnswersList()).containsExactly(first, empty, empty, corrected);
    assertThat(result.getSerializedSize()).isEqualTo(budget);
  }

  @Test
  void planningStaysBoundedForTheActorRoomAndExits() {
    // Count each SELECT separately, including the lookups inside each one.
    String query = RegionLookRoom.ROOM_QUERY.toUpperCase(Locale.ROOT);
    assertThat(query.split("\\bAS\\s+MATERIALIZED\\s*\\(").length - 1).isEqualTo(2);
    String[] selects = query.split("\\bSELECT\\b");
    assertThat(selects).hasSize(7); // WITH prefix, world, actors (2), answer, room and exits, room.
    for (int i = 1; i < selects.length; i++) {
      String group = selects[i];
      assertThat(group.split("\\bJOIN\\b").length - 1).as(group).isLessThanOrEqualTo(2);
    }
  }
}
