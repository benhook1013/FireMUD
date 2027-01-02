package net.firedevops.firemud.entitymanagement.items;

import static org.assertj.core.api.Assertions.assertThat;

import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.LookContents;
import net.firedevops.firemud.entitymanagement.v1.LookGround;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.gamesession.v1.LookProof;
import org.junit.jupiter.api.Test;

/** Synthetic wire-layout checks only; these fixtures do not establish runtime proof. */
class ItemReadsBudgetTest {
  @Test
  void keepsCompleteAnswersInOrderAndReusesAdmittedGround() {
    var ground = LookGround.newBuilder().addItems(ItemFact.newBuilder().setItemId("lamp")).build();
    var nextGround =
        LookGround.newBuilder()
            .addItems(ItemFact.newBuilder().setItemId("book"))
            .addItems(ItemFact.newBuilder().setItemId("chair"))
            .build();
    var proof = LookProof.newBuilder().setComponentVersion("first").build();
    var nextProof = LookProof.newBuilder().setComponentVersion("second").build();
    var empty = LookContents.getDefaultInstance();
    var expected =
        ReadLookContentsResponse.newBuilder()
            .addGrounds(ground)
            .addAnswers(LookContents.newBuilder().setProof(proof).setGround(0))
            .addAnswers(empty)
            .addAnswers(LookContents.newBuilder().setProof(nextProof).setGround(0))
            .build();

    var budget = new ItemReads.GroundResponseBudget(3, expected.getSerializedSize());
    budget.add(1, proof, () -> ground);
    budget.add(2, proof, () -> nextGround);
    budget.add(
        1,
        nextProof,
        () -> {
          throw new AssertionError("ground must be reused");
        });

    var actual = budget.build();
    assertThat(actual).isEqualTo(expected);
    assertThat(actual.getSerializedSize()).isLessThanOrEqualTo(expected.getSerializedSize());
  }

  @Test
  void keepsThePositionOfAnExistingEmptyAnswer() {
    var empty = LookContents.getDefaultInstance();
    var expected = ReadLookContentsResponse.newBuilder().addAnswers(empty).build();
    var budget = new ItemReads.GroundResponseBudget(1, expected.getSerializedSize());
    budget.empty();
    assertThat(budget.build()).isEqualTo(expected);
  }
}
