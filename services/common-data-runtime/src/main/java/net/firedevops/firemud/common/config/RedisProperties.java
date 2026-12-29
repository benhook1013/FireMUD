package net.firedevops.firemud.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The database configuration reads the top-level settings. The clients for the two roles in ADR
 * 0171 each read only their own group of settings.
 */
@Data
@ConfigurationProperties(prefix = "firemud.redis")
public class RedisProperties {
  private String host = "redis";
  private int port = 6379;
  private int database = 0;
  private String username;
  private String password;
  private boolean useSsl;
  private boolean startTls;
  private boolean verifyPeer = true;
  private boolean enabled = true;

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
