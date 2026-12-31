package net.firedevops.firemud.worldmanagement.tenant;

import io.lettuce.core.resource.DefaultClientResources;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.resolver.HostsFileEntriesResolver;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolver.LookupPolicy;
import java.net.spi.InetAddressResolverProvider;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import reactor.netty.http.HttpResources;
import reactor.netty.tcp.TcpResources;

/**
 * The names a {@code playable-dev} cluster would resolve, each on its own loopback address, because
 * every service uses port 6565. The private listener ports are unique and all sit on 127.0.0.1.
 * Every other name goes to the platform's own resolver.
 */
public final class FirstWalkClusterNames extends InetAddressResolverProvider {
  private static final String DOMAIN = ".playable-dev.svc.cluster.local";
  private static final Map<String, String> HOSTS =
      Map.of(
          "account-service", "127.0.0.2",
          "game-session-service", "127.0.0.3",
          "game-logic-service", "127.0.0.4",
          "entity-management-service", "127.0.0.5",
          "world-management-service", "127.0.0.8",
          "game-design-service", "127.0.0.9",
          "spring-cloud-gateway", "127.0.0.10",
          "redis-coord", "127.0.0.6",
          "redis-cache", "127.0.0.7");

  static String address(String name) {
    return HOSTS.get(name);
  }

  static String host(String name) {
    return name + DOMAIN;
  }

  /**
   * Redis clients ask a DNS server through Netty instead of the JVM. This answers our names first,
   * as a hosts file would.
   */
  static void useForRedis() throws ReflectiveOperationException {
    var builder = DnsAddressResolverGroup.class.getDeclaredField("dnsResolverBuilder");
    builder.setAccessible(true);
    ((DnsNameResolverBuilder) builder.get(DefaultClientResources.DEFAULT_ADDRESS_RESOLVER_GROUP))
        .hostsFileEntriesResolver((host, types) ->
            host.endsWith(DOMAIN) && host.startsWith("redis-")
                ? at(host, HOSTS.get(host.substring(0, host.length() - DOMAIN.length())))
                : HostsFileEntriesResolver.DEFAULT.address(host, types));
  }

  /** Gateway's WebSocket client asks DNS too; this sends it to the JVM's names, given above. */
  static void useForGateway() throws ReflectiveOperationException {
    var resolver = TcpResources.class.getDeclaredField("defaultResolver");
    resolver.setAccessible(true);
    @SuppressWarnings("unchecked")
    var current = (AtomicReference<AddressResolverGroup<?>>) resolver.get(HttpResources.get());
    current.set(DefaultAddressResolverGroup.INSTANCE);
  }

  @Override
  public String name() {
    return "first-walk-cluster-names";
  }

  @Override
  public InetAddressResolver get(Configuration configuration) {
    var platform = configuration.builtinResolver();
    return new InetAddressResolver() {
      @Override
      public Stream<InetAddress> lookupByName(String host, LookupPolicy policy)
          throws UnknownHostException {
        if (!host.endsWith(DOMAIN)) return platform.lookupByName(host, policy);
        var own = HOSTS.get(host.substring(0, host.length() - DOMAIN.length()));
        if (own == null || (policy.characteristics() & LookupPolicy.IPV4) == 0)
          throw new UnknownHostException(host);
        return host.startsWith("redis-")
            ? Stream.of(at(host, own))
            : Stream.of(at(host, own), at(host, "127.0.0.1"));
      }

      @Override
      public String lookupByAddress(byte[] address) throws UnknownHostException {
        return platform.lookupByAddress(address);
      }
    };
  }

  private static InetAddress at(String host, String address) {
    try {
      return InetAddress.getByAddress(host, InetAddress.ofLiteral(address).getAddress());
    } catch (UnknownHostException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
