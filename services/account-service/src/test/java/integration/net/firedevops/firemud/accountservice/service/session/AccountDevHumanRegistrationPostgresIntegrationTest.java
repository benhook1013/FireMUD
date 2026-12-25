package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mkammerer.argon2.Argon2Factory;
import integration.net.firedevops.firemud.accountservice.repository.AccountPostgresIntegrationFixture;
import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.account.v1.DevHumanAuthoringOperatorServiceGrpc;
import net.firedevops.firemud.account.v1.DevHumanRegisterHumanRequest;
import net.firedevops.firemud.account.v1.DevHumanRegisterHumanResponse;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority;
import net.firedevops.firemud.accountservice.dto.AccountPlatformRestrictionBirthSource.Category;
import net.firedevops.firemud.accountservice.dto.CreateAccountRequest;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountFreshEnrollmentPolicySource;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionBirthRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Real registration, enrollment policy files, migrations and PostgreSQL guards. */
class AccountDevHumanRegistrationPostgresIntegrationTest {
  private static final AccountPostgresIntegrationFixture POSTGRES =
      new AccountPostgresIntegrationFixture();
  private static final String SECRET = "first-walk test secret";

  @TempDir Path mount;
  private DSLContext dsl;
  private PlatformTransactionManager manager;
  private AccountRepository accounts;
  private AccountPlatformRestrictionOperationRepository restrictions;
  private AccountAuthoritySourceEvidenceRepository sources;
  private AccountServiceImpl primary;
  private AccountDevHumanRegistrationOwner owner;

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

  @BeforeEach
  void install() throws Exception {
    assumeTrue(
        ((Number) Files.getAttribute(mount, "unix:uid")).longValue() == 0,
        "The protected policy mount must be root-owned, as Kubernetes makes it");
    Files.setPosixFilePermissions(mount, PosixFilePermissions.fromString("rwxr-xr-x"));
    String schema = "human_reg_" + UUID.randomUUID().toString().replace("-", "");
    var source = POSTGRES.dataSource(schema);
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .locations("classpath:db/migration")
        .placeholders(Map.of("serviceSchema", schema))
        .load()
        .migrate();
    dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    manager = new DataSourceTransactionManager(source);
    var generations = new AccountAuthorityGenerationRepository(dsl);
    var outbox = new AccountAuthorityOutboxRepository(dsl);
    sources = new AccountAuthoritySourceEvidenceRepository(dsl, generations, outbox);
    accounts = new AccountRepository(dsl, sources);
    restrictions =
        new AccountPlatformRestrictionOperationRepository(
            dsl, generations, outbox, sources, new AccountPlatformRestrictionBirthRepository(dsl));
    primary = primary();
    owner = owner("playable-dev");
  }

  @Test
  void registersOnePersonWhoCanSignInAndRepeatsOnlyTheExactOriginal() throws Exception {
    policies("CERTIFY_NEW_ACTIVE_ACCOUNT");
    UUID operation = UUID.randomUUID();
    UUID account = register(operation, "walker", "Walker@Example.invalid", SECRET);

    var stored = accounts.findByAccountUuid(account).orElseThrow();
    assertThat(stored.getEmail()).isEqualTo("walker@example.invalid");
    assertThat(stored.isEmailVerified()).isFalse();
    assertThat(stored.getPasswordHash()).startsWith("$argon2").doesNotContain(SECRET);
    assertThat(Argon2Factory.create().verify(stored.getPasswordHash(), SECRET.toCharArray()))
        .isTrue();
    // The exact current sources that every Control UI sign-in captures.
    var authority = new AccountControlUiAccountAuthority(accounts, sources, restrictions, dsl);
    Object captured =
        new TransactionTemplate(manager).execute(status -> authority.captureAccount(account));
    assertThat(captured).isNotNull();

    // The operator folder is not needed again: a repeat reads only the original.
    var removed = new HashMap<String, byte[]>();
    try (var files = Files.list(mount)) {
      for (Path file : files.toList()) {
        Path name = Objects.requireNonNull(file.getFileName(), "listed file has no name");
        removed.put(name.toString(), Files.readAllBytes(file));
        Files.delete(file);
      }
    }
    assertThat(register(operation, "walker", "walker@example.invalid", SECRET)).isEqualTo(account);
    for (var file : removed.entrySet()) write(file.getKey(), file.getValue());
    for (Callable<UUID> other :
        List.<Callable<UUID>>of(
            () -> register(operation, "walker", "walker@example.invalid", SECRET + "x"),
            () -> register(operation, "other", "walker@example.invalid", SECRET),
            () -> register(operation, "walker", "other@example.invalid", SECRET),
            () -> register(UUID.randomUUID(), "walker", "walker@example.invalid", SECRET))) {
      assertThatThrownBy(other::call)
          .isInstanceOf(AccountDevHumanRegistrationOwner.NotRegistered.class);
    }
    assertThat(dsl.fetchCount(DSL.table("accounts"))).isEqualTo(1);
    assertThat(
            dsl.fetch("SELECT payload FROM account_audit_outbox")
                .getValues("payload", String.class))
        .containsExactly("{\"accountId\":\"" + account + "\"}");
  }

