package net.firedevops.firemud.common.config;

import io.lettuce.core.RedisURI;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.resource.ClientResources;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/** The one standalone Redis endpoint that a role is configured to use. */
final class RedisRoleEndpoint {
  private final RedisStandaloneConfiguration server;
  private final boolean tls;
  private final boolean startTls;
  private final boolean verifyPeer;

  private RedisRoleEndpoint(
      RedisStandaloneConfiguration server, boolean tls, boolean startTls, boolean verifyPeer) {
    this.server = server;
    this.tls = tls;
    this.startTls = startTls;
    this.verifyPeer = verifyPeer;
  }

  static boolean isConfigured(RedisProperties.Role role) {
    return hasText(role.getUrl()) || hasText(role.getHost());
  }

  static RedisRoleEndpoint of(RedisProperties.Role role) {
    if (!hasText(role.getUrl())) {
      var server = new RedisStandaloneConfiguration(role.getHost().strip(), role.getPort());
      server.setDatabase(Math.max(0, role.getDatabase()));
      if (hasText(role.getUsername())) {
        server.setUsername(role.getUsername());
      }
      if (hasText(role.getPassword())) {
        server.setPassword(RedisPassword.of(role.getPassword()));
      }
      return new RedisRoleEndpoint(
          server, role.isUseSsl() || role.isStartTls(), role.isStartTls(), role.isVerifyPeer());
    }
    RedisURI uri;
    try {
      uri = RedisURI.create(role.getUrl().strip());
    } catch (IllegalArgumentException ignored) {
      // URI parsing exceptions may contain the full URL, including credentials.
      throw new IllegalArgumentException("A Redis role URL is malformed");
    }
    if (!hasText(uri.getHost())) {
      throw new IllegalArgumentException("A Redis role URL must name one standalone host");
    }
    var server = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
    server.setDatabase(uri.getDatabase());
    var credentials = uri.getCredentialsProvider().resolveCredentials().block();
    if (credentials != null && credentials.hasUsername()) {
      server.setUsername(credentials.getUsername());
    }
    if (credentials != null && credentials.hasPassword()) {
      server.setPassword(RedisPassword.of(credentials.getPassword()));
    }
    return new RedisRoleEndpoint(server, uri.isSsl(), uri.isStartTls(), role.isVerifyPeer());
  }

  /**
   * Whether both endpoints reach the same Redis process as far as this host can tell. The database
   * index does not count, because every database shares one process.
   */
  boolean sameProcessAs(RedisRoleEndpoint other) {
    if (server.getPort() != other.server.getPort()) {
      return false;
    }
    var host = normalized(server.getHostName());
    var otherHost = normalized(other.server.getHostName());
    return host.equals(otherHost) || shareAnAddress(host, otherHost);
  }

  LettuceConnectionFactory connectionFactory(ClientResources resources) {
    var client = LettuceClientConfiguration.builder().clientResources(resources);
    if (tls) {
      var ssl = client.useSsl();
      if (startTls) {
        ssl.startTls();
      }
      if (verifyPeer) {
        ssl.verifyPeer(SslVerifyMode.FULL);
      } else {
        ssl.disablePeerVerification();
      }
    }
    return new LettuceConnectionFactory(server, client.build());
  }

  /** Host and port only, so that it is safe to log. */
  @Override
  public String toString() {
    return server.getHostName() + ":" + server.getPort();
  }

  private static String normalized(String host) {
    var lower = host.toLowerCase(Locale.ROOT);
    return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
  }

  private static boolean shareAnAddress(String host, String otherHost) {
    try {
      return !Collections.disjoint(
          Arrays.asList(InetAddress.getAllByName(host)),
          Arrays.asList(InetAddress.getAllByName(otherHost)));
    } catch (UnknownHostException e) {
      // A name that does not resolve yet cannot be shown to collide; the client reports it.
      return false;
    }
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }
}
