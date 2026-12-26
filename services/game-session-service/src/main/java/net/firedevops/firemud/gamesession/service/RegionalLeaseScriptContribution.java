package net.firedevops.firemud.gamesession.service;

import java.util.Collection;
import java.util.List;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;

/** The command scheduler loads only its one-key lease script. */
public final class RegionalLeaseScriptContribution implements RedisScriptContribution {
  public static final String ID = "game-session.command-lease.v1";
  public static final String PATH = "redis/lua/game-session-command-lease.lua";

  @Override
  public String ownerId() {
    return "game-session-service";
  }

  @Override
  public Collection<RedisScriptDescriptor> descriptors() {
    return List.of(
        GameSessionRedisScriptDescriptors.load(
            getClass(),
            "/redis/scripts/game-session-command-lease.json",
            ownerId(),
            ID,
            "Command lease descriptor is unavailable"));
  }
}
