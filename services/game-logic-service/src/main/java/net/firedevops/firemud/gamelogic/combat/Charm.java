package net.firedevops.firemud.gamelogic.combat;

import java.util.Comparator;
import java.util.List;

/** A prepared charm: its marks, kept in the order they act, highest number first. */
public record Charm(List<Mark> marks) {
  public Charm {
    marks =
        List.copyOf(
            marks.stream().sorted(Comparator.comparingInt(Mark::number).reversed()).toList());
    if (marks.isEmpty()) {
      throw new IllegalArgumentException("a charm needs at least one mark");
    }
    if (marks.stream().mapToInt(Mark::number).distinct().count() != marks.size()) {
      throw new IllegalArgumentException("two marks on a charm can't share a number");
    }
  }
}
