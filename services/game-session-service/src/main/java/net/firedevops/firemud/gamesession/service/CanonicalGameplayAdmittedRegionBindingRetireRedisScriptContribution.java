package net.firedevops.firemud.gamesession.service;

import java.util.Collection;
import java.util.List;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;

/** Explicit descriptor contribution for removing an ended admission's region session binding. */
public final class CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution
    implements RedisScriptContribution {
  public static final String SCRIPT_ID = "game-session.admitted-region-binding-retire.v1";
  public static final String RESOURCE_PATH =
      "redis/lua/game-session-admitted-region-binding-retire.lua";
  private static final String DESCRIPTOR_PATH =
      "/redis/scripts/game-session-admitted-region-binding-retire.json";

  @Override
  public String ownerId() {
    return "game-session-service";
  }

  @Override
  public Collection<RedisScriptDescriptor> descriptors() {
    return List.of(
        GameSessionRedisScriptDescriptors.load(
            getClass(),
            DESCRIPTOR_PATH,
            ownerId(),
            SCRIPT_ID,
            "Admitted region binding retirement Redis descriptor is unavailable"));
  }
}
