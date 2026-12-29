package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.BrowserSignInRefusal;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapRequest;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapResponse;
import net.firedevops.firemud.accountservice.service.AccountService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicy.Signals;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbusePolicySource;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Backend;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Buckets;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService.Transport;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseSubjectKeys.DigestKey;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountBrowserSignInGrpcService;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** The playtest's own limits over counters in memory; the Redis scripts have their own tests. */
final class AccountFirstWalkPlayerSignInLimitsTest {
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-26T00:00:00Z"), ZoneOffset.UTC);
  private static final String OWNER = "owner@example.test";
  private static final String HOME = "203.0.113.7";
  private static final String ELSEWHERE = "198.51.100.9";

  private final DigestKey key = new DigestKey("sign-in-test", new byte[32]);
  private final Counters counters = new Counters();
  private final AccountPlayerSignInLimits limits = limits();
  private int checks;

  @AfterEach
  void closeKey() {
    key.close();
  }

  @Test
  void bothPlayerPoliciesReservePartOfTheSharedSubjectCeilingForOperators() {
    var operator = AccountFirstWalkCredentialAbuse.POLICY;
    assertThat(operator.maximumActiveSubjects()).isEqualTo(16_384);
    assertThat(operator.maximumMemoryBytes()).isEqualTo(64L * 1024 * 1024);
    for (var player :
        java.util.List.of(
            AccountFirstWalkCredentialAbuse.PLAYERS,
            AccountFirstWalkCredentialAbuse.SHARED_ENTRY)) {
      assertThat(player.maximumActiveSubjects()).isEqualTo(13_107);
      assertThat(player.maximumMemoryBytes()).isEqualTo(operator.maximumMemoryBytes());
      assertThat(player.maximumBucketMemoryBytes()).isEqualTo(operator.maximumBucketMemoryBytes());
    }
  }

  @Test
  void repeatedWrongPasswordsStopThatAddressButNotTheOwner() {
    for (int i = 0; i < 5; i++) wrong(ELSEWHERE, OWNER);

    assertThat(right(ELSEWHERE, OWNER)).isEqualTo("AUTH_RETRY_LATER");
    assertThat(checks).isEqualTo(5);
    assertThat(right(ELSEWHERE, "other@example.test")).isEqualTo("signed in");
    assertThat(right(HOME, OWNER)).isEqualTo("signed in");
    wrong(HOME, OWNER);
    assertThat(right(HOME, OWNER)).isEqualTo("signed in");
  }

  @Test
  void failuresAcrossFiveAddressesDoNotBlockAFreshAddress() {
    for (int i = 1; i <= 5; i++) wrong("192.0.2." + i, OWNER);

    assertThat(right("192.0.2.6", OWNER)).isEqualTo("signed in");
    assertThat(checks).isEqualTo(6);

    for (int i = 0; i < 5; i++) wrong(HOME, "other@example.test");
    assertThat(right(HOME, "other@example.test")).isEqualTo("AUTH_RETRY_LATER");
    assertThat(checks).isEqualTo(11);
  }

