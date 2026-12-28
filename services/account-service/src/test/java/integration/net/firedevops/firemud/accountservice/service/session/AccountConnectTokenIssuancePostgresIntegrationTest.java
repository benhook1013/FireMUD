package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.codec.ByteArrayCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.account.v1.AuthenticateRequest;
import net.firedevops.firemud.account.v1.AuthenticateResponse;
import net.firedevops.firemud.account.v1.FirstPartyConnectLogin;
import net.firedevops.firemud.account.v1.GameplayLoginSourceContext;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.accountservice.config.AccountTokenProperties;
import net.firedevops.firemud.accountservice.controller.AuthenticationExceptionHandler;
import net.firedevops.firemud.accountservice.controller.BrowserLogoutController;
import net.firedevops.firemud.accountservice.dto.CanonicalJoinScopeV2;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResult;
import net.firedevops.firemud.accountservice.dto.DemoTenantEntitlementRequest;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectIssuanceFenceCaptureRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectScopeRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountJoinOperationRepository;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository.TenantProvenanceKind;
import net.firedevops.firemud.accountservice.repository.AccountMembershipPairAuthorityRepository.VerifiedTenantProvenance;
import net.firedevops.firemud.accountservice.repository.AccountTenantAuthorityEventRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantEntitlementOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantIdentityResolver;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantMembershipRoleSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.ApprovedLegacyTenantAssociationRepository;
import net.firedevops.firemud.accountservice.repository.ConnectTokenRequestFingerprint;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.repository.LegacyTenantSourceEvidence;
import net.firedevops.firemud.accountservice.service.AccountCanonicalFirstJoinTerminalCoordinator;
import net.firedevops.firemud.accountservice.service.AccountMembershipAuthorityEventProducer;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.common.GlobalExceptionHandler;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Account rows, signing key, response encryption, LOGIN owner and Redis. The selected realm
 * and Gateway's readiness record are written directly, because Game Session and Gateway own them.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountConnectTokenIssuancePostgresIntegrationTest {
  private static final long FENCE = 7L;
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container static final GenericContainer<?> redis = redis().withNetworkAliases("connect-primary");

  @Container
  static final GenericContainer<?> replica =
      redis("--replicaof", "connect-primary", "6379").dependsOn(redis);

  @TempDir Path temporary;

  @Test
  void issuesOneTokenThatLogsInExactlyOnce() throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      assertThatThrownBy(() -> stack.issuer.issue(stack.scope, "too-early", stack.bearer))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure ->
                  assertThat(failure.getCode()).isEqualTo("CONNECT_REPLAY_PROTECTION_UNAVAILABLE"));
      stack.readiness("QUARANTINED", FENCE);
      assertThatThrownBy(() -> stack.issuer.issue(stack.scope, "too-early", stack.bearer))
          .hasMessageContaining("not open yet");
      assertThat(stack.operations()).isZero();

      stack.readiness("OPEN", FENCE);
      ConnectTokenResult issued = stack.issuer.issue(stack.scope, "browser-1", stack.bearer);
      assertThat(issued.replayed()).isFalse();
      assertThat(issued.accountId()).isEqualTo(stack.account.getAccountUuid());
      assertThat(issued.connectToken().length())
          .isLessThanOrEqualTo(GameplayConnectToken.MAX_COMPACT_BYTES);
      var verified = stack.verify(issued.connectToken());
      var source = verified.source();
      assertThat(source.accountId()).isEqualTo(stack.account.getAccountUuid());
      assertThat(source.tenantId()).isEqualTo(stack.sources.tenant);
      assertThat(source.realmId()).isEqualTo(stack.scope.realmId());
      assertThat(source.connectScopeId()).isEqualTo(stack.scope.connectScopeId());
      assertThat(source.replayAdmissionFence()).isEqualTo(Long.toString(FENCE));
      assertThat(source.sourceExpiresAtEpochSeconds() - verified.issuedAtSeconds())
          .isEqualTo(GameplayConnectToken.MAX_LIFETIME_SECONDS);

      // A lost answer is fetched again; a second token for the same request never exists.
      var again = stack.issuer.issue(stack.scope, "browser-1", stack.bearer);
      assertThat(again.replayed()).isTrue();
      assertThat(again.connectToken()).isEqualTo(issued.connectToken());
      assertThat(stack.operations()).isEqualTo(1);
      stack.assertTokenNotStoredInTheClear(issued.connectToken());

      UUID jti = UUID.fromString(source.connectTokenJti());
      UUID request = UUID.randomUUID();
      assertThat(stack.login(UUID.randomUUID(), UUID.randomUUID(), jti).getError().getCode())
          .isEqualTo("AUTH_INVALID_CREDENTIALS");
      assertThat(
              stack
                  .login(UUID.randomUUID(), stack.account.getAccountUuid(), UUID.randomUUID())
                  .getError()
                  .getCode())
          .isEqualTo("AUTH_INVALID_CREDENTIALS");
      UUID context = UUID.randomUUID();
      AuthenticateResponse login =
          stack.login(request, context, stack.account.getAccountUuid(), jti);
      assertThat(login.getError().getCode()).isEmpty();
      assertThat(login.getAccountId()).isEqualTo(stack.account.getAccountUuid().toString());
      assertThat(login.getAuthToken()).isNotEmpty();

      // The same LOGIN request gets its answer back; any other LOGIN finds the token used up.
      assertThat(stack.login(request, context, stack.account.getAccountUuid(), jti).getAuthToken())
          .isEqualTo(login.getAuthToken());
      assertThat(
              stack
                  .login(UUID.randomUUID(), stack.account.getAccountUuid(), jti)
                  .getError()
                  .getCode())
          .isEqualTo("AUTH_INVALID_CREDENTIALS");
    }
  }

  @Test
  void onlyOneOfTwoSimultaneousLoginsSpendsTheToken() throws Exception {
    try (var stack = new Stack(Clock.systemUTC());
        var threads = Executors.newFixedThreadPool(2)) {
      stack.readiness("OPEN", FENCE);
      UUID player = stack.account.getAccountUuid();
      var token = stack.issuer.issue(stack.scope, "two-logins", stack.bearer).connectToken();
      UUID jti = UUID.fromString(stack.verify(token).source().connectTokenJti());
      var requests = List.of(UUID.randomUUID(), UUID.randomUUID());
      var contexts = List.of(UUID.randomUUID(), UUID.randomUUID());
      var together = new CyclicBarrier(2);
      var logins =
          List.of(0, 1).stream()
              .map(i ->
                  threads.submit(() -> {
                    together.await(20, TimeUnit.SECONDS);
                    return stack.login(requests.get(i), contexts.get(i), player, jti);
                  }))
              .toList();
      var answers =
          List.of(logins.get(0).get(60, TimeUnit.SECONDS), logins.get(1).get(60, TimeUnit.SECONDS));

      assertThat(answers)
          .extracting(answer -> answer.getError().getCode())
          .containsExactlyInAnyOrder("", "AUTH_INVALID_CREDENTIALS");
      int winner = answers.get(0).getError().getCode().isEmpty() ? 0 : 1;
      assertThat(answers.get(winner).getAuthToken()).isNotEmpty();
      assertThat(
              stack.login(requests.get(winner), contexts.get(winner), player, jti).getAuthToken())
          .isEqualTo(answers.get(winner).getAuthToken());
    }
  }

  @Test
  void aClosedPageFinishesLogoutAfterTheLastCookieWindow() throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      stack.readiness("OPEN", FENCE);
      var web =
          MockMvcBuilders.standaloneSetup(new BrowserLogoutController(stack.logout))
              .setControllerAdvice(
                  new AuthenticationExceptionHandler(), new GlobalExceptionHandler())
              .build();
      String request = UUID.randomUUID().toString();
      var logout =
          post("/auth/logout")
              .header("Idempotency-Key", request)
              .header("Authorization", "Bearer " + stack.bearer);
      web.perform(post("/auth/logout").header("Idempotency-Key", request))
          .andExpect(status().isUnauthorized());
      web.perform(post("/auth/logout").header("Authorization", "Bearer " + stack.bearer))
          .andExpect(status().isBadRequest());
      String absent = stack.signIn();
      stack.sessions.removeAccountSessionByHash(
          stack.account.getId(), SessionServiceImpl.tokenHash(absent));
      web.perform(
              post("/auth/logout")
                  .header("Idempotency-Key", request)
                  .header("Authorization", "Bearer " + absent))
          .andExpect(status().isUnauthorized());

      var issued =
          stack.issuer(Clock.systemUTC(), 5_000L).issue(stack.scope, "closing", stack.bearer);
      web.perform(logout)
          .andExpect(status().isAccepted())
          .andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(jsonPath("$.data.ended").value(false));
      // No page retries while the last acceptance window elapses.
      var deadline =
          Instant.parse(issued.expiresAt()).plusMillis(GameplayConnectToken.MAX_CLOCK_SKEW_MILLIS);
      Thread.sleep(Math.max(0L, Duration.between(Instant.now(), deadline).toMillis() + 100L));
      stack.logout.reconcile();
      assertThat(
              stack
                  .sources
                  .dsl
                  .fetchSingle(
                      "SELECT committed_at IS NOT NULL AND confirmed_fence IS NOT NULL AS proved"
                          + " FROM browser_bootstrap_logout WHERE request_id=?",
                      UUID.fromString(request))
                  .get("proved", Boolean.class))
          .isTrue();
      web.perform(
              post("/auth/logout")
                  .header("Idempotency-Key", request)
                  .header("Authorization", "Bearer " + stack.bearer))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.ended").value(true));
    }
  }

  @Test
  void logoutBeforeCommitStopsAnIssuanceAlreadySigning() throws Exception {
    try (var stack = new Stack(Clock.systemUTC());
        var threads = Executors.newSingleThreadExecutor()) {
      stack.readiness("OPEN", FENCE);
      var pause = new Pause();
      var issuer = stack.issuer(pause.duringIssuance(2, stack.sources));
      var issuance = threads.submit(() -> issuer.issue(stack.scope, "late-cookie", stack.bearer));
      UUID request = UUID.randomUUID();
      try {
        pause.await();
        assertThat(stack.logout.logout(stack.bearer, request)).isTrue();
        assertThat(stack.logout.logout(stack.bearer, request)).isTrue();
        assertThat(stack.sessions.isAccountSessionActive(stack.account.getId(), stack.bearer))
            .isFalse();
      } finally {
        pause.resume.countDown();
      }
      assertThatThrownBy(() -> issuance.get(30, TimeUnit.SECONDS))
          .hasCauseInstanceOf(AuthenticationException.class);
      assertRefused(stack, "late-cookie", "CONNECT_CONTEXT_INVALID");
      assertRefused(stack, "new-request", "CONNECT_CONTEXT_INVALID");
      assertThat(
              stack
                  .sources
                  .dsl
                  .fetchSingle(
                      "SELECT count(*)::int FROM connect_token_issuance_operation WHERE"
                          + " account_uuid=? AND status='COMMITTED'",
                      stack.account.getAccountUuid())
                  .get(0, Integer.class))
          .isZero();
    }
  }

  @Test
  void logoutBehindIssuanceBlocksOnlyTheUnspentLoginsForThatSignIn() throws Exception {
    try (var stack = new Stack(Clock.systemUTC());
        var threads = Executors.newFixedThreadPool(2)) {
      stack.readiness("OPEN", FENCE);
      UUID account = stack.account.getAccountUuid();
      UUID login = UUID.randomUUID();
      UUID context = UUID.randomUUID();
      UUID spent = stack.jti(stack.issuer.issue(stack.scope, "used", stack.bearer));
      var playing = stack.login(login, context, account, spent);
      assertThat(playing.getAuthToken()).isNotEmpty();
      var unspent = stack.issuer.issue(stack.scope, "previous-cookie", stack.bearer);
      String other = stack.signIn();
      var untouched = stack.issuer.issue(stack.scope, "other-page", other);
      var pause = new Pause();
      var issuer = stack.issuer(pause.duringIssuance(3, stack.sources));
      var issuance = threads.submit(() -> issuer.issue(stack.scope, "racing-cookie", stack.bearer));
      UUID request = UUID.randomUUID();
      pause.await();

      var ending =
          threads.submit(() -> {
            return stack.logout.logout(stack.bearer, request);
          });
      try {
        // Observe the competing database lock request before letting the issuer commit.
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean waiting;
        do {
          waiting =
              Boolean.TRUE.equals(
                  stack
                      .sources
                      .dsl
                      .fetchSingle(
                          "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE"
                              + " ?=ANY(pg_blocking_pids(pid)))",
                          pause.issuerPid)
                      .get(0, Boolean.class));
          if (!waiting) Thread.sleep(20);
        } while (!waiting && System.nanoTime() < limit);
        assertThat(waiting).isTrue();
        assertThat(ending.isDone()).isFalse();
      } finally {
        pause.resume.countDown();
      }
      var late = issuance.get(30, TimeUnit.SECONDS);
      assertThat(ending.get(30, TimeUnit.SECONDS)).isFalse();
      for (var cookie : List.of(unspent, late)) {
        assertThat(stack.login(UUID.randomUUID(), account, stack.jti(cookie)).getError().getCode())
            .isEqualTo("AUTH_INVALID_CREDENTIALS");
      }
      assertThat(stack.login(login, context, account, spent).getAuthToken())
          .isEqualTo(playing.getAuthToken());
      assertThat(stack.sessions.isAccountSessionActive(stack.account.getId(), other)).isTrue();
      assertThat(stack.login(UUID.randomUUID(), account, stack.jti(untouched)).getError().getCode())
          .isEmpty();
      assertThatThrownBy(() -> stack.issuer.issue(stack.scope, "racing-cookie", other))
          .isInstanceOf(AuthenticationException.class);
      stack.issuer.issue(stack.scope, "another", other);
      assertThatThrownBy(() -> stack.logout.logout(stack.bearer, UUID.randomUUID()))
          .isInstanceOf(AuthenticationException.class);
      assertThat(stack.logout.logout(stack.bearer, request)).isFalse();
    }
  }

  /** The issuer checks time while claiming, while signing and again under the commit lock. */
  private static final class Pause {
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);

    private int issuerPid;

    Clock duringIssuance(int read, AccountControlUiOwnerSourcesFixture sources) {
      Clock clock = org.mockito.Mockito.mock(Clock.class);
      var calls = new AtomicInteger();
      org.mockito.Mockito.when(clock.millis())
          .thenAnswer(invocation -> {
            if (calls.incrementAndGet() == read) {
              if (read == 3)
                issuerPid =
                    sources.dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
              reached.countDown();
              if (!resume.await(30, TimeUnit.SECONDS))
                throw new AssertionError("Issuance did not resume");
            }
            return System.currentTimeMillis();
          });
      return clock;
    }

    void await() throws InterruptedException {
      assertThat(reached.await(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void simultaneousRequestsShareOneToken() throws Exception {
    try (var stack = new Stack(Clock.systemUTC());
        var threads = Executors.newFixedThreadPool(4)) {
      stack.readiness("OPEN", FENCE);
      Callable<ConnectTokenResult> issue =
          () -> stack.issuer.issue(stack.scope, "double-click", stack.bearer);
      var tokens =
          threads.invokeAll(List.of(issue, issue, issue, issue)).stream()
              .map(result -> {
                try {
                  return result.get().connectToken();
                } catch (Exception failure) {
                  throw new AssertionError(failure);
                }
              })
              .distinct()
              .toList();
      assertThat(tokens).hasSize(1);
      assertThat(stack.operations()).isEqualTo(1);
    }
  }

  @Test
  void endedSignInOrReopenedGatewayRefusesTheEarlierToken() throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      stack.readiness("OPEN", FENCE);
      var before = stack.issuer.issue(stack.scope, "before", stack.bearer);
      stack.readiness("OPEN", FENCE + 1);
      assertRefused(stack, "before", "RESPONSE_RECOVERY_EXPIRED");

      var current = stack.issuer.issue(stack.scope, "current", stack.bearer);
      stack.sources.tx(() -> {
        var account =
            stack
                .sources
                .accounts
                .findByAccountUuidForUpdate(stack.account.getAccountUuid())
                .orElseThrow();
        account.setPasswordHash(account.getPasswordHash() + "x");
        return stack.sources.accounts.save(account);
      });
      for (var token : List.of(before, current)) {
        UUID jti = UUID.fromString(stack.verify(token.connectToken()).source().connectTokenJti());
        assertThat(
                stack
                    .login(UUID.randomUUID(), stack.account.getAccountUuid(), jti)
                    .getError()
                    .getCode())
            .isEqualTo("AUTH_INVALID_CREDENTIALS");
      }
      // This direct write leaves no password-reset receipt, so Account answers nothing at all.
      assertRefused(stack, "current", "AUTH_UNAVAILABLE");
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void currentReadinessMustStillAuthorizeFreshAndStoredResponses(boolean replay) throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      stack.readiness("OPEN", FENCE);
      var original = replay ? stack.issuer.issue(stack.scope, "crossed-fence", stack.bearer) : null;
      var reads = new AtomicInteger();
      var gate =
          new AccountConnectTokenReplayReadiness(() -> {
            reads.incrementAndGet();
            return stack.client.connect(ByteArrayCodec.INSTANCE);
          });
      var observed = stack.issuer(Clock.systemUTC(), 30_000L, gate);
      assertThatThrownBy(() ->
              observed.issue(
                  stack.scope,
                  "crossed-fence",
                  stack.bearer,
                  () -> {
                    assertThat(
                            org.springframework.transaction.support
                                .TransactionSynchronizationManager.isActualTransactionActive())
                        .isFalse();
                    assertThat(stack.operations()).isEqualTo(1);
                    stack.readiness("OPEN", FENCE + 1);
                  }))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure ->
                  assertThat(failure.getCode()).isEqualTo("CONNECT_REPLAY_PROTECTION_UNAVAILABLE"));
      assertThat(reads.get()).isEqualTo(2);
      assertThat(stack.operations()).isEqualTo(1);
      // The advanced opening cannot get a replacement under the same request identity.
      assertRefused(stack, "crossed-fence", "RESPONSE_RECOVERY_EXPIRED");
      assertThat(stack.operations()).isEqualTo(1);
      if (original != null) {
        stack.assertTokenNotStoredInTheClear(original.connectToken());
      }
    }
  }

  @Test
  void joinRequiredIsRetainedAcrossExplicitJoinWithoutMintingAndExpiresWithoutReplacement()
      throws Exception {
    try (var stack = new Stack(Clock.systemUTC(), false)) {
      var refusal = stack.issuer.recordJoinRequired(stack.scope, "join-first", stack.bearer);
      assertThat(refusal.getCode()).isEqualTo("JOIN_REQUIRED");
      assertThat(stack.operations()).isEqualTo(1);
      var failed =
          stack.sources.dsl.fetchSingle(
              "SELECT op.status,op.failure_code,op.token_jti,op.token_hash,e.encrypted_response"
                  + " FROM connect_token_issuance_operation op JOIN connect_token_response_envelope"
                  + " e USING (operation_id) WHERE op.account_uuid=?",
              stack.account.getAccountUuid());
      assertThat(failed.get("status", String.class)).isEqualTo("FAILED");
      assertThat(failed.get("failure_code", String.class)).isEqualTo("JOIN_REQUIRED");
      assertThat(failed.get("token_jti")).isNull();
      assertThat(failed.get("token_hash")).isNull();
      assertThat(failed.get("encrypted_response", byte[].class)).isNotEmpty();

      String otherSignIn = stack.signIn();
      assertThatThrownBy(
              () -> stack.issuer.replayJoinRequired(stack.scope, "join-first", otherSignIn))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure -> assertThat(failure.getCode()).isEqualTo("IDEMPOTENCY_CONFLICT"));
      assertThatThrownBy(
              () -> stack.issuer.recordJoinRequired(stack.scope, "join-first", otherSignIn))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure -> assertThat(failure.getCode()).isEqualTo("IDEMPOTENCY_CONFLICT"));
      assertThat(stack.operations()).isEqualTo(1);
      // Even a direct SQL update cannot rebind a terminal refusal to a different sign-in.
      assertThatThrownBy(() ->
              stack.sources.tx(() -> {
                stack.sources.dsl.execute(
                    "UPDATE connect_token_issuance_operation SET bootstrap_token_hash=?"
                        + " WHERE account_uuid=? AND request_id='join-first'",
                    SessionServiceImpl.tokenHash(otherSignIn),
                    stack.account.getAccountUuid());
                return null;
              }))
          .hasMessageContaining("Connect bootstrap sign-in is immutable");

      stack.joinAction.run();
      // A failure replay does not require Gateway to be OPEN or membership to remain absent.
      assertThatThrownBy(
              () -> stack.issuer.replayJoinRequired(stack.scope, "join-first", stack.bearer))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              replay -> {
                assertThat(replay.getCode()).isEqualTo(refusal.getCode());
                assertThat(replay.getMessage()).isEqualTo(refusal.getMessage());
              });
      stack.readiness("OPEN", FENCE);
      assertRefused(stack, "join-first", "JOIN_REQUIRED");
      assertThat(stack.operations()).isEqualTo(1);
      var fresh = stack.issuer.issue(stack.scope, "after-join-new-request", stack.bearer);
      assertThat(fresh.connectToken()).isNotBlank();
      assertThat(stack.operations()).isEqualTo(2);
      assertThatThrownBy(() ->
              stack.sources.tx(() -> {
                stack.sources.dsl.execute(
                    "UPDATE connect_token_issuance_operation SET browser_accept_until="
                        + "browser_accept_until+interval '1 hour'"
                        + " WHERE account_uuid=? AND request_id='after-join-new-request'",
                    stack.account.getAccountUuid());
                return null;
              }))
          .hasMessageContaining("Connect browser acceptance deadline is immutable");

      var expired = stack.issuer(Clock.fixed(Instant.now().plusSeconds(61), ZoneOffset.UTC));
      assertThatThrownBy(() -> expired.replayJoinRequired(stack.scope, "join-first", stack.bearer))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure -> assertThat(failure.getCode()).isEqualTo("RESPONSE_RECOVERY_EXPIRED"));
      assertThat(stack.operations()).isEqualTo(2);
      // A pending logout fence denies even the same exact retained failure before cookie expiry.
      stack.logout.logout(stack.bearer, UUID.randomUUID());
      assertThatThrownBy(
              () -> stack.issuer.replayJoinRequired(stack.scope, "join-first", stack.bearer))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure -> assertThat(failure.getCode()).isEqualTo("CONNECT_CONTEXT_INVALID"));
      assertThat(stack.operations()).isEqualTo(2);
    }
  }

  @Test
  void failedJoinRefusalPersistenceRollsBackItsNewReceipt() throws Exception {
    try (var stack = new Stack(Clock.systemUTC(), false)) {
      var expired = stack.issuer(Clock.fixed(Instant.now().plusSeconds(61), ZoneOffset.UTC));
      assertThatThrownBy(
              () -> expired.recordJoinRequired(stack.scope, "expired-seal", stack.bearer))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure -> assertThat(failure.getCode()).isEqualTo("RESPONSE_RECOVERY_EXPIRED"));
      assertThat(stack.operations()).isZero();
    }
  }

  @Test
  void answerEndsWithTheToken() throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      stack.readiness("OPEN", FENCE);
      stack.issuer.issue(stack.scope, "slow", stack.bearer);
      var later =
          stack.issuer(Clock.fixed(Instant.now().plus(Duration.ofSeconds(31)), ZoneOffset.UTC));
      assertThatThrownBy(() -> later.issue(stack.scope, "slow", stack.bearer))
          .isInstanceOfSatisfying(
              AuthenticationException.class,
              failure -> assertThat(failure.getCode()).isEqualTo("RESPONSE_RECOVERY_EXPIRED"));
    }
  }

  /** The first attempt ended before it signed anything; its LOGIN deadline still holds. */
  @Test
  void aLateRetryGetsATokenNoLongerThanItsLoginIsAccepted() throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      stack.readiness("OPEN", FENCE);
      var request =
          ConnectTokenRequestFingerprint.lookup(
              stack.scope.accountId(),
              stack.scope.tenantId(),
              stack.scope.connectScopeId(),
              "late");
      Instant deadline =
          stack
              .sources
              .tx(() -> stack.tokens.claim(request, SessionServiceImpl.tokenHash(stack.bearer)))
              .recoveryExpiresAt();
      var late = stack.issuer(Clock.fixed(deadline.minusSeconds(10), ZoneOffset.UTC));

      var token = late.issue(stack.scope, "late", stack.bearer);

      assertThat(Instant.parse(token.expiresAt()))
          .isEqualTo(deadline.truncatedTo(ChronoUnit.SECONDS));
      assertSignedExpiry(stack, token);
    }
  }

  @Test
  void aConfiguredShorterLifetimeIsUsedAndOneOverTheLimitIsRefused() throws Exception {
    try (var stack = new Stack(Clock.systemUTC())) {
      stack.readiness("OPEN", FENCE);

      var token =
          stack.issuer(Clock.systemUTC(), 10_000L).issue(stack.scope, "short", stack.bearer);

      assertThat(
              Duration.between(Instant.parse(token.issuedAt()), Instant.parse(token.expiresAt())))
          .isEqualTo(Duration.ofSeconds(10));
      assertSignedExpiry(stack, token);
      for (long refused : new long[] {0L, 999L, 30_001L}) {
        assertThatThrownBy(() -> stack.issuer(Clock.systemUTC(), refused))
            .isInstanceOf(IllegalArgumentException.class);
      }
    }
  }

  private static void assertSignedExpiry(Stack stack, ConnectTokenResult token) {
    var verified =
        stack.verify(token.connectToken(), Instant.parse(token.issuedAt()).toEpochMilli());
    assertThat(verified.source().sourceExpiresAtEpochSeconds())
        .isEqualTo(Instant.parse(token.expiresAt()).getEpochSecond());
  }

  private static void assertRefused(Stack stack, String requestId, String code) {
    assertThatThrownBy(() -> stack.issuer.issue(stack.scope, requestId, stack.bearer))
        .isInstanceOfSatisfying(
            AuthenticationException.class,
            failure -> assertThat(failure.getCode()).isEqualTo(code));
  }

  private static GenericContainer<?> redis(String... extra) {
    var command =
        new java.util.ArrayList<>(
            List.of(
                "redis-server",
                "--bind",
                "0.0.0.0",
                "--protected-mode",
                "no",
                "--appendonly",
                "yes",
                "--appendfsync",
                "always"));
    command.addAll(List.of(extra));
    return new GenericContainer<>(TestContainerImages.redis())
        .withNetwork(NETWORK)
        .withExposedPorts(6379)
        .withCommand(command.toArray(String[]::new));
  }

  /** One player who has joined one tenant, with the issuer and LOGIN owners around them. */
  private final class Stack implements AutoCloseable {
    private final AccountControlUiOriginalOrderFixture original;
    private final AccountControlUiOwnerSourcesFixture sources;
    private final AccountPlayerAdmissionSharedOwnerFixture login;
    private final Account account;
    private final String namespace;
    private final RedisClient client;
    private final LettuceConnectionFactory connections;
    private final SessionService sessions;
    private final AccountPlayerBootstrapCallerVerifier callers;
    private final AccountBrowserLogout logout;
    private final String bearer;
    private final JwtUtil jwt =
        new JwtUtil(Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]), 120_000);
    private final AccountAuthoritySourceEvidenceRepository evidence;
    private final AccountCanonicalRuntimeMembershipSnapshotRepository memberships;
    private final AccountConnectTokenIssuanceRepository tokens;
    private final AccountResponseEnvelopeCryptography cryptography;
    private final CanonicalJoinScopeV2 scope;
    private final Runnable joinAction;
    private final AccountConnectTokenIssuanceOwner issuer;
    private final AccountGameplayAuthenticateReceiver receiver;

    private Stack(Clock clock) throws Exception {
      this(clock, true);
    }

    private Stack(Clock clock, boolean joinImmediately) throws Exception {
      original =
          new AccountControlUiOriginalOrderFixture(
              postgres.getJdbcUrl(),
              postgres.getUsername(),
              postgres.getPassword(),
              redis.getHost(),
              redis.getMappedPort(6379),
              temporary);
      sources = original.preparedOriginalCreator().sources();
      namespace = original.creationEvidence().targetNamespace();
      login =
          AccountPlayerAdmissionSharedOwnerFixture.freshGlobalPlayer(original, temporary, clock);
      account =
          sources.tx(() -> sources.accounts.findByAccountUuid(login.accountId()).orElseThrow());
      connections = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
      connections.afterPropertiesSet();
      RedisTemplate<String, Object> template = new RedisTemplate<>();
      template.setConnectionFactory(connections);
      template.afterPropertiesSet();
      sessions = new SessionServiceImpl(template, new AccountTokenProperties());
      callers = new AccountPlayerBootstrapCallerVerifier(jwt, sources.accounts, sessions);
      logout =
          new AccountBrowserLogout(
              sources.accounts, callers, sessions, sources.dsl, sources.manager);
      bearer = signIn();
      client = RedisClient.create(RedisURI.create(redis.getHost(), redis.getMappedPort(6379)));
      try (var connection = client.connect()) {
        connection.sync().del(GatewayConnectTokenReplayContract.READINESS_KEY);
      }
      var generations = new AccountAuthorityGenerationRepository(sources.dsl);
      var outbox = new AccountAuthorityOutboxRepository(sources.dsl);
      evidence = new AccountAuthoritySourceEvidenceRepository(sources.dsl, generations, outbox);
      var fresh = new FreshTenantIdentityAssociationRepository(sources.dsl, namespace);
      var pairs = new AccountMembershipPairAuthorityRepository(sources.dsl);
      var members =
          new AccountTenantMembershipRepository(sources.dsl, sources.accounts, fresh, pairs);
      var roles = new AccountTenantMembershipRoleSnapshotRepository(sources.dsl);
      var billing = new AccountTenantEntitlementOutboxRepository(sources.dsl);
      var tenantEvents =
          new AccountTenantAuthorityEventRepository(
              sources.dsl, outbox, billing, fresh, generations);
      memberships =
          new AccountCanonicalRuntimeMembershipSnapshotRepository(
              sources.accounts,
              generations,
              evidence,
              tenantEvents,
              fresh,
              members,
              pairs,
              roles,
              outbox);
      scope = scope();
      joinAction =
          prepareJoin(generations, outbox, fresh, pairs, members, roles, billing, tenantEvents);
      if (joinImmediately) joinAction.run();
      cryptography =
          new AccountResponseEnvelopeCryptography(
              new AccountResponseEnvelopeKeyring(keyring().toString()));
      tokens = new AccountConnectTokenIssuanceRepository(sources.dsl);
      issuer = issuer(clock);
      receiver =
          login.browserReceiver(
              namespace,
              new AccountConnectTokenLoginVerifier(
                  sources.accounts, tokens, sources.primary, sources.manager));
    }

    private String signIn() {
      String id = account.getAccountUuid().toString();
      String token =
          jwt.generateToken(
              id,
              Map.of(
                  "aud", "player-bootstrap", "accountId", id, "jti", UUID.randomUUID().toString()));
      sessions.storeAccountSession(account.getId(), token, 120_000);
      return token;
    }

    private UUID jti(ConnectTokenResult issued) {
      return UUID.fromString(verify(issued.connectToken()).source().connectTokenJti());
    }

    private AccountConnectTokenIssuanceOwner issuer(Clock clock) {
      return issuer(clock, 30_000L);
    }

    private AccountConnectTokenIssuanceOwner issuer(Clock clock, long lifetimeMs) {
      return issuer(
          clock,
          lifetimeMs,
          new AccountConnectTokenReplayReadiness(() -> client.connect(ByteArrayCodec.INSTANCE)));
    }

    private AccountConnectTokenIssuanceOwner issuer(
        Clock clock, long lifetimeMs, AccountConnectTokenReplayReadiness readiness) {
      return new AccountConnectTokenIssuanceOwner(
          callers,
          sources.accounts,
          tokens,
          new AccountConnectIssuanceFenceCaptureRepository(sources.dsl),
          evidence,
          memberships,
          original.signerFixture.signer,
          cryptography,
          readiness,
          sources.manager,
          lifetimeMs,
          clock);
    }

    private Runnable prepareJoin(
        AccountAuthorityGenerationRepository generations,
        AccountAuthorityOutboxRepository outbox,
        FreshTenantIdentityAssociationRepository fresh,
        AccountMembershipPairAuthorityRepository pairs,
        AccountTenantMembershipRepository members,
        AccountTenantMembershipRoleSnapshotRepository roles,
        AccountTenantEntitlementOutboxRepository billing,
        AccountTenantAuthorityEventRepository tenantEvents) {
      var creation = original.creationEvidence();
      var demos =
          new AccountDemoTenantEntitlementRepository(
              sources.dsl, fresh, generations, billing, tenantEvents);
      var scopes =
          new AccountConnectScopeRepository(
              sources.dsl,
              new AccountTenantIdentityResolver(
                  new ApprovedLegacyTenantAssociationRepository(
                      sources.dsl, new LegacyTenantSourceEvidence(sources.dsl), namespace),
                  namespace),
              fresh);
      var joins = new AccountJoinOperationRepository(sources.dsl, scopes);
      var terminal =
          new AccountCanonicalFirstJoinTerminalCoordinator(
              sources.accounts,
              joins,
              members,
              roles,
              outbox,
              pairs,
              new AccountAuditOutboxRepository(sources.dsl),
              new AccountMembershipAuthorityEventProducer(
                  joins,
                  sources.accounts,
                  pairs,
                  members,
                  roles,
                  generations,
                  outbox,
                  evidence,
                  tenantEvents,
                  demos));
      String request = UUID.randomUUID().toString();
      var demo =
          sources.tx(() -> {
            sources.accounts.findByAccountUuidForUpdate(account.getAccountUuid()).orElseThrow();
            generations.initialize(
                AuthorityScope.membership(account.getAccountUuid(), sources.tenant));
            members.prepareFreshCreatorAbsence(account.getAccountUuid(), sources.tenant);
            return demos.provision(
                new DemoTenantEntitlementRequest(
                    UUID.randomUUID(),
                    sources.tenant,
                    creation.creationRequestId(),
                    creation.requestDigest(),
                    null,
                    null,
                    null,
                    true,
                    true,
                    true,
                    true,
                    new DemoTenantEntitlementRequest.Quotas(3, 2, 4096)),
                creation);
          });
      sources.tx(() -> {
        sources.accounts.findByAccountUuidForUpdate(account.getAccountUuid()).orElseThrow();
        scopes.insertCanonical(
            account.getId(),
            scope,
            new VerifiedTenantProvenance(
                null,
                TenantProvenanceKind.FRESH_GAME_DESIGN,
                creation.operationId(),
                creation.evidenceDigest()));
        return null;
      });
      return () ->
          sources.tx(() -> {
            sources.accounts.findByAccountUuidForUpdate(account.getAccountUuid()).orElseThrow();
            joins.insertCanonicalIntent(request, scope, "browser-test");
            joins.bindCanonicalPolicyEvidence(
                request, scope, "browser-test", demo.allowPublicJoin(), demo.entitlementVersion());
            return terminal.commitCanonicalFirstJoin(scope, request, "browser-test");
          });
    }

    /** Signed like Account's own scope, so the connect token has its real size. */
    private CanonicalJoinScopeV2 scope() {
      UUID realm = UUID.randomUUID();
      UUID stateNamespace = UUID.randomUUID();
      UUID instance = UUID.randomUUID();
      Instant from = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(5);
      Instant until = from.plusSeconds(120);
      var claims = new HashMap<String, Object>();
      claims.put("aud", "bootstrap-connect-scope");
      claims.put("jti", UUID.randomUUID().toString());
      claims.put("accountId", account.getAccountUuid().toString());
      claims.put("tenantId", sources.tenant.toString());
      claims.put("tenantSlug", "walking-school-and-forest");
      claims.put("worldSlug", "walking-school-and-forest");
      claims.put("realmId", realm.toString());
      claims.put("realmSlug", "production");
      claims.put("playableStateNamespaceId", stateNamespace.toString());
      claims.put("playableStateScope", "SHARED");
      claims.put("gameInstanceId", instance.toString());
      claims.put("catalogRevision", 7L);
      claims.put("pointerVersion", 3L);
      claims.put("evaluatedAt", from.toString());
      claims.put("connectScopeExpiresAt", until.toString());
      claims.put("targetClass", "PUBLIC_PRODUCTION");
      claims.put("scopeDigestVersion", 2L);
      String token =
          new JwtUtil(Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]), 120_000)
              .generateToken(account.getAccountUuid().toString(), until, claims);
      return new CanonicalJoinScopeV2(
          token,
          account.getAccountUuid(),
          sources.tenant,
          realm,
          "walking-school-and-forest",
          "walking-school-and-forest",
          "production",
          stateNamespace,
          "SHARED",
          instance,
          7L,
          3L,
          from.toString(),
          until.toString());
    }

    private Path keyring() throws Exception {
      Path root = Files.createTempDirectory(temporary, "connect-keyring-").toAbsolutePath();
      Files.writeString(
          root.resolve("keyring"),
          "firemud-account-response-envelope-keyring-v1\nactive connect "
              + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32])
              + "\n",
          StandardCharsets.US_ASCII);
      return root;
    }

    private void readiness(String state, long fence) {
      long now = System.currentTimeMillis();
      var fields = new HashMap<String, String>();
      fields.put(GatewayConnectTokenReplayContract.STATE, state);
      fields.put(GatewayConnectTokenReplayContract.FENCE, Long.toString(fence));
      fields.put(
          GatewayConnectTokenReplayContract.QUARANTINE_STARTED_AT, Long.toString(now - 60_000));
      fields.put(
          GatewayConnectTokenReplayContract.QUARANTINE_CUTOFF_IAT, Long.toString(now / 1_000 - 60));
      fields.put(GatewayConnectTokenReplayContract.QUARANTINE_UNTIL, Long.toString(now - 1_000));
      if ("OPEN".equals(state)) {
        fields.put(GatewayConnectTokenReplayContract.OPENED_AT, Long.toString(now));
      }
      fields.put(GatewayConnectTokenReplayContract.REDIS_RUN_ID, "a".repeat(40));
      try (var connection = client.connect()) {
        connection.sync().del(GatewayConnectTokenReplayContract.READINESS_KEY);
        connection.sync().hset(GatewayConnectTokenReplayContract.READINESS_KEY, Map.copyOf(fields));
      }
    }

    private GameplayConnectToken.Verified verify(String token) {
      return verify(token, System.currentTimeMillis());
    }

    private GameplayConnectToken.Verified verify(String token, long nowMillis) {
      var keys = login.trustedJwksSource();
      var cache =
          new AccountPublicJwksCache(
              keys, keys.sourceIdentity(), Clock.systemUTC(), Duration.ofSeconds(30));
      return GameplayConnectToken.verify(token, cache::keyFor, nowMillis, 5_000);
    }

    private AuthenticateResponse login(UUID requestId, UUID accountId, UUID jti) {
      return login(requestId, UUID.randomUUID(), accountId, jti);
    }

    private AuthenticateResponse login(UUID requestId, UUID contextId, UUID accountId, UUID jti) {
      var request =
          AuthenticateRequest.newBuilder()
              .setRequestId(requestId.toString())
              .setConnectLogin(
                  FirstPartyConnectLogin.newBuilder()
                      .setAccountId(accountId.toString())
                      .setConnectTokenJti(jti.toString()))
              .setSourceContext(
                  GameplayLoginSourceContext.newBuilder()
                      .setCallerContextId(contextId.toString())
                      .setCanonicalClientAddress("203.0.113.10")
                      .setTransportClass(
                          GameplayLoginTransportClass
                              .GAMEPLAY_LOGIN_TRANSPORT_CLASS_FIRST_PARTY_WEB))
              .build();
      var peer =
          GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + namespace + "/sa/game-session-service")
              .orElseThrow();
      var answer = new java.util.concurrent.atomic.AtomicReference<AuthenticateResponse>();
      Context.current()
          .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
          .run(() ->
              receiver.authenticate(
                  request,
                  new StreamObserver<>() {
                    @Override
                    public void onNext(AuthenticateResponse value) {
                      answer.set(value);
                    }

                    @Override
                    public void onError(Throwable failure) {
                      throw new AssertionError(login.ownerObservations().toString(), failure);
                    }

                    @Override
                    public void onCompleted() {}
                  }));
      return answer.get();
    }

    private int operations() {
      return sources
          .dsl
          .fetchSingle(
              "SELECT count(*)::int FROM connect_token_issuance_operation WHERE account_uuid=?",
              account.getAccountUuid())
          .get(0, Integer.class);
    }

    private void assertTokenNotStoredInTheClear(String token) {
      var row =
          sources.dsl.fetchSingle(
              "SELECT op.issuance_evidence,e.encrypted_response,e.authenticated_binding"
                  + " FROM connect_token_issuance_operation op"
                  + " JOIN connect_token_response_envelope e USING (operation_id)"
                  + " WHERE op.account_uuid=?",
              account.getAccountUuid());
      for (int column = 0; column < 3; column++) {
        assertThat(new String(row.get(column, byte[].class), StandardCharsets.ISO_8859_1))
            .doesNotContain(token);
      }
    }

    @Override
    public void close() {
      connections.destroy();
      client.shutdown();
      original.close();
    }
  }
}