  @Test
  void aRepeatAfterThePasswordWasReplacedStillReturnsTheOriginalAccount() throws Exception {
    policies("CERTIFY_NEW_ACTIVE_ACCOUNT");
    UUID operation = UUID.randomUUID();
    UUID account = register(operation, "walker", "walker@example.invalid", SECRET);
    String replaced = Argon2Factory.create().hash(1, 1024, 1, "replaced".toCharArray());
    // Only the row a reset leaves behind matters here; the reset owner has its own tests.
    dsl.execute("ALTER TABLE accounts DISABLE TRIGGER USER");
    dsl.execute("UPDATE accounts SET password_hash = ? WHERE account_uuid = ?", replaced, account);
    dsl.execute("ALTER TABLE accounts ENABLE TRIGGER USER");

    assertThat(register(operation, "walker", "Walker@example.invalid", SECRET)).isEqualTo(account);
    for (Callable<UUID> other :
        List.<Callable<UUID>>of(
            () -> register(operation, "other", "walker@example.invalid", SECRET),
            () -> register(operation, "walker", "other@example.invalid", SECRET))) {
      assertThatThrownBy(other::call)
          .isInstanceOf(AccountDevHumanRegistrationOwner.NotRegistered.class);
    }
    assertThat(accounts.findByAccountUuid(account).orElseThrow().getPasswordHash())
        .isEqualTo(replaced);
    assertThat(dsl.fetchCount(DSL.table("accounts"))).isEqualTo(1);
  }

  @Test
  void furtherPeopleRegisterUntilTheInstallationHasEightAccounts() throws Exception {
    policies("CERTIFY_NEW_ACTIVE_ACCOUNT");
    UUID creatorOperation = UUID.randomUUID();
    UUID creator = register(creatorOperation, "creator", "creator@example.invalid", SECRET);
    var registered = new HashSet<UUID>(Set.of(creator));
    for (int number = 1; number < 7; number++) {
      registered.add(
          register(UUID.randomUUID(), "player" + number, number + "@example.invalid", SECRET));
    }
    assertThat(registered).hasSize(7);
    // Two people race for the one remaining place.
    try (var workers = Executors.newFixedThreadPool(2)) {
      var results =
          workers.invokeAll(
              List.<Callable<UUID>>of(
                  () -> register(UUID.randomUUID(), "last", "last@example.invalid", SECRET),
                  () -> register(UUID.randomUUID(), "late", "late@example.invalid", SECRET)));
      int refused = 0;
      for (var result : results) {
        try {
          registered.add(result.get());
        } catch (ExecutionException failure) {
          assertThat(failure)
              .hasCauseInstanceOf(AccountDevHumanRegistrationOwner.NotRegistered.class);
          refused++;
        }
      }
      assertThat(refused).isEqualTo(1);
    }
    assertThat(registered).hasSize(AccountDevHumanRegistrationOwner.MAXIMUM_ACCOUNTS);
    assertThatThrownBy(() -> register(UUID.randomUUID(), "ninth", "ninth@example.invalid", SECRET))
        .isInstanceOf(AccountDevHumanRegistrationOwner.NotRegistered.class);
    assertThat(register(creatorOperation, "creator", "creator@example.invalid", SECRET))
        .isEqualTo(creator);
    assertThat(dsl.fetchCount(DSL.table("accounts"))).isEqualTo(8);
  }

  @Test
  void concurrentRepeatsCreateOneAccount() throws Exception {
    policies("CERTIFY_NEW_ACTIVE_ACCOUNT");
    UUID operation = UUID.randomUUID();
    try (var workers = Executors.newFixedThreadPool(4)) {
      Callable<UUID> call = () -> register(operation, "walker", "walker@example.invalid", SECRET);
      var results = workers.invokeAll(List.of(call, call, call, call));
      UUID first = results.getFirst().get();
      for (var result : results) assertThat(result.get()).isEqualTo(first);
    }
    assertThat(dsl.fetchCount(DSL.table("accounts"))).isEqualTo(1);
  }

