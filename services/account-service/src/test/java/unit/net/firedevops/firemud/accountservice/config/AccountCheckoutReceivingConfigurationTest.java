package net.firedevops.firemud.accountservice.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.controller.AccountHostingFirstInvoiceController;
import net.firedevops.firemud.accountservice.controller.AccountHostingFirstInvoiceWebhookController;
import net.firedevops.firemud.accountservice.service.impl.AccountControlUiAuthenticationGrpcService;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksTrustedSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

class AccountCheckoutReceivingConfigurationTest {
  @TempDir Path keys;

  private final ApplicationContextRunner context =
      new ApplicationContextRunner()
          .withUserConfiguration(AccountCheckoutReceivingConfiguration.class);

  @Test
  void defaultAndUnqualifiedSelectionRegisterNoReceivingOrSourceGraph() {
    context.run(ctx -> {
      assertThat(ctx).hasNotFailed();
      assertThat(ctx).doesNotHaveBean(AccountHostingFirstInvoiceController.class);
      assertThat(ctx).doesNotHaveBean(AccountHostingFirstInvoiceWebhookController.class);
      assertThat(ctx).doesNotHaveBean(AccountControlUiAuthenticationGrpcService.class);
      assertThat(ctx).doesNotHaveBean(AccountJwtJwksTrustedSource.class);
      assertThat(ctx).doesNotHaveBean(AccountControlUiActorService.class);
    });
    context
        .withPropertyValues("spring.profiles.active=isolated-checkout-receiving")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();
          assertThat(ctx).doesNotHaveBean(AccountHostingFirstInvoiceController.class);
          assertThat(ctx).doesNotHaveBean(AccountHostingFirstInvoiceWebhookController.class);
          assertThat(ctx).doesNotHaveBean(AccountControlUiAuthenticationGrpcService.class);
        });
    context
        .withPropertyValues("firemud.account.checkout-receiving.enabled=true")
        .run(ctx -> {
          assertThat(ctx).hasNotFailed();
          assertThat(ctx).doesNotHaveBean(AccountControlUiAuthenticationGrpcService.class);
        });
  }

  @Test
  void productionProfilesNeverRegisterTheIsolatedAuthenticationReceiver() throws Exception {
    var config = new AccountCheckoutReceivingConfiguration();
    var environment =
        new MockEnvironment()
            .withProperty("firemud.grpc.workload-namespace", "test")
            .withProperty(
                "firemud.account.checkout-receiving.private-signer-root",
                Files.createDirectory(keys.resolve("profile-private")).toString())
            .withProperty(
                "firemud.account.checkout-receiving.public-signer-root",
                Files.createDirectory(keys.resolve("profile-public")).toString())
            .withProperty(
                "firemud.account.checkout-receiving.control-ui-keyring-root",
                Files.createDirectory(keys.resolve("profile-custody")).toString());
    environment.setActiveProfiles("isolated-checkout-receiving");
    assertThat(config.accountCheckoutReceivingProperties(environment)).isNotNull();
    for (String profile : java.util.List.of("prod", "production")) {
      context
          .withPropertyValues(
              "spring.profiles.active=" + profile,
              "firemud.account.checkout-receiving.enabled=true")
          .run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(AccountControlUiAuthenticationGrpcService.class);
          });
      environment.setActiveProfiles(profile, "isolated-checkout-receiving");
      assertThatThrownBy(() -> config.accountCheckoutReceivingProperties(environment))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Checkout receiving is restricted to isolated inputs");
    }
  }

  @Test
  void checkoutAndGameplayUseSeparatePhysicalKeyringRoots() throws Exception {
    var config = new AccountCheckoutReceivingConfiguration();
    Path custody = Files.createDirectory(keys.resolve("checkout-custody"));
    Path encryption = Files.createDirectory(custody.resolve("encryption"));
    Path gameplay = Files.createDirectory(keys.resolve("gameplay-custody"));
    var environment =
        new MockEnvironment()
            .withProperty("firemud.grpc.workload-namespace", "test")
            .withProperty(
                "firemud.account.checkout-receiving.private-signer-root",
                Files.createDirectory(keys.resolve("checkout-private")).toString())
            .withProperty(
                "firemud.account.checkout-receiving.public-signer-root",
                Files.createDirectory(keys.resolve("checkout-public")).toString())
            .withProperty(
                "firemud.account.checkout-receiving.control-ui-keyring-root", custody.toString())
            .withProperty("firemud.account.response-envelope.keyring-path", gameplay.toString());
    assertThat(config.accountCheckoutReceivingProperties(environment).controlUiKeyringRoot())
        .isEqualTo(custody.toRealPath());
    environment.setProperty(
        "firemud.account.response-envelope.keyring-path", encryption.toString());
    assertThatThrownBy(() -> config.accountCheckoutReceivingProperties(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Dedicated control-ui custody must remain separate");
  }

  @Test
  void isolatedCheckoutGuardRegistersOnceWithNarrowOrDefaultSharedPaths() {
    var interceptor =
        org.mockito.Mockito.mock(
            net.firedevops.firemud.common.security.HttpJwtAuthInterceptor.class);
    var properties = new net.firedevops.firemud.common.security.HttpAuthProperties();
    for (var paths :
        java.util.List.of(java.util.List.of("/accounts/**"), java.util.List.of("/**"))) {
      properties.setIncludePathPatterns(paths);
      class TestInterceptorRegistry
          extends org.springframework.web.servlet.config.annotation.InterceptorRegistry {
        java.util.List<Object> entries() {
          return getInterceptors();
        }
      }
      var registry = new TestInterceptorRegistry();
      new AccountCheckoutReceivingConfiguration()
          .firemudHttpAuthWebMvcConfigurer(interceptor, properties)
          .addInterceptors(registry);
      assertThat(registry.entries()).hasSize(1);
      var mapping =
          (org.springframework.web.servlet.handler.MappedInterceptor) registry.entries().getFirst();
      for (String path :
          java.util.List.of(
              "/auth/login",
              "/billing/hosting/subscriptions/test/first-invoice",
              "/billing/hosting/subscriptions/test/first-invoice/reauthenticate",
              "/billing/hosting/subscriptions/test/first-invoice/confirm",
              "/billing/hosting/subscriptions/test/first-invoice/renew",
              "/billing/hosting/webhook",
              "/accounts/me")) {
        assertThat(matches(mapping, path)).as(path).isTrue();
      }
      assertThat(matches(mapping, "/auth/player-bootstrap")).isEqualTo(paths.contains("/**"));
      assertThat(mapping.getInterceptor()).isSameAs(interceptor);
    }
  }

  private static boolean matches(
      org.springframework.web.servlet.handler.MappedInterceptor mapping, String path) {
    var request = new org.springframework.mock.web.MockHttpServletRequest("POST", path);
    org.springframework.web.util.ServletRequestPathUtils.parseAndCache(request);
    return mapping.matches(request);
  }

  @Test
  void checkoutGrpcInterceptorHonorsTheSharedSettingBeforeBeanCreation() {
    var common =
        context.withPropertyValues(
            "spring.profiles.active=isolated-checkout-receiving",
            "firemud.account.checkout-receiving.enabled=true");
    assertCheckoutGrpcInterceptorDefinition(common, true);
    assertCheckoutGrpcInterceptorDefinition(
        common.withPropertyValues("firemud.auth.grpc.interceptor-enabled=false"), false);
  }

  private static void assertCheckoutGrpcInterceptorDefinition(
      ApplicationContextRunner runner, boolean expected) {
    var definition = new AtomicReference<Boolean>();
    runner
        .withInitializer(ctx ->
            ctx.addBeanFactoryPostProcessor(factory ->
                definition.set(
                    factory.containsBeanDefinition("accountCheckoutGrpcAuthentication"))))
        // Inspect registration before the incomplete source graph refuses startup.
        .run(ctx -> assertThat(definition.get()).isEqualTo(expected));
  }

  @Test
  void isolatedModeWithoutDeliveredInputsRefusesStartup() {
    context
        .withPropertyValues(
            "spring.profiles.active=isolated-checkout-receiving",
            "firemud.account.checkout-receiving.enabled=true")
        .run(ctx -> assertThat(ctx).hasFailed());
  }

  @Test
  void physicalCustodyRootsMustResolveAndRemainDisjoint() throws Exception {
    Path privateRoot = Files.createDirectory(keys.resolve("private"));
    Path publicRoot = Files.createDirectory(keys.resolve("public"));
    Path custody = Files.createDirectory(keys.resolve("custody"));
    assertThat(
            new AccountCheckoutReceivingProperties("test", privateRoot, publicRoot, custody, 0)
                .controlUiKeyringRoot())
        .isEqualTo(custody.toRealPath());
    for (Path signer : java.util.List.of(privateRoot, publicRoot)) {
      Path child = Files.createDirectory(signer.resolve("child"));
      for (Path overlap : java.util.List.of(signer, child, keys)) {
        assertThatThrownBy(() ->
                new AccountCheckoutReceivingProperties("test", privateRoot, publicRoot, overlap, 0))
            .isInstanceOf(IllegalArgumentException.class);
      }
      Path alias = Files.createSymbolicLink(keys.resolve(signer.getFileName() + "-alias"), signer);
      assertThatThrownBy(() ->
              new AccountCheckoutReceivingProperties("test", privateRoot, publicRoot, alias, 0))
          .isInstanceOf(IllegalArgumentException.class);
      // A signer alias into custody must also fail, including the ancestor direction.
      Path custodyChild = Files.createDirectory(custody.resolve(signer.getFileName()));
      Path signerAlias =
          Files.createSymbolicLink(keys.resolve(signer.getFileName() + "-custody"), custodyChild);
      assertThatThrownBy(() ->
              new AccountCheckoutReceivingProperties(
                  "test",
                  signer == privateRoot ? signerAlias : privateRoot,
                  signer == publicRoot ? signerAlias : publicRoot,
                  custody,
                  0))
          .isInstanceOf(IllegalArgumentException.class);
    }
    Path missing = keys.resolve("missing");
    Path dangling = Files.createSymbolicLink(keys.resolve("dangling"), missing);
    for (Path invalid :
        java.util.List.of(
            missing,
            dangling,
            custody.resolve("../custody"),
            Path.of("relative"),
            Files.createFile(keys.resolve("file")))) {
      assertThatThrownBy(() ->
              new AccountCheckoutReceivingProperties("test", privateRoot, publicRoot, invalid, 0))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(
              () -> new AccountCheckoutReceivingProperties("test", invalid, publicRoot, custody, 0))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() ->
              new AccountCheckoutReceivingProperties("test", privateRoot, invalid, custody, 0))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void productionCannotBeCombinedWithIsolatedReceiving() {
    var environment = new MockEnvironment();
    environment.setActiveProfiles("prod", "isolated-checkout-receiving");
    assertThatThrownBy(() ->
            new AccountCheckoutReceivingConfiguration()
                .accountCheckoutReceivingProperties(environment))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
