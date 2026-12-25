package net.firedevops.firemud.accountservice.service.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.AccountServiceApplication;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountGameplayDelegationIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtJwksPublicationRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Starts the real Account application over the database of an {@link
 * AccountControlUiOriginalOrderFixture}, whose signer it then uses. Only Kubernetes is a double:
 * its API, the ConfigMap and the validator Pods it would list.
 */
public final class AccountFirstWalkApplicationFixture {
  /** Someone who can sign in with an email address and a password or one-time code. */
  public record Player(UUID accountId, String email) {}

  private final AccountControlUiOriginalOrderFixture original;

  public AccountFirstWalkApplicationFixture(AccountControlUiOriginalOrderFixture original) {
    this.original = Objects.requireNonNull(original);
  }

  /** The database schema that both the fixture and the application use. */
  public String schema() {
    return original.receivingSources().dsl.fetchValue("SELECT current_schema()").toString();
  }

  public ConfigurableApplicationContext start(
      TypeExcludeFilter productionOnly, List<String> arguments) {
    return new SpringApplicationBuilder(AccountServiceApplication.class)
        .initializers(context -> kubernetes((GenericApplicationContext) context, productionOnly))
        .run(arguments.toArray(String[]::new));
  }

  /** The public key set that Account has published. */
  public byte[] publicJwks() throws IOException {
    return Files.readAllBytes(original.signerFixture.publicRoot.resolve("jwks.json"));
  }

  /** The launched tenant's nonpaid entitlement, by its own owner. */
  public void provisionDemo(ConfigurableApplicationContext account) {
    var creation = original.creationEvidence();
    var request =
        new DemoTenantEntitlementRequest(
            UUID.randomUUID(),
            creation.canonicalTenantId(),
            creation.creationRequestId(),
            creation.requestDigest(),
            null,
            null,
            null,
            true,
            true,
            true,
            true,
            new DemoTenantEntitlementRequest.Quotas(3, 2, 4096));
    new TransactionTemplate(account.getBean(PlatformTransactionManager.class))
        .executeWithoutResult(ignored ->
            account
                .getBean(AccountDemoTenantEntitlementRepository.class)
                .provision(request, creation));
  }

  /** The creator who owns the launched world; signs in with {@link #oneTimeCode}. */
  public Player creator() {
    var account = original.receivingSources().account;
    return new Player(account.getAccountUuid(), account.getEmail());
  }

  /** Stores one code for the creator as if it had been mailed. */
  public void oneTimeCode(String code) {
    original.receivingSources().installGlobalOtp(original.receivingSources().account, code);
  }

  /** Someone else, enrolled by Account's own owner, who signs in with this password. */
  public Player player(String password) {
    var account = original.prepareReceivingAccount(password);
    return new Player(account.getAccountUuid(), account.getEmail());
  }

  private void kubernetes(GenericApplicationContext context, TypeExcludeFilter productionOnly) {
    context.getBeanFactory().registerSingleton("productionClassesOnly", productionOnly);
    var signer = original.signerFixture;
    context.registerBean(
        "accountJwtSignerMaterializerTrustBinding",
        AccountJwtSignerMaterializerTrustBinding.class,
        () -> signer.trust);
    context.registerBean(
        "accountPublicJwksApiBinding", AccountJwtJwksApiBinding.class, () -> signer.api);
    context.registerBean(
        "accountPublicJwksClient", AccountJwtJwksConfigMapClient.class, () -> signer.client);
    context.registerBean(
        "accountJwtValidatorInventory",
        AccountJwtValidatorInventorySource.class,
        () -> signer.inventory);
    context.registerBean(
        "accountJwtPrepublication",
        AccountJwtJwksPrepublicationService.class,
        () ->
            new AccountJwtJwksPrepublicationService(
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                context.getBean(AccountJwtJwksPublicationRepository.class),
                signer.trust,
                signer.client,
                context.getBean(PlatformTransactionManager.class),
                new AccountJwtJwksPrepublicationService.MountedProjection(
                    signer.privateRoot,
                    Path.of("pending.key"),
                    signer.publicRoot,
                    Path.of("jwks.json"),
                    Path.of("jwt-generation.json"))));
    context.registerBean(
        "firstWalkControlUiSigner",
        AccountControlUiSignerOwner.class,
        () ->
            new AccountControlUiSignerOwner(
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                signer.trust,
                signer.api,
                signer.privateRoot,
                signer.publicRoot));
    context.registerBean(
        "accountGameplayLoginSigner",
        AccountGameplayDelegationSigner.class,
        () ->
            new AccountGameplayDelegationSigner(
                context.getBean(AccountGameplayDelegationIssuanceRepository.class),
                context.getBean(AccountJwtSignerDesiredStateRepository.class),
                signer.trust,
                signer.api,
                context.getBean(AccountJwtJwksTrustedSource.class),
                context.getBean(AccountGameplayDelegationResponseEnvelopeService.class),
                context.getBean("transactionManager", PlatformTransactionManager.class),
                Clock.systemUTC(),
                signer.privateRoot,
                Path.of("current.key"),
                signer.publicRoot,
                Path.of("jwks.json")));
  }
}
