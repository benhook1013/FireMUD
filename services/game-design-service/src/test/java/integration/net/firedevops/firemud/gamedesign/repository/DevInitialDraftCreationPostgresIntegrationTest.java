package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.repository.AccountAuthorizedTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.DevInitialDraftCreationRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.impl.DevInitialDraftCreationService;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Real local GDS persistence and rollback; the Account protected current reader is controlled. */
class DevInitialDraftCreationPostgresIntegrationTest {
  private static final GameDesignPostgresIntegrationFixture POSTGRES =
      new GameDesignPostgresIntegrationFixture();
  private static final String DIGEST = "sha256:" + "a".repeat(64);

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @Test
  void exactConcurrentRequestCreatesOneRealVersionAndGenesisAndReplaysWithoutNewAccountGrant()
      throws Exception {
    var fixture = fixture();
    var request = fixture.request();
    var calls = new AtomicInteger();
    var originalGrant =
        new DevOperatorGrant(
            request.action(), UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L);
    var owner =
        fixture.owner(action -> {
          calls.incrementAndGet();
          assertThat(action).isEqualTo(originalGrant.action());
          return originalGrant;
        });
    var threads = Executors.newFixedThreadPool(2);
    try {
      var first = threads.submit(() -> owner.create(request));
      var second = threads.submit(() -> owner.create(request));
      var one = first.get(20, TimeUnit.SECONDS);
      var two = second.get(20, TimeUnit.SECONDS);
      assertThat(two).isEqualTo(one);
      assertThat(two.canonicalBytes()).containsExactly(one.canonicalBytes());
      assertThat(owner.readCommitted(request)).contains(one);
      int prior = calls.get();
      assertThat(owner.create(request)).isEqualTo(one);
      assertThat(calls.get()).isEqualTo(prior);
      assertThat(fixture.versions.count()).isEqualTo(1);
      assertThat(one.source().registrationRequestId()).isEqualTo(request.registrationRequestId());
      var source =
          new GameAuthoredWorldSourceRepository(fixture.dsl)
              .read(
                  one.source().operationId(),
                  one.target().canonicalTenantId(),
                  request.worldSlug(),
                  request.tenantReceipt().targetNamespace())
              .orElseThrow();
      assertThat(source).isEqualTo(one.source());
      var claim =
          new GameAuthoredWorldSourceDeliveryRepository(fixture.dsl)
              .read(source.operationId())
              .orElseThrow();
      assertThat(claim.source()).isEqualTo(source);
      assertThat(claim.request().intakeRequestId()).isEqualTo(one.worldIntakeRequestId());
      assertThat(claim.acknowledgedReceipt()).isEmpty();
      assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_source")))
          .isEqualTo(1);
      assertThat(fixture.sources.readGenesis(one.target()).orElseThrow().policy().receiptId())
          .isEqualTo(one.genesisReceiptId());
      var changed =
          new DevInitialDraftCreationRequest(
              request.operatorOperationId(),
              request.targetOperationId(),
              request.tenantOriginal(),
              request.tenantReceipt(),
              request.accountTenantCreationReceiptDigest(),
              "changed notes",
              request.registrationRequestId(),
              request.tenantSlug(),
              request.worldSlug(),
              request.worldDisplayName());
      assertThatThrownBy(() -> owner.create(changed)).isInstanceOf(IllegalStateException.class);
      var changedSource =
          new DevInitialDraftCreationRequest(
              request.operatorOperationId(),
              request.targetOperationId(),
              request.tenantOriginal(),
              request.tenantReceipt(),
              request.accountTenantCreationReceiptDigest(),
              request.notes(),
              UUID.randomUUID(),
              request.tenantSlug(),
              request.worldSlug(),
              request.worldDisplayName());
      assertThatThrownBy(() -> owner.create(changedSource))
          .isInstanceOf(IllegalStateException.class);
      assertThat(calls.get()).isEqualTo(prior);
      assertThatThrownBy(
              () -> fixture.dsl.execute("DELETE FROM game_design_dev_initial_draft_source"))
          .hasStackTraceContaining("source binding is immutable");
      assertThatThrownBy(() ->
              fixture.dsl.execute(
                  "UPDATE game_design_dev_initial_draft_creation SET notes = 'changed'"))
          .hasStackTraceContaining("receipt is immutable");
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void expiredOrWrongGrantCreatesNoVersionAndExistingUnrelatedDraftCannotBeAdopted() {
    var fixture = fixture();
    var request = fixture.request();
    var expired =
        fixture.owner(action ->
            new DevOperatorGrant(
                action, UUID.randomUUID(), DIGEST, System.currentTimeMillis() - 1000));
    assertThatThrownBy(() -> expired.create(request)).isInstanceOf(IllegalStateException.class);
    assertThat(fixture.versions.count()).isZero();
    var changed =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            request.targetOperationId(),
            request.tenantOriginal(),
            request.tenantReceipt(),
            request.accountTenantCreationReceiptDigest(),
            request.notes(),
            request.registrationRequestId(),
            request.tenantSlug(),
            request.worldSlug(),
            request.worldDisplayName());
    var wrong =
        fixture.owner(action ->
            new DevOperatorGrant(
                changed.action(), UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L));
    assertThatThrownBy(() -> wrong.create(request))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Exact developer operator action required");
    assertThat(fixture.versions.count()).isZero();
    fixture.write.executeWithoutResult(ignored -> {
      var existing = new Version();
      existing.setTenantId(request.tenantReceipt().sourceGameTenantKey());
      existing.setVersionNumber(1);
      fixture.versions.save(existing);
    });
    var current =
        fixture.owner(action ->
            new DevOperatorGrant(
                action, UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L));
    assertThatThrownBy(() -> current.create(request)).hasMessageContaining("cannot be adopted");
    assertThat(current.readCommitted(request)).isEmpty();
    assertThat(fixture.versions.count()).isEqualTo(1);
  }

  @Test
  void grantExpiringAfterActualInsertRollsBackVersionGenesisAndReceipt() {
    var fixture = fixture();
    var request = fixture.request();
    assertThatThrownBy(() ->
            fixture.write.executeWithoutResult(ignored -> {
              fixture.games.findByTenantIdForUpdate(request.tenantReceipt().sourceGameTenantKey());
              // Exercise the physical deferred commit guard after the actual source, delivery and
              // genuine owner receipt exist together.
              var grant =
                  new DevOperatorGrant(
                      request.action(),
                      UUID.randomUUID(),
                      DIGEST,
                      System.currentTimeMillis() + 3000L);
              var claim = fixture.drafts.registerSource(request, grant);
              var version = new Version();
              version.setTenantId(request.tenantReceipt().sourceGameTenantKey());
              version.setVersionNumber(1);
              version.setNotes(request.notes());
              var actual = fixture.versions.save(version);
              fixture.drafts.retain(request, grant, actual, claim);
              fixture.dsl.execute("SELECT pg_sleep(3.2)");
            }))
        .hasStackTraceContaining("grant expired before commit");
    assertThat(fixture.versions.count()).isZero();
    assertThat(fixture.drafts.read(request)).isEmpty();
    assertThat(fixture.dsl.fetchCount(DSL.table(DSL.name("game_design_realm_policy_genesis"))))
        .isZero();
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_authored_world_source_operations")))
        .isZero();
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_authored_world_source_deliveries")))
        .isZero();
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_tenant_slug_binding"))).isZero();
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_source"))).isZero();
  }

  /** Account holds its grant until Game Design answers, so the answer must be final. */
  @Test
  void anExpiredUnusedGrantIsRefusedForGoodAndALateWriteCannotApplyIt() {
    var fixture = fixture();
    var request = fixture.request();
    var held = heldGrant(request, System.currentTimeMillis() - 1000);
    var owner = fixture.owner(reader(held));
    var outcome = owner.resolveExpired(request);
    assertThat(outcome.outcome()).isEqualTo(DevOperatorCustody.Outcome.NOT_APPLIED);
    assertThat(outcome.originalGrantDigest()).isEqualTo(held.digest());
    assertThat(owner.resolveExpired(request)).isEqualTo(outcome);
    assertThat(owner.readOutcome(request)).contains(outcome);
    assertThat(owner.readCommitted(request)).isEmpty();

    // Even a wrongly current grant cannot apply the refused request, in the service or in SQL.
    var late = heldGrant(request, System.currentTimeMillis() + 60_000L);
    assertThatThrownBy(() -> fixture.owner(reader(late)).create(request))
        .hasMessageContaining("already refused");
    assertThatThrownBy(() ->
            fixture.write.executeWithoutResult(ignored -> {
              fixture.games.findByTenantIdForUpdate(request.tenantReceipt().sourceGameTenantKey());
              var claim = fixture.drafts.registerSource(request, late);
              var version = new Version();
              version.setTenantId(request.tenantReceipt().sourceGameTenantKey());
              version.setVersionNumber(1);
              version.setNotes(request.notes());
              fixture.drafts.retain(request, late, fixture.versions.save(version), claim);
            }))
        .hasStackTraceContaining("already refused");
    assertThat(fixture.versions.count()).isZero();
    for (String change :
        List.of(
            "DELETE FROM game_design_dev_initial_draft_refusal",
            "UPDATE game_design_dev_initial_draft_refusal SET refused_at = clock_timestamp()")) {
      assertThatThrownBy(() -> fixture.dsl.execute(change))
          .hasStackTraceContaining("refusal is immutable");
    }

    // The tenant is not stuck: new operation ids create its first Draft.
    var retry =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            request.tenantOriginal(),
            request.tenantReceipt(),
            request.accountTenantCreationReceiptDigest(),
            request.notes(),
            request.registrationRequestId(),
            request.tenantSlug(),
            request.worldSlug(),
            request.worldDisplayName());
    var next = heldGrant(retry, System.currentTimeMillis() + 60_000L);
    var created = fixture.owner(reader(next)).create(retry);
    assertThat(created.request()).isEqualTo(retry);

    // A settled refusal does not depend on the tenant still having no Draft, nor on a new
    // Account order. The next request owns its distinct committed receipt.
    var readOnlyOwner =
        fixture.owner(action -> {
          throw new AssertionError("Retained outcomes require no Account order read");
        });
    assertThat(readOnlyOwner.readOutcome(request)).contains(outcome);
    assertThat(readOnlyOwner.resolveExpired(request)).isEqualTo(outcome);
    assertThat(readOnlyOwner.readOutcome(retry))
        .contains(new DevInitialDraftOutcome.Created(created));
    assertThat(readOnlyOwner.resolveExpired(retry))
        .isEqualTo(new DevInitialDraftOutcome.Created(created));
    assertThat(fixture.versions.count()).isEqualTo(1);
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_refusal")))
        .isEqualTo(1);

    // No unrelated request may adopt the later Draft or the earlier refusal.
    var unrelated =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            request.tenantOriginal(),
            request.tenantReceipt(),
            request.accountTenantCreationReceiptDigest(),
            request.notes(),
            request.registrationRequestId(),
            request.tenantSlug(),
            request.worldSlug(),
            request.worldDisplayName());
    assertThatThrownBy(() -> readOnlyOwner.readOutcome(unrelated))
        .hasMessageContaining("conflicts with immutable original");
    assertThatThrownBy(() -> readOnlyOwner.resolveExpired(unrelated))
        .hasMessageContaining("Original Account order reader required");
    var changedRefusal =
        new DevInitialDraftCreationRequest(
            request.operatorOperationId(),
            request.targetOperationId(),
            request.tenantOriginal(),
            request.tenantReceipt(),
            request.accountTenantCreationReceiptDigest(),
            "Different notes",
            request.registrationRequestId(),
            request.tenantSlug(),
            request.worldSlug(),
            request.worldDisplayName());
    assertThatThrownBy(() -> readOnlyOwner.readOutcome(changedRefusal))
        .hasMessageContaining("conflicts with its retained refusal");
    assertThatThrownBy(() -> readOnlyOwner.resolveExpired(changedRefusal))
        .hasMessageContaining("conflicts with its retained refusal");
  }

  @Test
  void distinctExpiredLosingGrantCanSettleWithoutChangingTheCommittedWinner() {
    var fixture = fixture();
    var winner = fixture.request();
    var winningGrant = heldGrant(winner, System.currentTimeMillis() + 60_000L);
    var loser = otherDraft(winner, UUID.randomUUID(), UUID.randomUUID());
    var losingGrant = heldGrant(loser, System.currentTimeMillis() - 1000L);
    var winningOwner = fixture.owner(reader(winningGrant));
    var losingOwner = fixture.owner(reader(losingGrant));

    // Both orders are retained by Account, but the winner commits before the loser has an outcome.
    var receipt = winningOwner.create(winner);
    assertThatThrownBy(() -> losingOwner.readOutcome(loser))
        .hasMessageContaining("conflicts with immutable original");
    var outcome = losingOwner.resolveExpired(loser);
    assertThat(outcome.outcome()).isEqualTo(DevOperatorCustody.Outcome.NOT_APPLIED);
    assertThat(outcome.originalGrantDigest()).isEqualTo(losingGrant.digest());
    assertThat(losingOwner.readOutcome(loser)).contains(outcome);
    assertThat(losingOwner.resolveExpired(loser)).isEqualTo(outcome);

    var late = heldGrant(loser, System.currentTimeMillis() + 60_000L);
    assertThatThrownBy(() -> fixture.owner(reader(late)).create(loser))
        .isInstanceOf(IllegalStateException.class);

    // A conflicting ID is an alias, not a separately refused original.
    for (var alias :
        List.of(
            otherDraft(winner, winner.operatorOperationId(), UUID.randomUUID()),
            otherDraft(winner, UUID.randomUUID(), winner.targetOperationId()))) {
      var aliasGrant = heldGrant(alias, System.currentTimeMillis() - 1000L);
      assertThatThrownBy(() -> fixture.owner(reader(aliasGrant)).resolveExpired(alias))
          .hasMessageContaining("conflicts with immutable original");
    }

    var stillCurrent = otherDraft(winner, UUID.randomUUID(), UUID.randomUUID());
    var currentGrant = heldGrant(stillCurrent, System.currentTimeMillis() + 60_000L);
    assertThatThrownBy(() -> fixture.owner(reader(currentGrant)).resolveExpired(stillCurrent))
        .hasMessageContaining("expired initial Draft grant required");
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_refusal")))
        .isEqualTo(1);
    assertThat(fixture.versions.count()).isEqualTo(1);
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_source")))
        .isEqualTo(1);
    assertThat(winningOwner.readCommitted(winner)).contains(receipt);
    assertThat(winningOwner.resolveExpired(winner))
        .isEqualTo(new DevInitialDraftOutcome.Created(receipt));
  }

  private static DevInitialDraftCreationRequest otherDraft(
      DevInitialDraftCreationRequest original, UUID operator, UUID target) {
    return new DevInitialDraftCreationRequest(
        operator,
        target,
        original.tenantOriginal(),
        original.tenantReceipt(),
        original.accountTenantCreationReceiptDigest(),
        original.notes(),
        UUID.randomUUID(),
        original.tenantSlug(),
        original.worldSlug(),
        original.worldDisplayName());
  }

  @Test
  void aCurrentGrantIsNeverRefusedAndACommittedDraftKeepsItsReceipt() {
    var fixture = fixture();
    var request = fixture.request();
    var current = heldGrant(request, System.currentTimeMillis() + 60_000L);
    var owner = fixture.owner(reader(current));
    assertThatThrownBy(() -> owner.resolveExpired(request))
        .hasMessageContaining("expired initial Draft grant required");
    assertThat(owner.readOutcome(request)).isEmpty();
    var receipt = owner.create(request);
    assertThat(owner.resolveExpired(request))
        .isEqualTo(new DevInitialDraftOutcome.Created(receipt));
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_refusal"))).isZero();
  }

  @Test
  void aRefusalWaitsForACreationInProgressAndThenReturnsItsReceipt() throws Exception {
    var fixture = fixture();
    var request = fixture.request();
    var grant = heldGrant(request, System.currentTimeMillis() + 4000L);
    var owner = fixture.owner(reader(grant));
    var written = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    var threads = Executors.newFixedThreadPool(2);
    try {
      var creation =
          threads.submit(() ->
              fixture.write.executeWithoutResult(ignored -> {
                fixture.games.findByTenantIdForUpdate(
                    request.tenantReceipt().sourceGameTenantKey());
                var claim = fixture.drafts.registerSource(request, grant);
                var version = new Version();
                version.setTenantId(request.tenantReceipt().sourceGameTenantKey());
                version.setVersionNumber(1);
                version.setNotes(request.notes());
                fixture.drafts.retain(request, grant, fixture.versions.save(version), claim);
                written.countDown();
                try {
                  assertThat(commit.await(20, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException stopped) {
                  throw new IllegalStateException(stopped);
                }
              }));
      assertThat(written.await(20, TimeUnit.SECONDS)).isTrue();
      var resolution = threads.submit(() -> owner.resolveExpired(request));
      Thread.sleep(500);
      assertThat(resolution.isDone()).isFalse();
      commit.countDown();
      creation.get(20, TimeUnit.SECONDS);
      assertThat(resolution.get(20, TimeUnit.SECONDS).outcome())
          .isEqualTo(DevOperatorCustody.Outcome.COMMITTED);
    } finally {
      commit.countDown();
      threads.shutdownNow();
    }
  }

  private static DevOperatorGrant heldGrant(
      DevInitialDraftCreationRequest request, long validBefore) {
    return new DevOperatorGrant(request.action(), UUID.randomUUID(), DIGEST, validBefore);
  }

  private static DevInitialDraftCreationService.ProtectedCurrentOrderReader reader(
      DevOperatorGrant held) {
    return new DevInitialDraftCreationService.ProtectedCurrentOrderReader() {
      @Override
      public DevOperatorGrant readCurrent(DevOperatorAction action) {
        return held;
      }

      @Override
      public DevOperatorCustody readOriginal(DevOperatorAction action) {
        return new DevOperatorCustody(held, DevOperatorCustody.Outcome.HELD, null);
      }
    };
  }

  @Test
  void retainedSourceCannotBeAdopted() {
    var fixture = fixture();
    var request = fixture.request();
    var owner =
        fixture.owner(action ->
            new DevOperatorGrant(
                action, UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L));
    // Real prior registration/claim is not authorized by a previously uncommitted action.
    var sources = new GameAuthoredWorldSourceRepository(fixture.dsl);
    var retained =
        fixture.write.execute(ignored ->
            sources.register(
                "playable-dev",
                request.registrationRequestId(),
                request.tenantReceipt().canonicalTenantId(),
                request.tenantSlug(),
                request.worldSlug(),
                request.worldDisplayName()));
    assertThat(retained).isNotNull();
    assertThatThrownBy(() -> owner.create(request)).hasMessageContaining("cannot be adopted");
    assertThat(fixture.versions.count()).isZero();
    assertThat(fixture.dsl.fetchCount(DSL.table("game_design_dev_initial_draft_source"))).isZero();
    assertThat(
            new GameAuthoredWorldSourceDeliveryRepository(fixture.dsl).read(retained.operationId()))
        .isPresent();
  }

  private record Fixture(
      DSLContext dsl,
      GameRepository games,
      VersionRepository versions,
      GameDesignSourceRepository sources,
      GameTenantCreationRepository tenants,
      GameTenantCreationOriginalOutcomeRepository originals,
      AccountAuthorizedTenantCreationRepository dispatches,
      DevInitialDraftCreationRepository drafts,
      DataSourceTransactionManager transactions,
      TransactionTemplate write) {
    DevInitialDraftCreationRequest request() {
      var id = UUID.randomUUID();
      var key = "dev-" + UUID.randomUUID().toString().substring(0, 20);
      var binding =
          new Binding(
              "playable-dev",
              id,
              UUID.randomUUID(),
              UUID.randomUUID(),
              GameTenantCreationDigest.requestDigest(
                  "playable-dev", id, key, "Realm", "Description"),
              DIGEST);
      var tenant =
          write.execute(ignored -> {
            originals.claimLocked(binding);
            var created = tenants.createCandidate("playable-dev", id, key, "Realm", "Description");
            originals.markCreatedLocked(binding, created);
            dispatches.recordAuthorizedDispatch(
                binding, UUID.randomUUID(), System.currentTimeMillis() + 60_000L);
            return created;
          });
      return new DevInitialDraftCreationRequest(
          UUID.randomUUID(),
          UUID.randomUUID(),
          binding,
          tenant,
          DIGEST,
          "Initial Draft",
          UUID.randomUUID(),
          key,
          "two-room",
          "Two Room");
    }

    DevInitialDraftCreationService owner(
        DevInitialDraftCreationService.ProtectedCurrentOrderReader reader) {
      return new DevInitialDraftCreationService(
          true,
          "playable-dev",
          originals,
          tenants,
          dispatches,
          games,
          versions,
          drafts,
          reader,
          transactions);
    }
  }

  private static Fixture fixture() {
    String schema = "gd_dev_draft_" + UUID.randomUUID().toString().replace("-", "");
    var dataSource = POSTGRES.dataSource();
    dataSource.setSchema(schema);
    Flyway.configure()
        .dataSource(dataSource)
        .schemas(schema)
        .defaultSchema(schema)
        .table("flyway_schema_history_game_design_service")
        .placeholders(Map.of("serviceSchema", schema))
        .locations(
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize())
        .load()
        .migrate();
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var transactions = new DataSourceTransactionManager(dataSource);
    var write = new TransactionTemplate(transactions);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    write.setTimeout(15);
    var games = new GameRepository(dsl);
    var versions = new VersionRepository(dsl);
    var sources = new GameDesignSourceRepository(dsl);
    return new Fixture(
        dsl,
        games,
        versions,
        sources,
        new GameTenantCreationRepository(dsl, games),
        new GameTenantCreationOriginalOutcomeRepository(dsl),
        new AccountAuthorizedTenantCreationRepository(dsl),
        new DevInitialDraftCreationRepository(dsl, versions, sources),
        transactions,
        write);
  }
}
