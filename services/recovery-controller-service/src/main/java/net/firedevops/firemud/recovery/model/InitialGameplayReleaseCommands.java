package net.firedevops.firemud.recovery.model;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.Phase;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.TransitionVerb;

/** Typed inputs for the narrow initial gameplay release owner. */
public final class InitialGameplayReleaseCommands {
  private InitialGameplayReleaseCommands() {}

  public record ContinueRecovery(
      UUID operationId,
      Phase expectedPhase,
      MaintenanceLockCredential maintenanceLock,
      String evidenceRef) {
    public ContinueRecovery {
      operationId = InitialGameplayReleaseModel.requiredUuid(operationId, "operationId");
      Objects.requireNonNull(expectedPhase, "expectedPhase must not be null");
      Objects.requireNonNull(maintenanceLock, "maintenanceLock must not be null");
      evidenceRef = InitialGameplayReleaseModel.requiredText(evidenceRef, "evidenceRef");
      requireExpectedPhase(TransitionVerb.CONTINUE_RECOVERY, expectedPhase);
    }
  }

  public record Resume(
      UUID operationId,
      Phase expectedPhase,
      MaintenanceLockCredential maintenanceLock,
      String evidenceRef) {
    public Resume {
      operationId = InitialGameplayReleaseModel.requiredUuid(operationId, "operationId");
      Objects.requireNonNull(expectedPhase, "expectedPhase must not be null");
      Objects.requireNonNull(maintenanceLock, "maintenanceLock must not be null");
      evidenceRef = InitialGameplayReleaseModel.requiredText(evidenceRef, "evidenceRef");
      requireExpectedPhase(TransitionVerb.RESUME, expectedPhase);
    }
  }

  private static void requireExpectedPhase(TransitionVerb verb, Phase expectedPhase) {
    if (expectedPhase != verb.expectedPhase()) {
      throw new IllegalArgumentException(
          verb.wireValue() + " requires " + verb.expectedPhase().databaseValue());
    }
  }
}