  @Test
  void browserAbuseDependencyFailureUsesUnavailableTransportWithStructuredCode() throws Exception {
    counters.available = false;
    var accounts = Mockito.mock(AccountService.class);
    var service = new AccountBrowserSignInGrpcService(accounts, limits);
    @SuppressWarnings("unchecked")
    StreamObserver<IssuePlayerBootstrapResponse> observer = Mockito.mock(StreamObserver.class);

    asGateway(service, observer);

    var failure = ArgumentCaptor.forClass(Throwable.class);
    Mockito.verify(observer).onError(failure.capture());
    Mockito.verifyNoMoreInteractions(observer);
    Mockito.verifyNoInteractions(accounts);
    assertThat(Status.fromThrowable(failure.getValue()).getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
    var status = StatusProto.fromThrowable(failure.getValue());
    assertThat(status.getDetailsCount()).isEqualTo(1);
    var detail = status.getDetails(0).unpack(ErrorDetail.class);
    assertThat(detail.getCode()).isEqualTo(AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE);
    assertThat(detail.getMessage()).isEqualTo("Authentication is unavailable");
  }

  @Test
  void browserWrongPasswordRemainsATypedOrdinaryRefusal() {
    var accounts = Mockito.mock(AccountService.class);
    Mockito.when(accounts.issuePlayerBootstrap(OWNER, "wrong-password"))
        .thenThrow(
            new AuthenticationException(AuthenticationErrorCodes.INVALID_CREDENTIALS, "Denied"));
    var service = new AccountBrowserSignInGrpcService(accounts, limits);
    @SuppressWarnings("unchecked")
    StreamObserver<IssuePlayerBootstrapResponse> observer = Mockito.mock(StreamObserver.class);

    asGateway(service, observer);

    Mockito.verify(observer)
        .onNext(
            IssuePlayerBootstrapResponse.newBuilder()
                .setRefusal(BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_INVALID_CREDENTIALS)
                .build());
    Mockito.verify(observer).onCompleted();
    Mockito.verifyNoMoreInteractions(observer);
  }

  @ParameterizedTest
  @ValueSource(longs = {1L, 1_501L, 2_000L, 9_007_199_254_740_991L})
  void browserThrottleRetainsExactOwnerRetryMillis(long millis) {
    assertBrowserThrottle(AuthenticationException.retryLater(millis), millis);
  }

  @Test
  void browserLegacyContentionGetsOneSecondHint() {
    assertBrowserThrottle(
        new AuthenticationException(AuthenticationErrorCodes.RETRY_LATER, "Denied"), 1_000L);
  }

  private void assertBrowserThrottle(AuthenticationException denial, long expectedMillis) {
    var accounts = Mockito.mock(AccountService.class);
    Mockito.when(accounts.issuePlayerBootstrap(OWNER, "wrong-password")).thenThrow(denial);
    var service = new AccountBrowserSignInGrpcService(accounts, limits);
    @SuppressWarnings("unchecked")
    StreamObserver<IssuePlayerBootstrapResponse> observer = Mockito.mock(StreamObserver.class);

    asGateway(service, observer);

    Mockito.verify(observer)
        .onNext(
            IssuePlayerBootstrapResponse.newBuilder()
                .setRefusal(BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_RETRY_LATER)
                .addRetryAfterMillis(expectedMillis)
                .build());
    Mockito.verify(observer).onCompleted();
    Mockito.verifyNoMoreInteractions(observer);
  }

  private static void asGateway(
      AccountBrowserSignInGrpcService service,
      StreamObserver<IssuePlayerBootstrapResponse> observer) {
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/spring-cloud-gateway")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() ->
            service.issuePlayerBootstrap(
                IssuePlayerBootstrapRequest.newBuilder()
                    .addAccountIdentifier(OWNER)
                    .addSecret("wrong-password")
                    .addCanonicalClientAddress(HOME)
                    .build(),
                observer));
  }

  @Test
  void theAddressAndTheNameAreCountedSeparately() {
    for (int i = 0; i < 5; i++) wrong(ELSEWHERE, OWNER);
    for (int i = 0; i < 4; i++) wrong(HOME, "mistyped" + i + "@example.test");
    assertThat(right(HOME, OWNER)).isEqualTo("signed in");

    wrong(HOME, "another@example.test");

    assertThat(right(HOME, OWNER)).isEqualTo("AUTH_RETRY_LATER");
    assertThat(right(HOME, "another@example.test")).isEqualTo("signed in");
  }

