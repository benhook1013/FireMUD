package net.firedevops.firemud.gamesession;

import java.util.Map;

/** One fresh fixture per scenario. Each player has at most one command outstanding. */
interface CommandDriver extends AutoCloseable {
  void enter(int players, int worlds) throws Exception;

  /** Send one move and wait until it takes effect or is refused. */
  boolean move(int player, String direction) throws Exception;

  void idleTick();

  Map<String, Long> counts();

  @Override
  void close() throws Exception;
}
