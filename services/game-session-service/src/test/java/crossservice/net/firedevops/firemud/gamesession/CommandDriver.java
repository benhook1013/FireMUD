package net.firedevops.firemud.gamesession;

import java.util.Map;

/** One fresh fixture per scenario. Steady load can have several calls in flight per player. */
interface CommandDriver extends AutoCloseable {
  enum Command {
    LOOK,
    NORTH,
    SOUTH
  }

  boolean supports(CommandScenario scenario);

  void enter(int players, int worlds) throws Exception;

  /** Send and wait for the player's answer, returning false on refusal. */
  boolean send(int player, Command command) throws Exception;

  /** Queue exactly one move, without kicking a tick. Fail if it cannot be queued. */
  void queueMove(int player) throws Exception;

  /** Run one tick in the selected world and verify it committed the queued work. */
  void tick(int world) throws Exception;

  Map<String, Long> counts();

  @Override
  void close() throws Exception;
}
