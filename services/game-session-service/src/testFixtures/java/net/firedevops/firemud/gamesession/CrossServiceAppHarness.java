package net.firedevops.firemud.gamesession;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.firedevops.firemud.automationscripting.v1.ObserveRuntimeTickProgressResponse;
import net.firedevops.firemud.automationscripting.v1.TriggerScriptEventResponse;
import net.firedevops.firemud.cache.LookCacheService;
import net.firedevops.firemud.cache.ScreenBufferService;
import net.firedevops.firemud.common.conflict.ConflictTracker;
import net.firedevops.firemud.common.settings.ScopedSettingsSnapshot;
import net.firedevops.firemud.common.settings.SharedSettingsAuthorityReader;
import net.firedevops.firemud.gamesession.client.AutomationScriptingClient;
import net.firedevops.firemud.gamesession.client.ModerationPolicyClient;
import net.firedevops.firemud.gamesession.command.text.GameplayWorldCatalog;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence;
import net.firedevops.firemud.gamesession.dto.GameInstanceDto;
import net.firedevops.firemud.gamesession.dto.StartSessionRequest;
import net.firedevops.firemud.gamesession.service.GameInstanceService;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerAuthorityService;
import net.firedevops.firemud.gamesession.service.RunOwnedInitialLaunchResult;
import net.firedevops.firemud.gamesession.support.TestGameplayWorldCatalogs;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.test.util.TestSocketUtils;

/** Shared bootstrap helpers for nested cross-service Spring application contexts in tests. */
public final class CrossServiceAppHarness {
  private static final String CROSS_SERVICE_TEST_JWT_SECRET =
      "stub-secret-key-for-tests-1234567890";

  private CrossServiceAppHarness() {}

  public static GameLogicHolder startGameLogic(
      String worldEndpoint, String entityEndpoint, String socialEndpoint) {
    return startGameLogic(
        TestSocketUtils.findAvailableTcpPort(),
        worldEndpoint,
        entityEndpoint,
        socialEndpoint,
        props -> {},
        new Class<?>[0]);
  }

  public static GameLogicHolder startGameLogic(
      int grpcPort, String worldEndpoint, String entityEndpoint, String socialEndpoint) {
    return startGameLogic(
        grpcPort, worldEndpoint, entityEndpoint, socialEndpoint, props -> {}, new Class<?>[0]);
  }

  public static GameLogicHolder startGameLogic(
      int grpcPort,
      String worldEndpoint,
      String entityEndpoint,
      String socialEndpoint,
      Consumer<Map<String, Object>> customizer,
      Class<?>... extraConfigClasses) {
    Map<String, Object> props = new LinkedHashMap<>();
    props.put("spring.profiles.active", "test");
    props.put("spring.application.name", "game-logic-service");
    props.put("server.port", "0");
    props.put("spring.grpc.server.port", String.valueOf(grpcPort));
    props.put("firemud.grpc.plaintext", "true");
    props.put("firemud.auth.jwt-secret", CROSS_SERVICE_TEST_JWT_SECRET);
    props.put("firemud.database.enabled", "false");
    props.put("otel.endpoint", "disabled");
    props.put("firemud.services.worldManagementService", worldEndpoint);
    props.put("firemud.services.entityManagementService", entityEndpoint);
    if (socialEndpoint != null) {
      props.put("firemud.services.socialGroupsService", socialEndpoint);
    }
    customizer.accept(props);

    ConfigurableApplicationContext context =
        new SpringApplicationBuilder(
                applicationClasses(
                    net.firedevops.firemud.gamelogic.GameLogicServiceApplication.class,
                    extraConfigClasses))
            .run(toCommandLineArgs(props));
    int boundGrpcPort = context.getBean(GrpcServerLifecycle.class).getPort();
    int boundHttpPort =
        Objects.requireNonNull(((WebServerApplicationContext) context).getWebServer()).getPort();
    Consumer<Map<String, Object>> restartCustomizer =
        restartProps -> {
          customizer.accept(restartProps);
          restartProps.put("server.port", String.valueOf(boundHttpPort));
          restartProps.put("spring.grpc.server.port", String.valueOf(boundGrpcPort));
        };
    return new GameLogicHolder(
        context,
        boundGrpcPort,
        boundHttpPort,
        worldEndpoint,
        entityEndpoint,
        socialEndpoint,
        () ->
            startGameLogic(
                boundGrpcPort,
                worldEndpoint,
                entityEndpoint,
                socialEndpoint,
                restartCustomizer,
                extraConfigClasses));
  }