  @Test
  void missingOrDenyingPolicyAndAnotherNamespaceRegisterNothing() throws Exception {
    assertThatThrownBy(
            () -> register(UUID.randomUUID(), "walker", "walker@example.invalid", SECRET))
        .isInstanceOf(IllegalStateException.class);
    policies("DENY_NEW_ACCOUNT");
    UUID operation = UUID.randomUUID();
    assertThatThrownBy(() -> register(operation, "walker", "walker@example.invalid", SECRET))
        .isInstanceOf(IllegalStateException.class);
    assertThat(dsl.fetchCount(DSL.table("accounts"))).isZero();
    assertThat(dsl.fetchCount(DSL.table("account_fresh_enrollment_policy_current"))).isZero();
    // Nothing was retained, so the same operation works once the policy allows it.
    policies("CERTIFY_NEW_ACTIVE_ACCOUNT");
    assertThat(register(operation, "walker", "walker@example.invalid", SECRET)).isNotNull();
    assertThatThrownBy(() -> owner("dev")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            owner.register(
                new AccountDevHumanRegistrationOwner.Registration(
                    operation,
                    new CreateAccountRequest("walker", "walker@example.invalid", SECRET))))
        .isInstanceOf(IllegalStateException.class);
  }

  private AccountDevHumanRegistrationOwner owner(String namespace) {
    return new AccountDevHumanRegistrationOwner(
        true,
        namespace,
        primary,
        accounts,
        restrictions,
        () -> new AccountFreshEnrollmentPolicySource(mount.toAbsolutePath()),
        dsl,
        manager);
  }

  /** Every collaborator that registration uses is real; the rest are never reached. */
  private AccountServiceImpl primary() throws Exception {
    var constructor = AccountServiceImpl.class.getConstructors()[0];
    Map<Class<?>, Object> real =
        Map.of(
            AccountRepository.class, accounts,
            AccountAuditOutboxRepository.class, new AccountAuditOutboxRepository(dsl),
            PlatformTransactionManager.class, manager);
    Object[] arguments = new Object[constructor.getParameterCount()];
    for (int i = 0; i < arguments.length; i++) {
      var type = constructor.getParameterTypes()[i];
      arguments[i] = real.containsKey(type) ? real.get(type) : mock(type);
    }
    return (AccountServiceImpl) constructor.newInstance(arguments);
  }

  private void policies(String rule) throws Exception {
    for (var category : Category.values()) {
      String owner =
          category == Category.ACCOUNT_SECURITY_LOCK
              ? "account-service/account-security-enrollment-policy/v1"
              : "logging-admin-service/platform-access-enrollment-policy/v1";
      byte[] bytes =
          Rfc8785CanonicalJson.canonicalizeUtf8(
              JsonMapper.builder()
                  .build()
                  .writeValueAsString(
                      Map.of(
                          "schemaVersion",
                          "account-fresh-enrollment-policy/v1",
                          "category",
                          category.storageValue(),
                          "sourceIdentity",
                          owner,
                          "publicationId",
                          UUID.randomUUID().toString(),
                          "revision",
                          "1",
                          "policyId",
                          UUID.randomUUID().toString(),
                          "policyRule",
                          rule,
                          "closureId",
                          UUID.randomUUID().toString(),
                          "closureRule",
                          "EXACT_FRESH_INSERT_ONLY")));
      String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      write(digest + ".json", bytes);
      write(
          category.storageValue() + ".pin",
          ("sha256:" + digest + "\n").getBytes(StandardCharsets.US_ASCII));
    }
  }

  private void write(String name, byte[] bytes) throws Exception {
    Files.write(mount.resolve(name), bytes);
    Files.setPosixFilePermissions(
        mount.resolve(name), PosixFilePermissions.fromString("rw-r--r--"));
  }

  @SuppressWarnings("unchecked")
  private UUID register(UUID operation, String username, String email, String secret)
      throws Exception {
    var method = DevHumanAuthoringOperatorServiceGrpc.getRegisterHumanMethod();
    var certificate = mock(X509Certificate.class);
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.<List<?>>of(List.of(6, AccountDevOperatorInvocation.URI)));
    var session = mock(SSLSession.class);
    when(session.getPeerCertificates()).thenReturn(new X509Certificate[] {certificate});
    ServerCall<DevHumanRegisterHumanRequest, DevHumanRegisterHumanResponse> call =
        mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder()
                .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
                .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, new InetSocketAddress("127.0.0.1", 12345))
                .build());
    var result = new AtomicReference<UUID>();
    new AccountDevOperatorInvocation(Set.of(method.getFullMethodName()))
        .interceptCall(
            call,
            new Metadata(),
            (ignored, headers) -> {
              result.set(
                  owner.register(
                      new AccountDevHumanRegistrationOwner.Registration(
                          operation, new CreateAccountRequest(username, email, secret))));
              return new ServerCall.Listener<>() {};
            });
    return result.get();
  }
}
