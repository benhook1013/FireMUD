package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.grpc.Context;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.firedevops.firemud.accountservice.dto.CompletePasswordResetRequest;
import net.firedevops.firemud.accountservice.entity.PasswordResetToken;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException;
import net.firedevops.firemud.accountservice.repository.AccountLogoutAllOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountPasswordResetOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountSecurityStateOperationRepository;
import net.firedevops.firemud.accountservice.repository.PasswordResetTokenRepository;
import net.firedevops.firemud.accountservice.repository.RetainedSubscriptionEvidenceRepository;
import net.firedevops.firemud.accountservice.service.AccountPasswordResetDraftSourceChangeRepository;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiOriginalOrderFixture.IssuedCreator;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real creator token, Account source order and settlement. The completed dev tenant row and the
 * Game Design readback are controlled inputs.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class AccountDevOperatorAuthorityPostgresIntegrationTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .withNetworkAliases("operator-primary")
          .withExposedPorts(6379)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always");

  @Container
  static final GenericContainer<?> replica =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .dependsOn(redis)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always",
              "--replicaof",
              "operator-primary",
              "6379");

  @TempDir Path temporary;

  @Test
  void anExpiredHoldIsReleasedOnlyByTheRetainedTargetRefusal() throws Exception {
    try (var fixture = fixture()) {
      var issued = fixture.issueCreator();
      var f = issued.sources();
      var request = completedTenantRequest(issued);
      var action = request.action();
      var answer = new AtomicReference<DevInitialDraftOutcome>();
      var owner = owner(issued, answer, 1500L);
      byte[] wire = request.canonicalBytes();
      var held = owner.claim(issued.compact(), issued.environment(), action, wire, wire);
      assertThat(held.outcome()).isEqualTo(DevOperatorCustody.Outcome.HELD);
      assertThat(asGameDesign(() -> owner.requireCurrent(action, issued.environment())))
          .isEqualTo(held.grant());

      while (System.currentTimeMillis() <= held.grant().validBeforeEpochMillis()) Thread.sleep(50);
      assertThatThrownBy(
              () -> asGameDesign(() -> owner.requireCurrent(action, issued.environment())))
          .isInstanceOf(IllegalStateException.class);

      // Neither expiry nor an unavailable target releases the hold.
      assertThatThrownBy(() -> asGameDesign(() -> owner.settle(action)))
          .hasMessageContaining("target unavailable");
      assertThatThrownBy(() -> f.tx(f::changeRoleToAdmin))
          .hasStackTraceContaining("source custody remains unsettled");

      var refusal =
          new DevInitialDraftOutcome.Refused(
              request, held.grant().digest(), held.grant().validBeforeEpochMillis());
      answer.set(refusal);
      var settled = asGameDesign(() -> owner.settle(action));
      assertThat(settled)
          .isEqualTo(
              new DevOperatorCustody(
                  held.grant(), DevOperatorCustody.Outcome.NOT_APPLIED, refusal.digest()));
      answer.set(null);
      assertThat(asGameDesign(() -> owner.settle(action))).isEqualTo(settled);
      assertThat(owner.readLocalCustody(issued.compact(), issued.environment(), action, wire, wire))
          .contains(settled);
      assertThatThrownBy(
              () -> asGameDesign(() -> owner.requireCurrent(action, issued.environment())))
          .isInstanceOf(IllegalStateException.class);
      assertThat(f.tx(f::changeRoleToAdmin).getRole()).isEqualTo("admin");
    }
  }

  /** The creator signs in for nothing here: only the retained request reaches the target. */
  @Test
  void theSweepFreesAPasswordResetFromAnExpiredHoldWithoutTheCreator() throws Exception {
    try (var fixture = fixture()) {
      var issued = fixture.issueCreator();
      var f = issued.sources();
      var request = completedTenantRequest(issued);
      byte[] wire = request.canonicalBytes();
      var answer = new AtomicReference<DevInitialDraftOutcome>();
      var asked = new ArrayList<byte[]>();
      var start = new UUID(0L, 0L);
      // A fixed moment, so a slow run never moves a sweep past the grace period.
      var claimed = Clock.fixed(Instant.now(), ZoneOffset.UTC);
      var held =
          sweeper(issued, answer, asked, null, claimed, 0)
              .claim(issued.compact(), issued.environment(), request.action(), wire, wire);
      var refusal =
          new DevInitialDraftOutcome.Refused(
              request, held.grant().digest(), held.grant().validBeforeEpochMillis());
      // The held operation keeps the reset waiting; the person repeats the same link later.
      String token = resetToken(f);
      assertThatThrownBy(() -> resetPassword(f, token))
          .isInstanceOf(SourceEvidenceUnavailableException.class);

      // A current grant, and one still within the grace period, is never sent for a decision.
      for (int seconds : new int[] {0, 45}) {
        assertThat(sweeper(issued, answer, asked, null, claimed, seconds).settleExpired(start, 1))
            .isEqualTo(start);
      }
      assertThat(asked).isEmpty();

      // An unreachable or undecided target keeps the hold, and the sweep itself goes on.
      var undecided = sweeper(issued, answer, asked, null, claimed, 90);
      assertThat(undecided.settleExpired(start, 1))
          .isEqualTo(request.action().operatorOperationId());
      assertThat(asked).hasSize(1);
      assertThatThrownBy(() -> resetPassword(f, token))
          .isInstanceOf(SourceEvidenceUnavailableException.class);

      var sweeper = sweeper(issued, answer, asked, refusal, claimed, 90);
      assertThat(sweeper.settleExpired(start, 32)).isEqualTo(start);
      assertThat(asked).hasSize(2).allSatisfy(bytes -> assertThat(bytes).containsExactly(wire));
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT outcome, receipt_digest FROM account_dev_operator_settlements")
                  .intoList())
          .containsExactly("NOT_APPLIED", refusal.digest());
      sweeper.settleExpired(start, 32);
      assertThat(asked).hasSize(2);

      String before = f.accounts.findById(f.account.getId()).orElseThrow().getPasswordHash();
      resetPassword(f, token);
      assertThat(f.accounts.findById(f.account.getId()).orElseThrow().getPasswordHash())
          .isNotEqualTo(before);
    }
  }

  /** The same owner on a later clock; a null decision is a target that cannot answer. */
  private static AccountDevOperatorAuthority sweeper(
      IssuedCreator issued,
      AtomicReference<DevInitialDraftOutcome> answer,
      List<byte[]> asked,
      DevInitialDraftOutcome decision,
      Clock claimed,
      int seconds) {
    return owner(
        issued,
        answer,
        30_000L,
        Clock.offset(claimed, Duration.ofSeconds(seconds)),
        wire -> {
          asked.add(wire);
          if (decision == null) throw new IllegalStateException("target unavailable");
          answer.set(decision);
        });
  }

  private static String resetToken(AccountControlUiOwnerSourcesFixture f) {
    return f.tx(() -> {
      var token = new PasswordResetToken();
      token.setAccount(f.accounts.findById(f.account.getId()).orElseThrow());
      token.setToken("reset-token-" + UUID.randomUUID());
      token.setExpiresAt(LocalDateTime.now().plusHours(1));
      new PasswordResetTokenRepository(f.dsl).save(token);
      return token.getToken();
    });
  }

  /** The real reset owner; its other collaborators are not on this path. */
  private static void resetPassword(AccountControlUiOwnerSourcesFixture f, String token) {
    var generations = new AccountAuthorityGenerationRepository(f.dsl);
    var outbox = new AccountAuthorityOutboxRepository(f.dsl);
    var service =
        new AccountServiceImpl(
            f.accounts,
            generations,
            new AccountAuthoritySourceEvidenceRepository(f.dsl, generations, outbox),
            outbox,
            new AccountPasswordResetOperationRepository(f.dsl),
            new AccountLogoutAllOperationRepository(f.dsl),
            new AccountSecurityStateOperationRepository(f.dsl),
            new AccountPasswordResetDraftSourceChangeRepository(f.dsl),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            mock(RetainedSubscriptionEvidenceRepository.class),
            null,
            new PasswordResetTokenRepository(f.dsl),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            f.manager);
    service.completePasswordReset(
        new CompletePasswordResetRequest(token, "synthetic replacement password"));
  }

  private static AccountDevOperatorAuthority owner(
      IssuedCreator issued, AtomicReference<DevInitialDraftOutcome> answer, long lifetimeMillis) {
    return owner(
        issued,
        answer,
        lifetimeMillis,
        Clock.systemUTC(),
        wire -> {
          throw new IllegalStateException("not asked");
        });
  }

  private static AccountDevOperatorAuthority owner(
      IssuedCreator issued,
      AtomicReference<DevInitialDraftOutcome> answer,
      long lifetimeMillis,
      Clock clock,
      Consumer<byte[]> resolver) {
    var f = issued.sources();
    return new AccountDevOperatorAuthority(
        true,
        "playable-dev",
        f.dsl,
        issued.actors(),
        f.fences,
        new AccountDevOperatorAuthority.TargetReadback() {
          @Override
          public void requireExactRequest(
              DevOperatorAction action, byte[] canonicalRequest, byte[] ownerRequest) {
            action.requireRequestBytes(canonicalRequest);
          }

          @Override
          public void resolveExpired(
              DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
            resolver.accept(ownerRequest);
          }

          @Override
          public DevOperatorTerminal readOriginal(
              DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
            var outcome = answer.get();
            if (outcome == null) throw new IllegalStateException("target unavailable");
            return new DevOperatorTerminal(
                grant.action(), outcome.outcome(), outcome.canonicalBytes());
          }
        },
        f.manager,
        clock,
        lifetimeMillis);
  }

  /** The tenant completion owner has its own proof; only its retained rows are needed here. */
  private static DevInitialDraftCreationRequest completedTenantRequest(IssuedCreator issued) {
    var f = issued.sources();
    UUID account = f.account.getAccountUuid();
    UUID intent = UUID.randomUUID(), creation = UUID.randomUUID(), born = UUID.randomUUID();
    byte[] result = "completed dev tenant".getBytes(StandardCharsets.UTF_8);
    String completed = DevOperatorAction.sha256(result);
    f.tx(() -> {
      f.dsl.execute("SET LOCAL session_replication_role = replica");
      f.dsl.execute(
          """
          INSERT INTO account_tenant_creation_original_intents (
              request_id, creation_operation_id, game_design_creation_request_id,
              initiating_account_uuid, target_namespace, source_game_tenant_key, name,
              recent_reauthentication_evidence_id, creator_party_id, consent_operation_id,
              consent_statement_version, affirmative_consent, game_design_request_digest,
              request_payload, request_digest)
          VALUES (?, ?, ?, ?, 'playable-dev', 'dev-tenant', 'Dev', gen_random_uuid(),
              gen_random_uuid(), gen_random_uuid(), 1, TRUE, ?, ?, ?)
          """,
          intent,
          creation,
          UUID.randomUUID(),
          account,
          DIGEST,
          result,
          completed);
      f.dsl.execute(
          """
          INSERT INTO account_dev_nonpaid_tenant_creation_completions (
              creation_operation_id, intent_request_id, tenant_uuid, policy_operation_id,
              policy_version, max_active_sessions, max_concurrent_game_instances,
              max_storage_bytes, maximum_refusals, terminal_payload, terminal_digest,
              result_payload, result_digest, audit_event_id, valid_before)
          VALUES (?, ?, ?, gen_random_uuid(), 'dev-nonpaid-tenant/v1', 2, 1, 1024, 2, ?, ?, ?, ?,
              gen_random_uuid(), clock_timestamp() + interval '1 hour')
          """,
          creation,
          intent,
          f.tenant,
          result,
          completed,
          result,
          completed);
      return null;
    });
    UUID gameRequest = UUID.randomUUID();
    var birth =
        new FreshTenantCreationEvidence(
            1,
            "playable-dev",
            gameRequest,
            born,
            DIGEST,
            f.tenant,
            1L,
            "dev-tenant",
            "NEW_GAME_ROW",
            GameTenantCreationDigest.evidenceDigest(
                "playable-dev",
                gameRequest,
                born,
                DIGEST,
                f.tenant,
                1L,
                "dev-tenant",
                "NEW_GAME_ROW"));
    return new DevInitialDraftCreationRequest(
        UUID.randomUUID(),
        UUID.randomUUID(),
        new Binding("playable-dev", gameRequest, creation, account, DIGEST, DIGEST),
        birth,
        completed,
        "Draft",
        UUID.randomUUID(),
        "tenant",
        "two-room",
        "Two Room");
  }

  private static <T> T asGameDesign(java.util.concurrent.Callable<T> action) throws Exception {
    return Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/game-design-service")
                .orElseThrow())
        .call(action);
  }

  private AccountControlUiOriginalOrderFixture fixture() throws Exception {
    return new AccountControlUiOriginalOrderFixture(
        postgres.getJdbcUrl(),
        postgres.getUsername(),
        postgres.getPassword(),
        redis.getHost(),
        redis.getMappedPort(6379),
        temporary);
  }
}