  public static GameSessionHolder startGameSession(
      int gameLogicPort, int accountPort, Consumer<Map<String, Object>> customizer) {
    return startGameSession(gameLogicPort, accountPort, customizer, new Class<?>[0]);
  }

  public static GameSessionHolder startGameSession(
      int gameLogicPort,
      int accountPort,
      Consumer<Map<String, Object>> customizer,
      Class<?>... extraConfigClasses) {
    Map<String, Object> props = new LinkedHashMap<>();
    props.put("spring.profiles.active", "test");
    props.put("spring.application.name", "game-session-service");
    props.put("server.port", "0");
    props.put("spring.grpc.server.port", "0");
    props.put("spring.main.allow-bean-definition-overriding", "true");
    props.put("spring.flyway.enabled", "true");
    props.put("spring.flyway.placeholders.serviceSchema", "public");
    props.put(
        "spring.flyway.locations",
        "filesystem:"
            + gameSessionMigrationDir()
            + ",filesystem:"
            + resolveModuleMigrationDir("common-saga").resolve("saga"));
    props.put(
        "spring.autoconfigure.exclude",
        "org.springframework.boot.grpc.server.autoconfigure.health.GrpcServerHealthAutoConfiguration");
    props.put("firemud.services.gameLogicService", "localhost:" + gameLogicPort);
    props.put("firemud.services.accountService", "localhost:" + accountPort);
    props.put("firemud.grpc.plaintext", "true");
    props.put("firemud.auth.jwt-secret", CROSS_SERVICE_TEST_JWT_SECRET);
    props.put("otel.endpoint", "disabled");
    customizer.accept(props);

    ConfigurableApplicationContext context =
        new SpringApplicationBuilder(
                applicationClasses(
                    GameSessionServiceApplication.class,
                    combineConfigs(GameSessionTestOverrides.class, extraConfigClasses)))
            .run(toCommandLineArgs(props));
    int port =
        Objects.requireNonNull(((WebServerApplicationContext) context).getWebServer()).getPort();
    return new GameSessionHolder(context, port);
  }

  private static Class<?>[] applicationClasses(Class<?> primary, Class<?>... extras) {
    List<Class<?>> classes = new ArrayList<>();
    classes.add(primary);
    classes.addAll(Arrays.asList(extras));
    return classes.toArray(Class<?>[]::new);
  }

  private static Class<?>[] combineConfigs(Class<?> first, Class<?>... extras) {
    List<Class<?>> classes = new ArrayList<>();
    classes.add(first);
    classes.addAll(Arrays.asList(extras));
    return classes.toArray(Class<?>[]::new);
  }

  private static String[] toCommandLineArgs(Map<String, Object> props) {
    return props.entrySet().stream()
        .flatMap(entry -> Stream.of("--" + entry.getKey() + "=" + String.valueOf(entry.getValue())))
        .toArray(String[]::new);
  }

  private static String gameSessionMigrationDir() {
    return resolveModuleMigrationDir("game-session-service").toString();
  }

  private static Path resolveModuleMigrationDir(String moduleName) {
    Path current = Path.of("").toAbsolutePath().normalize();
    while (current != null) {
      Path candidate =
          current
              .resolve("services")
              .resolve(moduleName)
              .resolve("src/main/resources/db/migration");
      if (candidate.toFile().exists()) {
        return candidate;
      }
      current = current.getParent();
    }
    throw new IllegalStateException("Could not resolve migration directory for " + moduleName);
  }

  @TestConfiguration
  public static class GameSessionTestOverrides {
    @Bean
    @Primary
    ConflictTracker conflictTracker() {
      return key -> {};
    }