  @Test
  void tryingManyNamesStopsThatAddressOnly() {
    for (int i = 0; i < 20; i++) wrong("2001:db8:1:2::" + (i + 1), "name" + i + "@example.test");

    assertThat(right("2001:db8:1:2::ffff", OWNER)).isEqualTo("AUTH_RETRY_LATER");
    assertThat(right("2001:db8:1:3::1", OWNER)).isEqualTo("signed in");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"127.0.0.1", "10.42.0.1"})
  void clientsThatShareOneAddressAreLimitedByNameOnly(String shared) {
    for (int i = 0; i < 25; i++) wrong(shared, "name" + i + "@example.test");
    for (int i = 0; i < 5; i++) wrong(shared, "guessed@example.test");

    assertThat(right(shared, "GUESSED@example.test ")).isEqualTo("AUTH_RETRY_LATER");
    assertThat(right(shared, OWNER)).isEqualTo("signed in");
    assertThat(right(HOME, "guessed@example.test")).isEqualTo("signed in");
  }

  @Test
  void onlyAWrongPasswordCounts() {
    for (int i = 0; i < 30; i++) {
      assertThat(right(HOME, OWNER)).isEqualTo("signed in");
      assertThat(refused(HOME, OWNER, "AUTH_ACCOUNT_LOCKED")).isEqualTo("AUTH_ACCOUNT_LOCKED");
    }
  }

  @Test
  void withoutWorkingCountersNobodySignsIn() {
    counters.failuresRecorded = false;
    assertThat(refused(HOME, OWNER, "AUTH_INVALID_CREDENTIALS"))
        .isEqualTo("AUTH_ABUSE_CONTROL_UNAVAILABLE");
    checks = 0;
    counters.available = false;
    assertThat(right(HOME, OWNER)).isEqualTo("AUTH_ABUSE_CONTROL_UNAVAILABLE");
    assertThat(right(null, OWNER)).isEqualTo("AUTH_ABUSE_CONTROL_UNAVAILABLE");
    assertThat(checks).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"\t", "\n", "\r", "\r\n"})
  void existingControlCharacterUsernamesAreAdmittedAndStillLimitedByCanonicalName(String control) {
    String username = "legacy" + control + "name";
    assertThat(right(null, username)).isEqualTo("signed in");
    for (int i = 0; i < 5; i++) wrong(null, username);
    assertThat(checks).isEqualTo(6);
    assertThat(right(null, " LEGACY" + control + "NAME ")).isEqualTo("AUTH_RETRY_LATER");
    assertThat(checks).isEqualTo(6);
    assertThat(right(null, "legacy name")).isEqualTo("signed in");
    assertThat(checks).isEqualTo(7);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {" ", "nul\000name", "\000name", "bad\ud800name"})
  void anUnusableNameIsRefusedWithoutACheck(String name) {
    assertThat(right(HOME, name)).isEqualTo("AUTH_INVALID_CREDENTIALS");
    assertThat(checks).isZero();
  }

  private void wrong(String address, String name) {
    assertThat(refused(address, name, "AUTH_INVALID_CREDENTIALS"))
        .isEqualTo("AUTH_INVALID_CREDENTIALS");
  }

  private String refused(String address, String name, String code) {
    return signIn(address, name, code);
  }

  private String right(String address, String name) {
    return signIn(address, name, null);
  }

  private String signIn(String address, String name, String denial) {
    var refusal =
        catchThrowableOfType(
            AuthenticationException.class,
            () ->
                assertThat(
                        limits.signIn(
                            address,
                            Transport.TCP_PROXY,
                            name,
                            () -> {
                              checks++;
                              if (denial != null)
                                throw new AuthenticationException(denial, "Denied");
                              return "signed in";
                            }))
                    .isEqualTo("signed in"));
    return refusal == null ? "signed in" : refusal.getCode();
  }

  private AccountPlayerSignInLimits limits() {
    var beans = new StaticListableBeanFactory();
    beans.addBean(
        "attempts",
        new AccountPlayerSignInLimits.Attempts(
            service(AccountFirstWalkCredentialAbuse.PLAYERS),
            service(AccountFirstWalkCredentialAbuse.SHARED_ENTRY)));
    return new AccountPlayerSignInLimits(
        beans.getBeanProvider(AccountPlayerSignInLimits.Attempts.class));
  }

  private AccountCredentialAbuseService service(AccountCredentialAbusePolicy policy) {
    return new AccountCredentialAbuseService(
        AccountCredentialAbusePolicySource.controlled(policy, key), counters, CLOCK);
  }

  private static final class Counters implements Backend {
    private final Map<String, Long> counts = new HashMap<>();
    private boolean available = true;
    private boolean failuresRecorded = true;

    @Override
    public Signals admit(AccountCredentialAbusePolicy policy, Buckets buckets, Instant now) {
      if (!available) return null;
      return new Signals(
          counts.getOrDefault(buckets.source().redisKey(), 0L),
          counts.getOrDefault(buckets.candidate().redisKey(), 0L),
          counts.merge(buckets.pressure(), 1L, Long::sum));
    }

    @Override
    public boolean recordFailure(
        AccountCredentialAbusePolicy policy, Buckets buckets, Instant now) {
      if (!failuresRecorded) return false;
      counts.merge(buckets.source().redisKey(), 1L, Long::sum);
      counts.merge(buckets.candidate().redisKey(), 1L, Long::sum);
      return true;
    }
  }
}
