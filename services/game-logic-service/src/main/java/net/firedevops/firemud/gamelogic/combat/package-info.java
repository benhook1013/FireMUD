/**
 * The rules of a fight between one player and one creature, as pure functions.
 *
 * <p>{@link net.firedevops.firemud.gamelogic.combat.FightResolver} takes the state, a tick, an
 * optional player action and a roll, and returns the new state with what happened. Nothing here
 * reads a clock, makes a random number, stores anything or writes player-facing text; no production
 * caller exists yet.
 */
package net.firedevops.firemud.gamelogic.combat;