    @Bean
    @Primary
    ModerationPolicyClient moderationPolicyClient() {
      ModerationPolicyClient client = org.mockito.Mockito.mock(ModerationPolicyClient.class);
      org.mockito.Mockito.when(
              client.evaluateGameplayAdmission(
                  org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
          .thenReturn(
              net.firedevops.firemud.loggingadmin.v1.EvaluateModerationPolicyResponse.newBuilder()
                  .setAllowed(true)
                  .build());
      return client;
    }

    @Bean
    @Primary
    SharedSettingsAuthorityReader sharedSettingsAuthorityReader() {
      return (tenantId, gameInstanceId) -> ScopedSettingsSnapshot.empty();
    }

    @Bean
    @Primary
    AutomationScriptingClient automationScriptingClient() {
      AutomationScriptingClient client = org.mockito.Mockito.mock(AutomationScriptingClient.class);
      org.mockito.Mockito.when(client.triggerScriptEvent(org.mockito.ArgumentMatchers.any()))
          .thenReturn(TriggerScriptEventResponse.newBuilder().build());
      org.mockito.Mockito.when(
              client.observeRuntimeTickProgress(org.mockito.ArgumentMatchers.any()))
          .thenReturn(ObserveRuntimeTickProgressResponse.newBuilder().build());
      return client;
    }

    @Bean
    @Primary
    LookCacheService lookCacheService() {
      return new LookCacheService() {
        @Override
        public void cache(
            long tenantId,
            long sessionId,
            String roomId,
            String renderedText,
            String protocolText) {}

        @Override
        public java.util.Optional<CachedLook> get(long tenantId, long sessionId) {
          return java.util.Optional.empty();
        }
      };
    }

    @Bean
    @Primary
    ScreenBufferService screenBufferService() {
      return new ScreenBufferService() {
        private final Map<String, BufferedScreen> buffers = new ConcurrentHashMap<>();

        @Override
        public void append(
            long tenantId,
            long gameInstanceId,
            long characterId,
            java.util.List<BufferedEntry> entries) {
          java.util.List<BufferedEntry> filtered =
              entries == null
                  ? java.util.List.of()
                  : entries.stream().filter(entry -> !entry.text().isBlank()).toList();
          if (filtered.isEmpty()) {
            return;
          }
          String key = tenantId + ":" + gameInstanceId + ":" + characterId;
          BufferedScreen previous = buffers.get(key);
          java.util.List<BufferedEntry> combined = new java.util.ArrayList<>();
          if (previous != null) {
            combined.addAll(previous.entries());
          }
          combined.addAll(filtered);
          int messages = combined.size();
          int lines = combined.stream().mapToInt(BufferedEntry::lineCount).sum();
          buffers.put(
              key, new BufferedScreen(combined, messages, lines, System.currentTimeMillis()));
        }

        @Override
        public void replace(
            long tenantId,
            long gameInstanceId,
            long characterId,
            java.util.List<BufferedEntry> entries) {
          String key = tenantId + ":" + gameInstanceId + ":" + characterId;
          java.util.List<BufferedEntry> filtered =
              entries == null
                  ? java.util.List.of()
                  : entries.stream().filter(entry -> !entry.text().isBlank()).toList();
          if (filtered.isEmpty()) {
            buffers.remove(key);
            return;
          }
          int lines = filtered.stream().mapToInt(BufferedEntry::lineCount).sum();
          buffers.put(
              key,
              new BufferedScreen(filtered, filtered.size(), lines, System.currentTimeMillis()));
        }

        @Override
        public Optional<BufferedScreen> get(long tenantId, long gameInstanceId, long characterId) {
          return Optional.ofNullable(
              buffers.get(tenantId + ":" + gameInstanceId + ":" + characterId));
        }

        @Override
        public void clear(long tenantId, long gameInstanceId, long characterId) {
          buffers.remove(tenantId + ":" + gameInstanceId + ":" + characterId);
        }
      };
    }

    @Bean
    @ConditionalOnProperty(
        name = "firemud.database.enabled",
        havingValue = "false",
        matchIfMissing = true)
    // Replace the scanned service before eager singleton creation in database-free tests.
    static BeanDefinitionRegistryPostProcessor disabledDatabaseGameInstanceServiceStub() {
      return new BeanDefinitionRegistryPostProcessor() {
        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
          if (registry.containsBeanDefinition("gameInstanceServiceImpl")) {
            registry.removeBeanDefinition("gameInstanceServiceImpl");
          }
          RootBeanDefinition stub = new RootBeanDefinition(GameInstanceService.class);
          stub.setInstanceSupplier(GameSessionTestOverrides::stubGameInstanceService);
          stub.setPrimary(true);
          registry.registerBeanDefinition("gameInstanceServiceImpl", stub);
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {}
      };
    }

    @Bean(name = "crossServiceTestGameInstanceService")
    @Primary
    @ConditionalOnProperty(name = "firemud.database.enabled", havingValue = "true")
    GameInstanceService gameInstanceService(
        @Qualifier("gameInstanceServiceImpl") GameInstanceService actualGameInstanceService) {
      GameInstanceService stubGameInstanceService = stubGameInstanceService();
      return new GameInstanceService() {
        @Override
        public GameInstanceDto startSession(
            StartSessionRequest request, boolean replaceExistingFirst) {
          return stubGameInstanceService.startSession(request, replaceExistingFirst);
        }

        @Override
        public GameInstanceDto stopSession(long sessionId) {
          return stubGameInstanceService.stopSession(sessionId);
        }

        @Override
        public GameInstanceDto restartSession(long sessionId) {
          return stubGameInstanceService.restartSession(sessionId);
        }

        @Override
        public RunOwnedInitialLaunchResult startRunOwnedInitialLaunch(
            StartSessionRequest request, RunOwnedInitialAdmissionLaunchEvidence launchEvidence) {
          return actualGameInstanceService.startRunOwnedInitialLaunch(request, launchEvidence);
        }
      };
    }

    private static GameInstanceService stubGameInstanceService() {
      return new GameInstanceService() {
        @Override
        public GameInstanceDto startSession(
            StartSessionRequest request, boolean replaceExistingFirst) {
          return new GameInstanceDto(
              -1L,
              request.tenantId(),
              "stub-template-" + request.gameTemplateId(),
              null,
              request.gameTemplateId(),
              null,
              null,
              null,
              null,
              null,
              request.ownerAccountId(),
              "RUNNING");
        }

        @Override
        public GameInstanceDto stopSession(long sessionId) {
          return new GameInstanceDto(
              sessionId, 0L, "stub", null, null, null, null, null, null, null, 0L, "STOPPED");
        }

        @Override
        public GameInstanceDto restartSession(long sessionId) {
          return new GameInstanceDto(
              sessionId, 0L, "stub", null, null, null, null, null, null, null, 0L, "RUNNING");
        }

        @Override
        public RunOwnedInitialLaunchResult startRunOwnedInitialLaunch(
            StartSessionRequest request, RunOwnedInitialAdmissionLaunchEvidence launchEvidence) {
          throw new IllegalStateException(
              "run-owned launch requires a database-enabled test context");
        }
      };
    }
  }

  /** Test-only catalog authority for the default demo cross-service transport fixture. */
  @TestConfiguration
  public static class DefaultDemoCatalogTestOverrides {
    @Bean
    @Primary
    TestGameplayWorldCatalogs.MutableDefaultDemoCatalog defaultDemoCatalogFixture(
        GameplayAdmissionPointerAuthorityService pointerAuthority) {
      return new TestGameplayWorldCatalogs.MutableDefaultDemoCatalog(pointerAuthority);
    }

    @Bean
    @Primary
    GameplayWorldCatalog defaultDemoTestGameplayWorldCatalog(
        TestGameplayWorldCatalogs.MutableDefaultDemoCatalog fixture) {
      return fixture.catalog();
    }
  }

  public static final class GameLogicHolder {
    private final ConfigurableApplicationContext context;
    private final int grpcPort;
    private final int httpPort;
    private final String worldEndpoint;
    private final String entityEndpoint;
    private final String socialEndpoint;
    private final Supplier<GameLogicHolder> restartAction;

    GameLogicHolder(
        ConfigurableApplicationContext context,
        int grpcPort,
        int httpPort,
        String worldEndpoint,
        String entityEndpoint,
        String socialEndpoint,
        Supplier<GameLogicHolder> restartAction) {
      this.context = context;
      this.grpcPort = grpcPort;
      this.httpPort = httpPort;
      this.worldEndpoint = worldEndpoint;
      this.entityEndpoint = entityEndpoint;
      this.socialEndpoint = socialEndpoint;
      this.restartAction = restartAction;
    }

    public int grpcPort() {
      return grpcPort;
    }

    public int httpPort() {
      return httpPort;
    }

    public GameLogicHolder restart() {
      context.close();
      return restartAction.get();
    }

    public void close() {
      context.close();
    }
  }

  public static class GameSessionHolder {
    private final ConfigurableApplicationContext context;
    private final int port;

    GameSessionHolder(ConfigurableApplicationContext context, int port) {
      this.context = context;
      this.port = port;
    }

    public int port() {
      return port;
    }

    public <T> T bean(Class<T> type) {
      return context.getBean(type);
    }

    public <T> T bean(String name, Class<T> type) {
      return context.getBean(name, type);
    }

    public <T> Collection<T> beans(Class<T> type) {
      return context.getBeansOfType(type).values();
    }

    public void close() {
      context.close();
    }
  }
}
