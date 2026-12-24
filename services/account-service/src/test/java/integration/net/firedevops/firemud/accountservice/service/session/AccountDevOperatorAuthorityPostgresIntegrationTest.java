package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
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

  private static AccountDevOperatorAuthority owner(
      IssuedCreator issued, AtomicReference<DevInitialDraftOutcome> answer, long lifetimeMillis) {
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
          public DevOperatorTerminal readOriginal(
              DevOperatorGrant grant, byte[] canonicalRequest, byte[] ownerRequest) {
            var outcome = answer.get();
            if (outcome == null) throw new IllegalStateException("target unavailable");
            return new DevOperatorTerminal(
                grant.action(), outcome.outcome(), outcome.canonicalBytes());
          }
        },
        f.manager,
        Clock.systemUTC(),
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
