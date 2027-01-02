package net.firedevops.firemud.gamesession.region;

import java.util.List;
import net.firedevops.firemud.entitymanagement.v1.HealthValue;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.presentation.ActorStateViewOutput;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.presentation.PromptField;

/** STATUS and its prompt present the same Entity snapshot. */
final class RegionalHealthOutput {
  private RegionalHealthOutput() {}

  static TextCommandInterpretationResult status(HealthValue hp) {
    return new TextCommandInterpretationResult(
        CommandEnqueueResult.success(),
        List.of(
            PlayerOutput.view(
                new ActorStateViewOutput(
                    List.of(
                        new ActorStateViewOutput.Resource(
                            "health", hp.getCurrent(), (long) hp.getMaximum(), null)),
                    List.of())),
            PlayerOutput.prompt(
                "HP " + hp.getCurrent() + "/" + hp.getMaximum() + "> ",
                List.of(
                    new PromptField("health", Integer.toString(hp.getCurrent())),
                    new PromptField("maxHealth", Integer.toString(hp.getMaximum()))))));
  }
}
