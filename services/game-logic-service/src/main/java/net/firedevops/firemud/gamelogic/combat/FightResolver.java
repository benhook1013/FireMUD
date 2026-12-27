package net.firedevops.firemud.gamelogic.combat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Works out one tick of a fight between one player and one creature.
 *
 * <p>Within a tick the creature is released first, then the player acts. If the fight continues
 * and the creature is not held, it announces a strike when none is pending. Otherwise a due strike
 * lands, and the next strike is announced only if the fight continues. So a player's action on the
 * same tick as a strike comes first.
 *
 * <p>Call it for every tick while they are fighting. A late call never takes time away from the
 * player: a strike lands on the first tick resolved at or after its time, and the next warning is
 * counted in full from there. Outside a fight, a waiting action still needs a call on the player's
 * {@link PlayerState#readyAt()} tick. With no waiting action, calls are only needed when the player
 * does something or their state is read, because recovery is worked out from elapsed ticks.
 *
 * <p>The caller makes sure that only the player in the fight is resolved against a fighting
 * creature.
 */
public final class FightResolver {
  private final FightRules rules;

  public FightResolver(FightRules rules) {
    this.rules = Objects.requireNonNull(rules, "rules");
  }

  /**
   * Resolves one tick.
   *
   * @param state the state before this tick, which is not changed
   * @param tick the tick to resolve, from 0
   * @param action what the player sent for this tick, if anything
   * @param roll a random number, used only if the creature announces a strike on this tick
   */
  public FightStep resolve(FightState state, long tick, Optional<FightAction> action, int roll) {
    if (tick < 0) {
      throw new IllegalArgumentException("tick can't be negative");
    }
    Turn turn = new Turn(state, tick);
    turn.release();
    turn.recoverHealth();
    turn.playerActs(action);
    turn.creatureActs(roll);
    return turn.finish();
  }

  /**
   * Chooses the next strike: sting for an even roll, rake for an odd one, but never the same strike
   * three times running.
   *
   * @param recent the strikes announced so far, oldest first
   */
  static Strike chooseStrike(List<Strike> recent, int roll) {
    Strike rolled = roll % 2 == 0 ? Strike.STING : Strike.RAKE;
    int size = recent.size();
    boolean thirdRunning =
        size >= 2 && recent.get(size - 1) == rolled && recent.get(size - 2) == rolled;
    return thirdRunning ? rolled.other() : rolled;
  }

  /** The working copy of one tick. */
  private final class Turn {
    private final long tick;
    private final List<FightOutcome> outcomes = new ArrayList<>();

    private int health;
    private long readyAt;
    private Optional<FightAction> waiting;
    private long dulledUntil;
    private boolean cut;
    private int vials;
    private int strips;
    private final Map<String, Charm> charms;
    private Optional<Long> restedAt;
    private boolean down;

    /** The creature when it isn't fighting. While it is, the fields below are used instead. */
    private CreatureState creature;

    private boolean fighting;
    private int creatureHealth;
    private long heldUntil;
    private Optional<AnnouncedStrike> announced;
    private List<Strike> recent;

    Turn(FightState state, long tick) {
      this.tick = tick;
      PlayerState player = state.player();
      health = player.health();
      readyAt = player.readyAt();
      waiting = player.waiting();
      dulledUntil = player.dulledUntil();
      cut = player.cut();
      vials = player.vials();
      strips = player.strips();
      charms = new HashMap<>(player.charms());
      restedAt = player.restedAt();
      down = player.down();
      creature = state.creature();
      fighting = state.fighting();
      creatureHealth = creature.healthAt(rules, tick);
      heldUntil = creature.heldUntil();
      announced = creature.announced();
      recent = creature.recent();
    }

    void release() {
      if (heldUntil != 0 && tick >= heldUntil) {
        heldUntil = 0;
        outcomes.add(new FightOutcome.Released());
      }
    }

    void recoverHealth() {
      if (restedAt.isPresent()) {
        long since = restedAt.get();
        long regained = Math.max(0, tick - since) / rules.restTicksPerHealth();
        health = (int) Math.min(rules.playerMaxHealth(), health + regained);
        restedAt = Optional.of(since + regained * rules.restTicksPerHealth());
      }
      // Resting regains health; the configured health threshold itself decides eligibility.
      if (down && health >= rules.fightAgainHealth()) {
        down = false;
        outcomes.add(new FightOutcome.CanFightAgain());
      }
    }

    void playerActs(Optional<FightAction> sent) {
      if (sent.isPresent()) {
        FightAction action = sent.get();
        Optional<FightOutcome.Reason> refusal = refusal(action);
        if (refusal.isPresent()) {
          outcomes.add(new FightOutcome.Refused(action, refusal.get()));
        } else if (action instanceof FightAction.StepBack) {
          outcomes.add(new FightOutcome.BrokeOff());
          endFight(CreatureState.quiet(creatureHealth, tick, tick + rules.waryTicks()));
          return;
        } else {
          // A newer command replaces the one that was waiting, even on the tick it was due.
          waiting = Optional.of(action);
          if (tick < readyAt) {
            outcomes.add(new FightOutcome.Waiting(action));
          }
        }
      }
      if (waiting.isPresent() && tick >= readyAt) {
        FightAction action = waiting.get();
        waiting = Optional.empty();
        // Checked again, because the player may have been dulled since sending it.
        Optional<FightOutcome.Reason> refusal = refusal(action);
        if (refusal.isPresent()) {
          outcomes.add(new FightOutcome.Refused(action, refusal.get()));
        } else {
          perform(action);
        }
      }
    }

    private Optional<FightOutcome.Reason> refusal(FightAction action) {
      if (down && !(action instanceof FightAction.Rest)) {
        return Optional.of(FightOutcome.Reason.DOWN);
      }
      return Optional.ofNullable(
          switch (action) {
            case FightAction.Hit _ -> hitRefusal();
            case FightAction.Drink _ -> vials == 0 ? FightOutcome.Reason.NO_VIALS : null;
            case FightAction.Bind _ -> strips == 0 ? FightOutcome.Reason.NO_STRIPS : null;
            case FightAction.Plant plant -> plantRefusal(plant);
            case FightAction.StepBack _ -> fighting ? null : FightOutcome.Reason.NOT_FIGHTING;
            case FightAction.Rest _ -> fighting ? FightOutcome.Reason.FIGHTING : null;
          });
    }

    private FightOutcome.Reason hitRefusal() {
      if (tick < dulledUntil) {
        return FightOutcome.Reason.DULLED;
      }
      if (fighting || tick >= creature.drawableAt()) {
        return null;
      }
      return creature.mode() == CreatureState.Mode.BEATEN
          ? FightOutcome.Reason.CREATURE_BEATEN
          : FightOutcome.Reason.CREATURE_WARY;
    }

    private FightOutcome.Reason plantRefusal(FightAction.Plant plant) {
      if (tick < dulledUntil) {
        return FightOutcome.Reason.DULLED;
      }
      if (!charms.containsKey(plant.charmId())) {
        return FightOutcome.Reason.NO_CHARM;
      }
      return fighting ? null : FightOutcome.Reason.NOT_FIGHTING;
    }

    private void perform(FightAction action) {
      readyAt = tick + rules.recoveryTicks();
      if (!(action instanceof FightAction.Rest)) {
        restedAt = Optional.empty();
      }
      switch (action) {
        case FightAction.Hit _ -> hit();
        case FightAction.Drink _ -> drink();
        case FightAction.Bind _ -> bind();
        case FightAction.Plant plant -> plant(charms.remove(plant.charmId()));
        case FightAction.Rest _ -> {
          if (restedAt.isEmpty()) {
            restedAt = Optional.of(tick);
          }
          outcomes.add(new FightOutcome.Resting());
        }
        case FightAction.StepBack _ ->
            throw new IllegalStateException(
                "stepping back never waits, so it isn't performed here");
      }
    }

    private void hit() {
      fighting = true;
      boolean held = tick < heldUntil;
      int damage = held ? rules.heldHitDamage() : rules.hitDamage();
      creatureHealth = Math.max(0, creatureHealth - damage);
      outcomes.add(new FightOutcome.Hit(damage, held));
      if (creatureHealth == 0) {
        outcomes.add(new FightOutcome.Beaten());
        endFight(CreatureState.beaten(tick, tick + rules.beatenTicks()));
      }
    }

    private void drink() {
      if (tick >= dulledUntil) {
        outcomes.add(new FightOutcome.CuredNothing(Affliction.DULLED));
        return;
      }
      vials--;
      dulledUntil = 0;
      outcomes.add(new FightOutcome.Cured(Affliction.DULLED));
    }

    private void bind() {
      if (!cut) {
        outcomes.add(new FightOutcome.CuredNothing(Affliction.CUT));
        return;
      }
      strips--;
      cut = false;
      outcomes.add(new FightOutcome.Cured(Affliction.CUT));
    }

    private void plant(Charm charm) {
      // Local on purpose: the shutter drops when the last mark has acted.
      boolean shutterOpen = false;
      for (Mark mark : charm.marks()) {
        switch (mark.kind()) {
          case OPEN -> {
            outcomes.add(
                shutterOpen
                    ? new FightOutcome.MarkDidNothing(
                        mark, FightOutcome.MarkFailure.SHUTTER_ALREADY_OPEN)
                    : new FightOutcome.MarkActed(mark));
            shutterOpen = true;
          }
          case HOLD -> {
            if (shutterOpen) {
              outcomes.add(new FightOutcome.MarkActed(mark));
              hold();
            } else {
              outcomes.add(
                  new FightOutcome.MarkDidNothing(mark, FightOutcome.MarkFailure.SHUTTER_SHUT));
            }
          }
        }
      }
    }

    private void hold() {
      heldUntil = tick + rules.holdTicks();
      outcomes.add(new FightOutcome.Held(heldUntil, announced.map(AnnouncedStrike::strike)));
      announced = Optional.empty();
    }

    void creatureActs(int roll) {
      if (!fighting || tick < heldUntil) {
        return;
      }
      if (announced.isEmpty()) {
        announce(roll);
      } else if (tick >= announced.get().landsAt()) {
        land(announced.get().strike());
        if (fighting) {
          announce(roll);
        }
      }
    }

    private void announce(int roll) {
      Strike strike = chooseStrike(recent, roll);
      recent = recent.isEmpty() ? List.of(strike) : List.of(recent.getLast(), strike);
      announced = Optional.of(new AnnouncedStrike(strike, tick + rules.warningTicks()));
      outcomes.add(new FightOutcome.Announced(strike, tick + rules.warningTicks()));
    }

    private void land(Strike strike) {
      switch (strike) {
        case STING -> {
          health -= rules.stingDamage();
          dulledUntil = tick + 1 + rules.dulledTicks();
          outcomes.add(new FightOutcome.StingLanded(rules.stingDamage()));
        }
        case RAKE -> {
          int damage = cut ? rules.rakeDamageWhenCut() : rules.rakeDamage();
          health -= damage;
          outcomes.add(new FightOutcome.RakeLanded(damage, cut));
          cut = true;
        }
      }
      if (health <= 0) {
        health = 1;
        down = true;
        dulledUntil = 0;
        cut = false;
        outcomes.add(new FightOutcome.Down());
        endFight(CreatureState.quiet(creatureHealth, tick, tick + rules.waryTicks()));
      }
    }

    private void endFight(CreatureState after) {
      fighting = false;
      waiting = Optional.empty();
      creature = after;
    }

    FightStep finish() {
      PlayerState player =
          new PlayerState(
              health, readyAt, waiting, dulledUntil, cut, vials, strips, charms, restedAt, down);
      CreatureState after =
          fighting
              ? new CreatureState(
                  CreatureState.Mode.FIGHTING,
                  creatureHealth,
                  tick,
                  0,
                  heldUntil,
                  announced,
                  recent)
              : creature;
      return new FightStep(new FightState(player, after), outcomes);
    }
  }
}
