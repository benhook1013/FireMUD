package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.metrics.MicrometerCommandLatencyRecorder;
import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import net.firedevops.firemud.common.redis.CacheRedis;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(OutputCaptureExtension.class)
class RedisRoleAutoConfigurationTest {
  private static final String BOOT_REDIS =
      "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration";

  private final ApplicationContextRunner service =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(RedisRoleAutoConfiguration.class))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

  private final ApplicationContextRunner bothRoles =
      service
          .withUserConfiguration(BothRoles.class)
          .withPropertyValues(
              "firemud.redis.coord.host=coord.invalid", "firemud.redis.cache.host=cache.invalid");

  // Exercise Boot's actual import discovery and spring.factories filter, rather than manually
  // injecting the role auto-configuration or invoking the filter only as a unit.
  private final ApplicationContextRunner discoveredService =
      new ApplicationContextRunner()
          .withUserConfiguration(DiscoveredConfiguration.class)
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
          .withPropertyValues("firemud.database.enabled=false");

  @Test
  void discoveredRoleImportSuppressesAmbientClientsAndGauge() {
    discoveredService
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues("firemud.redis.cache.host=cache.invalid")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RedisRoleAutoConfiguration.class);
          assertThat(context.getBeansOfType(ClientResources.class)).hasSize(1);
          assertThat(context.getBeansOfType(RedisConnectionFactory.class))
              .containsOnlyKeys("cacheRedisConnectionFactory");
          assertThat(context.getBeansOfType(StringRedisTemplate.class))
              .containsOnlyKeys("cacheStringRedisTemplate");
          assertThat(context.getBeansOfType(RedisTemplate.class))
              .containsOnlyKeys("cacheRedisTemplate", "cacheStringRedisTemplate");
          assertThat(context)
              .doesNotHaveBean("redisUpGauge")
              .doesNotHaveBean(ReactiveStringRedisTemplate.class);
          assertThat(
                  context
                      .getBean(MeterRegistry.class)
                      .get("redis.up")
                      .tag("redis_role", "cache")
                      .gauge())
              .isNotNull();
        });
  }

  @Test
  void discoveredRoleImportDoesNotSatisfyUnqualifiedDependency() {
    discoveredService
        .withUserConfiguration(CacheRedisConfiguration.class, NamesNoRole.class)
        .withPropertyValues("firemud.redis.cache.host=cache.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .hasRootCauseInstanceOf(NoSuchBeanDefinitionException.class));
  }

  @Test
  void discoveredEndpointCollisionStopsEvenWithoutRoleImport() {
    discoveredService
        .withPropertyValues(
            "firemud.redis.coord.host=redis.invalid", "firemud.redis.cache.host=redis.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("are the same endpoint"));
  }

  @Test
  void discoveredDisabledLegacyClientHasNoBootFallback() {
    discoveredService
        .withPropertyValues("firemud.redis.enabled=false")
        .run(context ->
            assertThat(context).hasNotFailed().doesNotHaveBean(RedisConnectionFactory.class));
  }

  @Test
  void discoveredLegacyDefaultsKeepFiremudClientAndReactiveTemplates() {
    discoveredService
        .withPropertyValues("firemud.redis.host=legacy.invalid")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RedisConnectionFactory.class);
          var factory = context.getBean(LettuceConnectionFactory.class);
          assertThat(factory.getHostName()).isEqualTo("legacy.invalid");
          assertThat(context.getBean(StringRedisTemplate.class).getConnectionFactory())
              .isSameAs(factory);
          assertThat(context.getBean(ReactiveStringRedisTemplate.class).getConnectionFactory())
              .isSameAs(factory);
          assertThat(context).hasBean("redisUpGauge");
        });
  }

  @Test
  void discoveredExplicitBootLegacyClientStillWorksWithoutRoles() {
    discoveredService
        .withPropertyValues("firemud.redis.enabled=false", "spring.data.redis.host=gateway.invalid")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RedisConnectionFactory.class);
          assertThat(context.getBean(LettuceConnectionFactory.class).getHostName())
              .isEqualTo("gateway.invalid");
          assertThat(context).hasSingleBean(ReactiveStringRedisTemplate.class);
        });
  }

  @Test
  void discoveredExplicitBootPortStillWorksWithoutRoles() {
    discoveredService
        .withPropertyValues("firemud.redis.enabled=false", "spring.data.redis.port=16379")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RedisConnectionFactory.class);
          var factory = context.getBean(LettuceConnectionFactory.class);
          assertThat(factory.getHostName()).isEqualTo("localhost");
          assertThat(factory.getPort()).isEqualTo(16379);
          assertThat(context.getBean(ReactiveStringRedisTemplate.class).getConnectionFactory())
              .isSameAs(factory);
        });
  }

  @Test
  void discoveredExplicitBootPortCannotCoexistWithNamedRole() {
    discoveredService
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues(
            "firemud.redis.cache.host=cache.invalid", "spring.data.redis.port=16379")
        .run(context ->
            assertThat(context)
                .getFailure()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(
                    "Named FireMUD Redis roles cannot share a context with an ambient Redis connection factory"));
  }

  @Test
  void discoveredExplicitBootUrlStillWorksWithoutRoles() {
    discoveredService
        .withPropertyValues(
            "firemud.redis.enabled=false", "spring.data.redis.url=redis://url.invalid:6381/2")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RedisConnectionFactory.class);
          var factory = context.getBean(LettuceConnectionFactory.class);
          assertThat(factory.getHostName()).isEqualTo("url.invalid");
          assertThat(factory.getPort()).isEqualTo(6381);
          assertThat(factory.getDatabase()).isEqualTo(2);
          assertThat(context.getBean(ReactiveStringRedisTemplate.class).getConnectionFactory())
              .isSameAs(factory);
        });
  }

  @Test
  void discoveredExplicitBootUrlCannotCoexistWithNamedRole() {
    discoveredService
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues(
            "firemud.redis.cache.host=cache.invalid", "spring.data.redis.url=redis://url.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(
                    "Named FireMUD Redis roles cannot share a context with an ambient Redis connection factory"));
  }

  @ParameterizedTest
  @CsvSource({
    "sentinel,true",
    "sentinel,false",
    "cluster,true",
    "cluster,false",
    "masterreplica,true",
    "masterreplica,false"
  })
  void discoveredExplicitBootTopologyKeepsItsEndpoints(String topology, boolean indexed) {
    bootTopology(topology, indexed)
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RedisConnectionFactory.class);
          var factory = context.getBean(LettuceConnectionFactory.class);
          switch (topology) {
            case "sentinel" -> {
              var config = factory.getSentinelConfiguration();
              assertThat(config).isNotNull();
              assertThat(config.getMaster().getName()).isEqualTo("primary");
              assertThat(config.getSentinels())
                  .extracting(node -> node.getHost() + ":" + node.getPort())
                  .containsExactlyInAnyOrder("redis-a.invalid:26379", "redis-b.invalid:26380");
            }
            case "cluster" -> {
              var config = factory.getClusterConfiguration();
              assertThat(config).isNotNull();
              assertThat(config.getClusterNodes())
                  .extracting(node -> node.getHost() + ":" + node.getPort())
                  .containsExactlyInAnyOrder("redis-a.invalid:26379", "redis-b.invalid:26380");
            }
            case "masterreplica" -> {
              // Lettuce exposes sentinel/cluster configuration getters, but not static replicas.
              // Inspect the selected factory's configuration, without obtaining a connection.
              assertThat(ReflectionTestUtils.getField(factory, "configuration"))
                  .isInstanceOfSatisfying(
                      RedisStaticMasterReplicaConfiguration.class,
                      config ->
                          assertThat(config.getNodes())
                              .extracting(node -> node.getHostName() + ":" + node.getPort())
                              .containsExactly("redis-a.invalid:26379", "redis-b.invalid:26380"));
            }
            default -> throw new AssertionError("Unknown test topology");
          }
          assertThat(context.getBean(ReactiveStringRedisTemplate.class).getConnectionFactory())
              .isSameAs(factory);
        });
  }

  @ParameterizedTest
  @CsvSource({
    "sentinel,true",
    "sentinel,false",
    "cluster,true",
    "cluster,false",
    "masterreplica,true",
    "masterreplica,false"
  })
  void discoveredExplicitBootTopologyCannotCoexistWithNamedRole(String topology, boolean indexed) {
    bootTopology(topology, indexed)
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues("firemud.redis.cache.host=cache.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(
                    "Named FireMUD Redis roles cannot share a context with an ambient Redis connection factory"));
  }

  private ApplicationContextRunner bootTopology(String topology, boolean indexed) {
    var runner = discoveredService.withPropertyValues("firemud.redis.enabled=false");
    if ("sentinel".equals(topology)) {
      runner = runner.withPropertyValues("spring.data.redis.sentinel.master=primary");
    }
    String property = "spring.data.redis." + topology + ".nodes";
    return indexed
        ? runner.withPropertyValues(
            property + "[0]=redis-a.invalid:26379", property + "[1]=redis-b.invalid:26380")
        : runner.withPropertyValues(property + "=redis-a.invalid:26379,redis-b.invalid:26380");
  }

  @Test
  void discoveredMalformedBootClusterDoesNotFallBack() {
    discoveredService
        .withPropertyValues(
            "firemud.redis.enabled=false", "spring.data.redis.cluster.nodes=missing-port")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void discoveredIncompleteBootSentinelDoesNotFallBack() {
    discoveredService
        .withPropertyValues(
            "firemud.redis.enabled=false",
            "spring.data.redis.sentinel.nodes[0]=redis-a.invalid:26379")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void discoveredBootTuningWithoutEndpointDoesNotOptIn() {
    discoveredService
        .withPropertyValues(
            "firemud.redis.enabled=false",
            "spring.data.redis.database=2",
            "spring.data.redis.password=private-test",
            "spring.data.redis.timeout=1s",
            "spring.data.redis.sentinel.password=private-test",
            "spring.data.redis.cluster.max-redirects=2")
        .run(context ->
            assertThat(context).hasNotFailed().doesNotHaveBean(RedisConnectionFactory.class));
  }

  @Test
  void discoveredCustomNamedAmbientFactoryStillWorksWithoutRoles() {
    discoveredService
        .withBean(
            "customRedisConnectionFactory",
            RedisConnectionFactory.class,
            () -> new LettuceConnectionFactory("custom.invalid", 6379))
        .withUserConfiguration(UnqualifiedFactoryConsumer.class)
        .withPropertyValues(
            "firemud.redis.enabled=false", "spring.data.redis.repositories.enabled=false")
        .run(context -> {
          assertThat(context).hasNotFailed().hasBean("ambient");
          assertThat(context.getBeansOfType(RedisConnectionFactory.class))
              .containsOnlyKeys("customRedisConnectionFactory");
        });
  }

  @Test
  void discoveredCustomNamedAmbientFactoryCannotSatisfyUnqualifiedRoleDependency() {
    discoveredService
        .withUserConfiguration(
            CacheRedisConfiguration.class,
            CustomAmbientFactory.class,
            UnqualifiedFactoryConsumer.class)
        .withPropertyValues("firemud.redis.cache.host=cache.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(
                    "Named FireMUD Redis roles cannot share a context with an ambient Redis connection factory"));
  }

  @Test
  void discoveredExplicitBootClientCannotCoexistWithNamedRole() {
    discoveredService
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues(
            "firemud.redis.cache.host=cache.invalid", "spring.data.redis.host=gateway.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(
                    "Named FireMUD Redis roles cannot share a context with an ambient Redis connection factory"));
  }

  @Configuration(proxyBeanMethods = false)
  @EnableAutoConfiguration(
      excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "net.firedevops.firemud.common.config.CommonAutoConfiguration",
        "net.firedevops.firemud.common.config.CommonCoreAutoConfiguration",
        "net.firedevops.firemud.common.config.CommonGrpcRequestBoundsAutoConfiguration"
      })
  static class DiscoveredConfiguration {}

  @Test
  void eachRoleGetsItsOwnClientEndpointAndCredentials() {
    bothRoles
        .withPropertyValues(
            "firemud.redis.coord.port=6380",
            "firemud.redis.coord.username=coord-user",
            "firemud.redis.coord.password=coord-password",
            "firemud.redis.coord.use-ssl=true",
            "firemud.redis.cache.database=3")
        .run(context -> {
          var clients = context.getBean(RoleClients.class);
          var coordination = (LettuceConnectionFactory) clients.coordination();
          var cache = (LettuceConnectionFactory) clients.cache();

          assertThat(coordination.getStandaloneConfiguration())
              .returns("coord.invalid", server -> server.getHostName())
              .returns(6380, server -> server.getPort())
              .returns("coord-user", server -> server.getUsername());
          assertThat(coordination.getStandaloneConfiguration().getPassword().get())
              .isEqualTo("coord-password".toCharArray());
          assertThat(coordination.getClientConfiguration().isUseSsl()).isTrue();
          assertThat(coordination.getClientConfiguration().getVerifyMode())
              .isEqualTo(SslVerifyMode.FULL);
          assertThat(
                  coordination
                      .getClientConfiguration()
                      .getClientResources()
                      .orElseThrow()
                      .commandLatencyRecorder())
              .isInstanceOf(MicrometerCommandLatencyRecorder.class);

          assertThat(cache.getStandaloneConfiguration())
              .returns("cache.invalid", server -> server.getHostName())
              .returns(6379, server -> server.getPort())
              .returns(3, server -> server.getDatabase())
              .returns(null, server -> server.getUsername());
          assertThat(cache.getStandaloneConfiguration().getPassword().isPresent()).isFalse();
          assertThat(cache.getClientConfiguration().isUseSsl()).isFalse();

          assertThat(clients.coordinationObjects().getConnectionFactory()).isSameAs(coordination);
          assertThat(clients.coordinationStrings().getConnectionFactory()).isSameAs(coordination);
          assertThat(clients.cacheObjects().getConnectionFactory()).isSameAs(cache);
          assertThat(clients.cacheStrings().getConnectionFactory()).isSameAs(cache);
        });
  }

  @Test
  void aUrlReplacesTheOtherEndpointSettings() {
    bothRoles
        .withPropertyValues(
            "firemud.redis.coord.url=rediss://url-user:url-password@url.invalid:6390/2")
        .run(context -> {
          var coordination =
              (LettuceConnectionFactory) context.getBean(RoleClients.class).coordination();
          assertThat(coordination.getStandaloneConfiguration())
              .returns("url.invalid", server -> server.getHostName())
              .returns(6390, server -> server.getPort())
              .returns(2, server -> server.getDatabase())
              .returns("url-user", server -> server.getUsername());
          assertThat(coordination.getStandaloneConfiguration().getPassword().get())
              .isEqualTo("url-password".toCharArray());
          assertThat(coordination.getClientConfiguration().isUseSsl()).isTrue();
          assertThat(coordination.getClientConfiguration().getVerifyMode())
              .isEqualTo(SslVerifyMode.FULL);
        });
  }

  @Test
  void eachRoleHasItsOwnGaugeAndHealthCheck() {
    bothRoles.run(context -> {
      assertThat(context.getBeansOfType(HealthIndicator.class))
          .containsOnlyKeys("coordinationRedisHealthIndicator", "cacheRedisHealthIndicator");
      var registry = context.getBean(MeterRegistry.class);
      assertThat(registry.get("redis.up").tag("redis_role", "coordination").gauge()).isNotNull();
      assertThat(registry.get("redis.up").tag("redis_role", "cache").gauge()).isNotNull();
    });
  }

  @Test
  void aServiceGetsOnlyTheRolesItImports() {
    service
        .withUserConfiguration(CacheRedisConfiguration.class)
        .withPropertyValues("firemud.redis.cache.host=cache.invalid")
        .run(context ->
            assertThat(context.getBeansOfType(RedisConnectionFactory.class))
                .containsOnlyKeys("cacheRedisConnectionFactory"));
    service.run(context ->
        assertThat(context).hasNotFailed().doesNotHaveBean(RedisConnectionFactory.class));
  }

  @Test
  void anInjectionPointThatNamesNoRoleStopsStartup() {
    service
        .withUserConfiguration(CacheRedisConfiguration.class, NamesNoRole.class)
        .withPropertyValues("firemud.redis.cache.host=cache.invalid")
        .run(context ->
            assertThat(context)
                .getFailure()
                .hasRootCauseInstanceOf(NoSuchBeanDefinitionException.class));
  }

  @Test
  void anImportedRoleNeedsAnEndpoint() {
    service
        .withUserConfiguration(CoordinationRedisConfiguration.class)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("FIREMUD_REDIS_COORD_HOST"));
  }

  @ParameterizedTest
  @CsvSource({
    "firemud.redis.coord.host=redis, firemud.redis.cache.host=redis",
    "firemud.redis.coord.host=redis.internal, firemud.redis.cache.host=REDIS.internal.",
    "firemud.redis.coord.host=127.0.0.1, firemud.redis.cache.host=localhost",
    "firemud.redis.coord.host=redis, firemud.redis.cache.url=redis://user:secret@redis:6379/5"
  })
  void oneEndpointForBothRolesStopsStartupEvenWhenTheServiceUsesNeither(
      String coordination, String cache) {
    service
        .withPropertyValues(
            coordination, cache, "firemud.redis.coord.database=1", "firemud.redis.cache.database=2")
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("are the same endpoint")
                .hasMessageNotContaining("secret"));
  }

  @Test
  void twoPortsOnOneHostAreSeparateProcesses() {
    service
        .withPropertyValues(
            "firemud.redis.coord.host=localhost",
            "firemud.redis.cache.host=localhost",
            "firemud.redis.cache.port=6380")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void aLabelledTestEnvironmentMayShareOneEndpointAndSaysSo(CapturedOutput output) {
    service
        .withUserConfiguration(BothRoles.class)
        .withPropertyValues(
            "firemud.redis.coord.host=localhost",
            "firemud.redis.cache.host=localhost",
            "firemud.redis.ephemeral-test-shared-endpoint=true")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(output)
              .contains(
                  "Coordination Redis (localhost:6379) and Cache/Rate-Limit Redis (localhost:6379)")
              .contains("proves nothing about Redis role isolation");
        });
  }

  @Test
  void aSharingExceptionAlsoWarnsForDistinctForwardedPorts(CapturedOutput output) {
    service
        .withPropertyValues(
            "firemud.redis.coord.url=redis://:private-coord@localhost:6379",
            "firemud.redis.cache.url=redis://:private-cache@localhost:6380",
            "firemud.redis.ephemeral-test-shared-endpoint=true")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(output)
              .contains(
                  "Coordination Redis (localhost:6379) and Cache/Rate-Limit Redis (localhost:6380)")
              .contains("proves nothing about Redis role isolation")
              .doesNotContain("private-coord", "private-cache");
        });
  }

  @Test
  void bootsOwnRedisClientStaysOutUnlessTheApplicationConfiguresIt() {
    var candidates = new String[] {BOOT_REDIS, null, "org.example.OtherAutoConfiguration"};
    var filter = new BootRedisAutoConfigurationFilter();

    filter.setEnvironment(new MockEnvironment());
    assertThat(filter.match(candidates, null)).containsExactly(false, true, true);

    filter.setEnvironment(new MockEnvironment().withProperty("spring.data.redis.host", "cache"));
    assertThat(filter.match(candidates, null)).containsExactly(true, true, true);

    filter.setEnvironment(new MockEnvironment().withProperty("spring.data.redis.port", "16379"));
    assertThat(filter.match(candidates, null)).containsExactly(true, true, true);

    filter.setEnvironment(
        new MockEnvironment().withProperty("spring.data.redis.url", "redis://cache:6379"));
    assertThat(filter.match(candidates, null)).containsExactly(true, true, true);

    // An incomplete explicit sentinel topology must opt in so Boot can reject it.
    filter.setEnvironment(
        new MockEnvironment().withProperty("spring.data.redis.sentinel.master", "primary"));
    assertThat(filter.match(candidates, null)).containsExactly(true, true, true);

    filter.setEnvironment(
        new MockEnvironment()
            .withProperty("spring.data.redis.sentinel.password", "private-test")
            .withProperty("spring.data.redis.cluster.max-redirects", "2")
            .withProperty("spring.data.redis.database", "2"));
    assertThat(filter.match(candidates, null)).containsExactly(false, true, true);
  }

  @Test
  void environmentVariablesReachTheirRole() {
    var environment =
        Map.<String, Object>of(
            "FIREMUD_REDIS_COORD_HOST", "coord.invalid",
            "FIREMUD_REDIS_COORD_USE_SSL", "true",
            "FIREMUD_REDIS_CACHE_HOST", "cache.invalid",
            "FIREMUD_REDIS_CACHE_VERIFY_PEER", "false");
    service
        .withInitializer(context ->
            context
                .getEnvironment()
                .getPropertySources()
                .addFirst(
                    new SystemEnvironmentPropertySource("test-systemEnvironment", environment)))
        .run(context -> {
          var properties = context.getBean(RedisProperties.class);
          assertThat(properties.getCoord().getHost()).isEqualTo("coord.invalid");
          assertThat(properties.getCoord().isUseSsl()).isTrue();
          assertThat(properties.getCache().getHost()).isEqualTo("cache.invalid");
          assertThat(properties.getCache().isUseSsl()).isFalse();
          assertThat(properties.getCache().isVerifyPeer()).isFalse();
        });
  }

  record RoleClients(
      RedisConnectionFactory coordination,
      RedisTemplate<String, Object> coordinationObjects,
      StringRedisTemplate coordinationStrings,
      RedisConnectionFactory cache,
      RedisTemplate<String, Object> cacheObjects,
      StringRedisTemplate cacheStrings) {}

  @Configuration(proxyBeanMethods = false)
  @Import({CoordinationRedisConfiguration.class, CacheRedisConfiguration.class})
  static class BothRoles {
    @Bean
    RoleClients roleClients(
        @CoordinationRedis RedisConnectionFactory coordination,
        @CoordinationRedis RedisTemplate<String, Object> coordinationObjects,
        @CoordinationRedis StringRedisTemplate coordinationStrings,
        @CacheRedis RedisConnectionFactory cache,
        @CacheRedis RedisTemplate<String, Object> cacheObjects,
        @CacheRedis StringRedisTemplate cacheStrings) {
      return new RoleClients(
          coordination,
          coordinationObjects,
          coordinationStrings,
          cache,
          cacheObjects,
          cacheStrings);
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class CustomAmbientFactory {
    @Bean
    @Lazy
    RedisConnectionFactory customRedisConnectionFactory() {
      // The postprocessor must reject the declared type without creating a Redis client.
      throw new AssertionError("Ambient factory must not be instantiated");
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class UnqualifiedFactoryConsumer {
    @Bean
    String ambient(RedisConnectionFactory factory) {
      return factory.toString();
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class NamesNoRole {
    @Bean
    String ambient(StringRedisTemplate redisTemplate) {
      return redisTemplate.toString();
    }
  }
}
