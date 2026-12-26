package net.firedevops.firemud.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where each Redis role of ADR 0171 lives. A service imports the roles it uses in code; the
 * environment supplies only their endpoints and credentials.
 */
@Data
@ConfigurationProperties(prefix = "firemud.redis")
public class RedisProperties {
  /** Coordination Redis: ticks, locks, sessions and other state that must not be evicted. */
  private final Role coord = new Role();

  /** Cache/Rate-Limit Redis: state that may be evicted or lost at any time. */
  private final Role cache = new Role();

  /**
   * Lets a one-shot test environment run both roles on one Redis process. Such a run proves nothing
   * about role isolation. Never set it for an environment that anyone plays on.
   */
  private boolean ephemeralTestSharedEndpoint;

  @Data
  public static class Role {
    /** Redis URL. When set, it replaces the host, port, database, credentials and TLS choice. */
    private String url;

    private String host;
    private int port = 6379;
    private int database;
    private String username;
    private String password;
    private boolean useSsl;
    private boolean startTls;
    private boolean verifyPeer = true;
  }
}
