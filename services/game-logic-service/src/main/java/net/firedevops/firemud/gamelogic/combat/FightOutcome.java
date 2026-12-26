package net.firedevops.firemud.gamelogic.combat;

import java.util.Optional;

/**
 * One thing that happened. Games turn these into sentences. Damage is the strength of the blow,
 * even when less health than that was left.
 */
public sealed interface FightOutcome {

  /** The player is still recovering, so the action waits for the first tick they can act. */
  record Waiting(FightAction action) implements FightOutcome {}

  /** The action didn't happen and cost nothing. */
  record Refused(FightAction action, Reason reason) implements FightOutcome {}

  /** The player hit the creature. */
  record Hit(int damage, boolean whileHeld) implements FightOutcome {}

  /** The creature will land this strike unless something stops it. */
  record Announced(Strike strike, long landsAt) implements FightOutcome {}

  /** A sting landed and dulled the player. */
  record StingLanded(int damage) implements FightOutcome {}

  /** A rake landed and cut the player, deeper if they were already cut. */
  record RakeLanded(int damage, boolean deeper) implements FightOutcome {}

  /** A vial or strip was used up and cured this. */
  record Cured(Affliction affliction) implements FightOutcome {}

  /** There was nothing to cure. The time is lost but the vial or strip is kept. */
  record CuredNothing(Affliction affliction) implements FightOutcome {}

  /** A mark on the planted charm worked. */
  record MarkActed(Mark mark) implements FightOutcome {}

  /** A mark on the planted charm had no effect. */
  record MarkDidNothing(Mark mark, MarkFailure reason) implements FightOutcome {}

  /** The creature is held until this tick, and any announced strike is cancelled. */
  record Held(long until, Optional<Strike> cancelled) implements FightOutcome {}

  /** The creature is no longer held. */
  record Released() implements FightOutcome {}

  /** The creature was driven off, and the fight is over. */
  record Beaten() implements FightOutcome {}

  /** The player stepped back, and the fight is over. */
  record BrokeOff() implements FightOutcome {}

  /** The player lost, and the fight is over. */
  record Down() implements FightOutcome {}

  /** The player began to rest. */
  record Resting() implements FightOutcome {}

  /** A player who lost has recovered enough to fight again. */
  record CanFightAgain() implements FightOutcome {}

  /** Why an action was refused. */
  enum Reason {
    /** The player lost and can only rest. */
    DOWN,
    /** The player is dulled. */
    DULLED,
    /** The player has no vials. */
    NO_VIALS,
    /** The player has no strips. */
    NO_STRIPS,
    /** The charm is spent, or the player never had it. */
    NO_CHARM,
    /** This can't be done during a fight. */
    FIGHTING,
    /** This can only be done during a fight. */
    NOT_FIGHTING,
    /** The creature has just been in a fight and won't be drawn yet. */
    CREATURE_WARY,
    /** The creature was beaten and hasn't come back yet. */
    CREATURE_BEATEN
  }

  /** Why a mark did nothing. */
  enum MarkFailure {
    /** The shutter was shut, so there was nothing to hold. */
    SHUTTER_SHUT,
    /** The shutter was already up. */
    SHUTTER_ALREADY_OPEN
  }
}
