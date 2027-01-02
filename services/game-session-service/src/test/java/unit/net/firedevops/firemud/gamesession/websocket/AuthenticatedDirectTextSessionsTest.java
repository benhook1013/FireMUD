package net.firedevops.firemud.gamesession.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.firedevops.firemud.common.account.authority.RuntimeMembershipAuthorityEvidenceValidator;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionPlayerCommands;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureInitialAccountBarrier;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.RegionalPlay;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.InstalledFixtureActorPlacement;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.apache.tomcat.websocket.Constants;
import org.apache.tomcat.websocket.WsSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;

/** Process-local custody proof with controlled Account result/cleanup sources, not admission. */
class AuthenticatedDirectTextSessionsTest {
  private final AuthenticatedDirectTextSessions sessions = new AuthenticatedDirectTextSessions();

  @ParameterizedTest
  @CsvSource({
    "AUTH_INVALID_CREDENTIALS, INVALID_CREDENTIALS",
    "AUTH_ACCOUNT_LOCKED, ACCOUNT_LOCKED",
    "AUTH_RETRY_LATER, RETRY_LATER",
    "IDEMPOTENCY_CONFLICT, IDEMPOTENCY_CONFLICT",
    "RESPONSE_RECOVERY_EXPIRED, RESPONSE_RECOVERY_EXPIRED",
    "AUTH_UNAVAILABLE, UNAVAILABLE",
    "CUSTODY_LOST, UNAVAILABLE",
    "LOGIN_UNAVAILABLE, UNAVAILABLE",
    "DEADLINE_EXCEEDED, UNAVAILABLE",
    "untrusted-owner-diagnostic, UNAVAILABLE",
    ", UNAVAILABLE"
  })
  void rejectedLoginPreservesOnlyBoundedDecisionsThroughTheReceiver(
      String ownerCode, String publicCode) throws Exception {
    var socket = socket();
    sessions.open(socket);
    var outcome = mock(InitialGameplayLoginOwner.Outcome.class);
    when(outcome.status()).thenReturn(InitialGameplayLoginOwner.Status.CLEANUP_ACCOUNT_NO_TOKEN);
    when(outcome.failureCode()).thenReturn(Optional.ofNullable(ownerCode));
    var owner = mock(InitialGameplayLoginOwner.class);
    when(owner.receive(any())).thenReturn(outcome);
    var beans = new StaticListableBeanFactory(Map.of("login", owner));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));

    var result =
        receiver.receive(
            socket,
            new TextCommand(
                TextCommandType.LOGIN,
                List.of("player@example.test", "transient-secret"),
                "LOGIN player@example.test transient-secret"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo(publicCode);
    assertThat(result.commandResult().errorMessage())
        .doesNotContain("transient-secret", "untrusted-owner-diagnostic");
    if ("UNAVAILABLE".equals(publicCode)) {
      assertThat(result.commandResult().errorMessage())
          .isEqualTo("Authenticated gameplay authority unavailable");
    }
    verify(outcome, never()).withOwnedPrivateResult(any());
    var laterBorrow =
        receiver.receive(
            socket, new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo"));
    assertThat(laterBorrow.commandResult().errorCode()).isEqualTo("LOGIN_REQUIRED");
    verify(outcome).close();
    sessions.close(socket, CloseStatus.NORMAL);
  }

  @ParameterizedTest
  @EnumSource(
      value = TextCommandType.class,
      names = {"REALMS", "JOIN"})
  void missingLoginIsActionableButClosedCustodyRemainsUnavailable(TextCommandType type)
      throws Exception {
    var socket = socket();
    sessions.open(socket);
    var beans = new StaticListableBeanFactory();
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var command = new TextCommand(type, List.of("demo"), type + " demo");

    var missingLogin = receiver.receive(socket, command);

    assertThat(missingLogin.commandResult().errorCode()).isEqualTo("LOGIN_REQUIRED");
    assertThat(missingLogin.commandResult().errorMessage()).contains("LOGIN <email> <password>");
    sessions.close(socket, CloseStatus.NORMAL);

    var closedCustody = receiver.receive(socket, command);

    assertThat(closedCustody.commandResult().errorCode()).isEqualTo("UNAVAILABLE");
    assertThat(closedCustody.commandResult().errorMessage())
        .isEqualTo("Authenticated gameplay authority unavailable");
  }

  @Test
  void rejectedLoginErasesCredentialsAndRetainsCleanupOwnership() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var outcome = mock(InitialGameplayLoginOwner.Outcome.class);
    when(outcome.status()).thenReturn(InitialGameplayLoginOwner.Status.CLEANUP_HELD);
    when(outcome.failureCode()).thenReturn(Optional.of("AUTH_INVALID_CREDENTIALS"));
    var owner = mock(InitialGameplayLoginOwner.class);
    when(owner.receive(any())).thenReturn(outcome);
    char[] secret = "transient-private-secret".toCharArray();

    assertThatThrownBy(() -> sessions.require(socket).login(owner, "player@example.test", secret))
        .isInstanceOf(AuthenticatedDirectTextSessions.LoginRejectedException.class)
        .hasMessage("Authenticated gameplay LOGIN was rejected");

    assertThat(secret).containsOnly('\0');
    verify(outcome).close();
    sessions.close(socket, CloseStatus.NORMAL);
    verify(outcome, org.mockito.Mockito.times(1)).close();
  }

  @Test
  void exactConnectionOwnsIdenticalPrivateResultOnlyInsideBorrow() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var fixture = fixture();
    var connection = sessions.require(socket);
    char[] secret = "transient-private-secret".toCharArray();
    connection.login(fixture.owner(), "player@example.test", secret);
    assertThat(secret).containsOnly('\0');
    assertThat(
            connection.<Boolean>withLogin((original, result) -> {
              assertThat(result).isSameAs(fixture.result());
              assertThatThrownBy(() -> sessions.close(socket, CloseStatus.NORMAL))
                  .isInstanceOf(IllegalStateException.class);
              assertThatThrownBy(sessions::closeAll).isInstanceOf(IllegalStateException.class);
              assertThat(sessions.require(socket)).isSameAs(connection);
              return connection.withCurrent(
                  original, result, transport -> transport.transportSessionId().equals("42"));
            }))
        .isTrue();
    assertThatThrownBy(
            () -> connection.withCurrent(fixture.original(), fixture.result(), transport -> true))
        .isInstanceOf(IllegalStateException.class);
    sessions.close(socket, CloseStatus.NORMAL);
    verify(fixture.cleanup()).abandonAndRetire(fixture.original());
    assertThatThrownBy(fixture.result()::compactJwtBytes).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> sessions.require(socket)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void ordinaryPendingBlocksSameConnectionLoginUntilOwnerProvesLocalExpiry() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var previous = fixture();
    var fresh = fixture();
    var connection = sessions.require(socket);
    connection.login(previous.owner(), "player@example.test", "old-secret".toCharArray());
    var pending = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    connection.ordinaryAttempt = pending;
    assertThat(connection.beginCommand()).isTrue();
    try {
      char[] denied = "fresh-secret".toCharArray();
      assertThatThrownBy(
              () -> connection.login(fresh.owner(), ordinary, "player@example.test", denied))
          .isInstanceOf(IllegalStateException.class);
      assertThat(denied).containsOnly('\0');
      assertThat(connection.ordinaryAttempt).isSameAs(pending);
      verify(fresh.owner(), never()).receive(any());
      verify(previous.cleanup(), never()).abandonAndRetire(previous.original());

      when(ordinary.mayReplaceExpiredLocalAttempt(pending)).thenReturn(true);
      connection.login(
          fresh.owner(), ordinary, "player@example.test", "fresh-secret".toCharArray());
      assertThat(connection.ordinaryAttempt).isNull();
      assertThat(connection.admittedOrdinary).isNull();
      assertThat(connection.<Boolean>withLogin((original, result) -> result == fresh.result()))
          .isTrue();
      verify(fresh.owner()).receive(any());
      verify(previous.cleanup()).abandonAndRetire(previous.original());
    } finally {
      connection.endCommand();
      sessions.close(socket, CloseStatus.NORMAL);
    }
  }

  @Test
  void noEffectsCancellationClearsOnlyTheExactLocalLatchUnderCommandCustody() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var previous = fixture();
    var connection = sessions.require(socket);
    connection.login(previous.owner(), "player@example.test", "secret".toCharArray());
    var pending = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    var scope = mock(DirectTextAuthenticatedLobbyScope.class);
    var joinId = UUID.randomUUID();
    connection.ordinaryAttempt = pending;
    connection.ordinaryPlaySelector = "original";
    connection.selectedScope = scope;
    connection.joinedOrdinary = new AuthenticatedDirectTextSessions.JoinedOrdinary(scope, joinId);
    try {
      assertThatThrownBy(() -> connection.cancelExpiredUnstartedOrdinary(ordinary))
          .isInstanceOf(IllegalStateException.class);
      verify(ordinary, never()).cancelExpiredUnstartedAttempt(any(), any(), any());
      assertThat(connection.beginCommand()).isTrue();
      try {
        connection.cancelExpiredUnstartedOrdinary(ordinary);
        assertThat(connection.ordinaryAttempt).isSameAs(pending);
        assertThat(connection.selectedScope).isSameAs(scope);
        when(ordinary.cancelExpiredUnstartedAttempt(pending, scope, joinId)).thenReturn(true);
        connection.cancelExpiredUnstartedOrdinary(ordinary);
        assertThat(connection.ordinaryAttempt).isNull();
        assertThat(connection.ordinaryPlaySelector).isNull();
        assertThat(connection.selectedScope).isNull();
        assertThat(connection.joinedOrdinary).isNull();
        assertThat(connection.<Boolean>withLogin((original, result) -> result == previous.result()))
            .isTrue();
        verify(previous.cleanup(), never()).abandonAndRetire(previous.original());
      } finally {
        connection.endCommand();
      }
    } finally {
      sessions.close(socket, CloseStatus.NORMAL);
    }
  }

  @Test
  void freshTransportDoesNotInheritLocalAttemptOrGameplayAuthority() throws Exception {
    var first = socket("42");
    var second = socket("43");
    sessions.open(first);
    sessions.open(second);
    var previous = fixture();
    var fresh = fixture();
    var oldConnection = sessions.require(first);
    oldConnection.login(previous.owner(), "player@example.test", "secret".toCharArray());
    var pending = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    oldConnection.ordinaryAttempt = pending;
    var newConnection = sessions.require(second);
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    assertThat(newConnection.beginCommand()).isTrue();
    try {
      newConnection.login(
          fresh.owner(), ordinary, "player@example.test", "fresh-secret".toCharArray());
      assertThat(oldConnection.ordinaryAttempt).isSameAs(pending);
      assertThat(newConnection.ordinaryAttempt).isNull();
      assertThat(newConnection.admittedOrdinary).isNull();
      assertThatThrownBy(() -> newConnection.requireOrdinaryAdmission(ordinary))
          .isInstanceOf(IllegalStateException.class);
      verify(ordinary, never()).mayReplaceExpiredLocalAttempt(any());
    } finally {
      newConnection.endCommand();
      sessions.close(first, CloseStatus.NORMAL);
      sessions.close(second, CloseStatus.NORMAL);
    }
  }

  @Test
  void admittedFixtureLogoutRefusesWithoutRevokingExactLoginAndSelection() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var first = fixture();
    var connection = sessions.require(socket);
    connection.login(first.owner(), "player@example.test", "secret".toCharArray());
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    var selection = mock(DirectTextAuthenticatedLobbyScope.class);
    when(selection.publicTarget()).thenReturn(mock(CanonicalPlayableTarget.class));
    connection.selectedScope = selection;
    connection.joinedFixture =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            selection, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    connection.fixtureAttempt(connection.joinedFixture);
    connection.admittedFixture = mock(InstalledFixtureFinalAdmission.Admitted.class);
    var beans = new StaticListableBeanFactory(Map.of("login", first.owner()));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var retainedMenu = connection.menu;
    var retainedJoin = connection.joinedFixture;
    var retainedAdmission = connection.admittedFixture;
    for (var type : List.of(TextCommandType.REALMS, TextCommandType.JOIN)) {
      for (String selector : List.of("demo", "other")) {
        var refusal =
            receiver.receive(
                socket, new TextCommand(type, List.of(selector), type + " " + selector));
        assertThat(refusal.commandResult().errorCode()).isEqualTo("ADMISSION_UNAVAILABLE");
        assertThat(refusal.commandResult().errorMessage()).contains("original fixture PLAY");
        assertThat(connection.menu).isSameAs(retainedMenu);
        assertThat(connection.selectedScope).isSameAs(selection);
        assertThat(connection.joinedFixture).isSameAs(retainedJoin);
        assertThat(connection.admittedFixture).isSameAs(retainedAdmission);
        assertThat(connection.hasFixtureAttempt()).isTrue();
      }
    }
    var logout = new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT");
    assertThat(
            connection.<Boolean>withLogin((original, result) -> {
              assertThat(receiver.receive(socket, logout).commandResult().errorCode())
                  .isEqualTo("UNAVAILABLE");
              assertThat(connection.hasFixtureAttempt()).isTrue();
              assertThat(connection.<Boolean>withCurrent(original, result, transport -> true))
                  .isTrue();
              return result == first.result();
            }))
        .isTrue();
    verify(first.cleanup(), never()).abandonAndRetire(first.original());
    var refused = receiver.receive(socket, logout).commandResult();
    assertThat(refused.accepted()).isFalse();
    assertThat(refused.errorCode()).isEqualTo("LOGOUT_UNAVAILABLE");
    assertThat(sessions.require(socket)).isSameAs(connection);
    assertThat(connection.menu).isSameAs(retainedMenu);
    assertThat(connection.selectedScope).isSameAs(selection);
    assertThat(connection.joinedFixture).isSameAs(retainedJoin);
    assertThat(connection.admittedFixture).isSameAs(retainedAdmission);
    assertThat(connection.hasFixtureAttempt()).isTrue();
    assertThat(
            connection.<Boolean>withLogin((original, result) ->
                original.equals(first.original()) && result == first.result()))
        .isTrue();
    verify(first.cleanup(), never()).abandonAndRetire(first.original());

    // An actual disconnect still drains the private LOGIN without claiming gameplay logout.
    sessions.close(socket, CloseStatus.NORMAL);
    verify(first.cleanup()).abandonAndRetire(first.original());
  }

  @Test
  void admittedFixtureReloginRefusesBeforeRetiringCurrentLoginOrDispatchingAnother()
      throws Exception {
    var socket = socket();
    sessions.open(socket);
    var first = fixture();
    var replacement = fixture();
    var connection = sessions.require(socket);
    connection.login(first.owner(), "player@example.test", "secret".toCharArray());
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    var selection = mock(DirectTextAuthenticatedLobbyScope.class);
    when(selection.publicTarget()).thenReturn(mock(CanonicalPlayableTarget.class));
    connection.selectedScope = selection;
    connection.joinedFixture =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            selection, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    var attempt = connection.fixtureAttempt(connection.joinedFixture);
    connection.admittedFixture = mock(InstalledFixtureFinalAdmission.Admitted.class);
    var retainedMenu = connection.menu;
    var retainedJoin = connection.joinedFixture;
    var retainedAdmission = connection.admittedFixture;

    char[] secret = "replacement-secret".toCharArray();
    assertThatThrownBy(() -> connection.login(replacement.owner(), "other@example.test", secret))
        .isInstanceOf(AuthenticatedDirectTextSessions.GameplayReloginUnavailableException.class);
    assertThat(secret).containsOnly('\0');
    var beans = new StaticListableBeanFactory(Map.of("login", replacement.owner()));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var refused =
        receiver
            .receive(
                socket,
                new TextCommand(
                    TextCommandType.LOGIN,
                    List.of("player@example.test", "replacement-secret"),
                    "LOGIN player@example.test replacement-secret"))
            .commandResult();
    assertThat(refused.accepted()).isFalse();
    assertThat(refused.errorCode()).isEqualTo("LOGIN_UNAVAILABLE");
    assertThat(refused.errorMessage())
        .contains("termination owner")
        .doesNotContain("replacement-secret");
    assertThat(sessions.require(socket)).isSameAs(connection);
    assertThat(connection.menu).isSameAs(retainedMenu);
    assertThat(connection.selectedScope).isSameAs(selection);
    assertThat(connection.joinedFixture).isSameAs(retainedJoin);
    assertThat(connection.admittedFixture).isSameAs(retainedAdmission);
    assertThat(connection.hasFixtureAttempt()).isTrue();
    assertThat(connection.fixtureAttempt(retainedJoin)).isSameAs(attempt);
    assertThat(
            connection.<Boolean>withLogin((original, result) ->
                original.equals(first.original()) && result == first.result()))
        .isTrue();
    verify(first.cleanup(), never()).abandonAndRetire(first.original());
    verify(replacement.owner(), never()).receive(any());
    sessions.close(socket, CloseStatus.NORMAL);
    verify(first.cleanup()).abandonAndRetire(first.original());
  }

  @Test
  void unresolvedFixtureAttemptRefusesLoginAndLogoutWhileRetainingOriginalRetry() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var first = fixture();
    var replacement = fixture();
    var connection = sessions.require(socket);
    connection.login(first.owner(), "player@example.test", "secret".toCharArray());
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    var selection = mock(DirectTextAuthenticatedLobbyScope.class);
    when(selection.publicTarget()).thenReturn(mock(CanonicalPlayableTarget.class));
    connection.selectedScope = selection;
    connection.joinedFixture =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            selection, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    var attempt = connection.fixtureAttempt(connection.joinedFixture);
    var retainedMenu = connection.menu;
    var retainedJoin = connection.joinedFixture;
    assertThat(connection.admittedFixture).isNull();

    char[] secret = "replacement-secret".toCharArray();
    assertThatThrownBy(() -> connection.login(replacement.owner(), "other@example.test", secret))
        .isInstanceOf(
            AuthenticatedDirectTextSessions.FixtureAdmissionRecoveryRequiredException.class);
    assertThat(secret).containsOnly('\0');
    assertThatThrownBy(connection::logout)
        .isInstanceOf(
            AuthenticatedDirectTextSessions.FixtureAdmissionRecoveryRequiredException.class);
    var beans = new StaticListableBeanFactory(Map.of("login", replacement.owner()));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    for (var command :
        List.of(
            new TextCommand(
                TextCommandType.LOGIN,
                List.of("player@example.test", "replacement-secret"),
                "LOGIN player@example.test replacement-secret"),
            new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT"))) {
      var refused = receiver.receive(socket, command).commandResult();
      assertThat(refused.accepted()).isFalse();
      assertThat(refused.errorCode()).isEqualTo("ADMISSION_RECOVERY_REQUIRED");
      assertThat(refused.errorMessage())
          .contains("Original fixture PLAY")
          .doesNotContain("replacement-secret");
      assertThat(sessions.require(socket)).isSameAs(connection);
      assertThat(connection.menu).isSameAs(retainedMenu);
      assertThat(connection.selectedScope).isSameAs(selection);
      assertThat(connection.joinedFixture).isSameAs(retainedJoin);
      assertThat(connection.admittedFixture).isNull();
      assertThat(connection.hasFixtureAttempt()).isTrue();
      assertThat(connection.fixtureAttempt(retainedJoin)).isSameAs(attempt);
      assertThat(
              connection.<Boolean>withLogin((original, result) ->
                  original.equals(first.original()) && result == first.result()))
          .isTrue();
      verify(first.cleanup(), never()).abandonAndRetire(first.original());
      verify(replacement.owner(), never()).receive(any());
    }
    // Physical disconnect is still local cleanup, not a durable recovery or logout receipt.
    sessions.close(socket, CloseStatus.NORMAL);
    verify(first.cleanup()).abandonAndRetire(first.original());
  }

  enum EntitlementRefusal {
    FRESH_DENIED,
    RETRY_DENIED,
    INITIAL_DENIED,
    CANDIDATE_DENIED,
    FRESH_WRONG_SOURCE,
    FRESH_UNAVAILABLE
  }

  @ParameterizedTest
  @EnumSource(EntitlementRefusal.class)
  void onlyDefinitiveFixtureEntitlementDenialBeforeAnyPossibleEffectReleasesAttempt(
      EntitlementRefusal refusal) throws Exception {
    var socket = socket();
    sessions.open(socket);
    var first = fixture();
    var connection = sessions.require(socket);
    connection.login(first.owner(), "player@example.test", "secret".toCharArray());
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    var selection = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = mock(CanonicalPlayableTarget.class);
    when(selection.publicTarget()).thenReturn(target);
    connection.selectedScope = selection;
    var join =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            selection, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    connection.joinedFixture = join;
    var selections = mock(DirectTextWorldSelectionService.class);
    when(selections.resolve(connection.menu, "demo")).thenReturn(Optional.of(target));
    var placements = mock(InstalledFixtureActorPlacement.class);
    var entitlements = mock(AccountPlayerAdmissionEntitlementClient.class);
    var initial = mock(InstalledFixtureInitialAccountBarrier.class);
    var provisional = mock(InstalledFixtureOriginalNewCandidate.class);
    var evidence = mock(RuntimePlayerAdmissionEntitlementEvidence.class);
    var membership = mock(RuntimeMembershipAuthorityEvidenceValidator.Snapshot.class);
    when(evidence.isRunOwnedFixtureSource())
        .thenReturn(refusal != EntitlementRefusal.FRESH_WRONG_SOURCE);
    when(evidence.membershipSource()).thenReturn(membership);
    when(membership.gameplayAdmissionAllowed()).thenReturn(true);
    List<UUID> ids = new ArrayList<>();
    boolean possibleEffect =
        refusal == EntitlementRefusal.INITIAL_DENIED
            || refusal == EntitlementRefusal.CANDIDATE_DENIED;
    when(evidence.fields())
        .thenAnswer(call ->
            Map.of(
                "gameplayAvailable",
                true,
                "allowNewGameplayBindings",
                possibleEffect && ids.size() == 1));
    if (refusal == EntitlementRefusal.CANDIDATE_DENIED) {
      when(initial.verifyOrInitialize(any(), any(), any(), any())).thenReturn(true);
      when(provisional.install(any(), any(), any(), any(), any()))
          .thenThrow(new IllegalStateException("candidate response lost"));
    }
    when(entitlements.read(any(), any(), any(), any(), any(), any()))
        .thenAnswer(call -> {
          ids.add(call.getArgument(3, UUID.class));
          if (refusal == EntitlementRefusal.FRESH_UNAVAILABLE
              || (refusal == EntitlementRefusal.RETRY_DENIED && ids.size() == 1))
            throw new IllegalStateException("unavailable");
          return evidence;
        });
    var beans =
        new StaticListableBeanFactory(
            Map.of(
                "login",
                first.owner(),
                "selections",
                selections,
                "placement",
                placements,
                "entitlement",
                entitlements,
                "initial",
                initial,
                "candidate",
                provisional));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class),
            beans.getBeanProvider(InstalledFixtureActorPlacement.class),
            beans.getBeanProvider(AccountPlayerAdmissionEntitlementClient.class),
            beans.getBeanProvider(InstalledFixtureInitialAccountBarrier.class),
            beans.getBeanProvider(InstalledFixtureOriginalNewCandidate.class));
    var play = new TextCommand(TextCommandType.PLAY, List.of("demo"), "PLAY demo");
    var logout = new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT");
    try {
      InstalledFixtureOriginalNewCandidate.Attempt prior = null;
      for (int index = 0; index < 2; index++) {
        var rejected = receiver.receive(socket, play).commandResult();
        assertThat(rejected.accepted()).isFalse();
        assertThat(rejected.errorCode())
            .isEqualTo(
                refusal == EntitlementRefusal.FRESH_UNAVAILABLE
                        || (index == 0
                            && (refusal == EntitlementRefusal.RETRY_DENIED
                                || refusal == EntitlementRefusal.CANDIDATE_DENIED))
                    ? "UNAVAILABLE"
                    : index == 0 && refusal == EntitlementRefusal.INITIAL_DENIED
                        ? "ADMISSION_UNAVAILABLE"
                        : "ENTITLEMENT_UNAVAILABLE");
        assertThat(connection.joinedFixture).isSameAs(join);
        assertThat(connection.selectedScope).isSameAs(selection);
        assertThat(connection.admittedFixture).isNull();
        boolean released =
            refusal == EntitlementRefusal.FRESH_DENIED
                || (index == 1 && refusal == EntitlementRefusal.RETRY_DENIED);
        assertThat(connection.hasFixtureAttempt()).isEqualTo(!released);
        if (!released) {
          var retained = connection.fixtureAttempt(join);
          if (index == 0) prior = retained;
          else assertThat(retained).isSameAs(prior);
        }
      }
      if (possibleEffect) {
        verify(initial).verifyOrInitialize(any(), any(), any(), any());
        if (refusal == EntitlementRefusal.CANDIDATE_DENIED) {
          verify(provisional).install(any(), any(), any(), any(), any());
        } else {
          verifyNoInteractions(provisional);
        }
      } else {
        verifyNoInteractions(initial, provisional);
      }
      assertThat(ids).hasSize(2);
      var logoutResult = receiver.receive(socket, logout).commandResult();
      if (refusal == EntitlementRefusal.FRESH_DENIED
          || refusal == EntitlementRefusal.RETRY_DENIED) {
        if (refusal == EntitlementRefusal.FRESH_DENIED) {
          assertThat(ids.get(0)).isNotEqualTo(ids.get(1));
        } else {
          assertThat(ids.get(0)).isEqualTo(ids.get(1));
        }
        assertThat(logoutResult.accepted()).isTrue();
        verify(first.cleanup()).abandonAndRetire(first.original());
      } else {
        assertThat(ids.get(0)).isEqualTo(ids.get(1));
        assertThat(logoutResult.errorCode()).isEqualTo("ADMISSION_RECOVERY_REQUIRED");
        verify(first.cleanup(), never()).abandonAndRetire(first.original());
        assertThat(
                connection.<Boolean>withLogin((original, result) ->
                    original.equals(first.original()) && result == first.result()))
            .isTrue();
      }
    } finally {
      sessions.close(socket, CloseStatus.NORMAL);
    }
    verify(first.cleanup()).abandonAndRetire(first.original());
  }

  @Test
  void nonAdmittingReloginRetiresPreviousLoginAndInstallsNewOriginal() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var first = fixture();
    var replacement = fixture();
    var connection = sessions.require(socket);
    connection.login(first.owner(), "player@example.test", "secret".toCharArray());
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    connection.login(replacement.owner(), "other@example.test", "new-secret".toCharArray());
    verify(first.cleanup()).abandonAndRetire(first.original());
    verify(replacement.owner()).receive(any());
    assertThat(connection.menu).isNull();
    assertThat(
            connection.<Boolean>withLogin((original, result) ->
                original.equals(replacement.original()) && result == replacement.result()))
        .isTrue();
    sessions.close(socket, CloseStatus.NORMAL);
    verify(replacement.cleanup()).abandonAndRetire(replacement.original());
  }

  @Test
  void logoutRevokesNonAdmittingLoginAndSelectionUntilAnotherLogin() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var first = fixture();
    var next = fixture();
    var connection = sessions.require(socket);
    connection.login(first.owner(), "player@example.test", "secret".toCharArray());
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    var selection = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = mock(CanonicalPlayableTarget.class);
    when(selection.publicTarget()).thenReturn(target);
    connection.selectedScope = selection;
    connection.joinedFixture =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            selection, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    var beans = new StaticListableBeanFactory(Map.of("login", next.owner()));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var logout = new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT");
    assertThat(receiver.receive(socket, logout).commandResult().accepted()).isTrue();
    assertThat(sessions.require(socket)).isSameAs(connection);
    assertThat(connection.menu).isNull();
    assertThat(connection.selectedScope).isNull();
    assertThat(connection.joinedFixture).isNull();
    assertThat(connection.admittedFixture).isNull();
    assertThat(connection.hasFixtureAttempt()).isFalse();
    verify(first.cleanup()).abandonAndRetire(first.original());
    assertThatThrownBy(first.result()::compactJwtBytes).isInstanceOf(IllegalStateException.class);
    for (var type : List.of(TextCommandType.REALMS, TextCommandType.JOIN)) {
      assertThat(
              receiver
                  .receive(socket, new TextCommand(type, List.of("demo"), type + " demo"))
                  .commandResult()
                  .errorCode())
          .isEqualTo("LOGIN_REQUIRED");
    }
    assertThat(receiver.receive(socket, logout).commandResult().accepted()).isTrue();
    verify(first.cleanup()).abandonAndRetire(first.original());
    assertThat(
            receiver
                .receive(
                    socket,
                    new TextCommand(
                        TextCommandType.LOGIN,
                        List.of("player@example.test", "new-secret"),
                        "LOGIN player@example.test new-secret"))
                .commandResult()
                .accepted())
        .isTrue();
    assertThat(
            connection.<Boolean>withLogin(
                (original, result) -> original.equals(next.original()) && result == next.result()))
        .isTrue();
    sessions.close(socket, CloseStatus.NORMAL);
    verify(next.cleanup()).abandonAndRetire(next.original());
    verify(first.cleanup()).abandonAndRetire(first.original());
  }

  @ParameterizedTest
  @EnumSource(
      value = AdmittedGameplayTeardown.Outcome.class,
      names = {"CLOSING", "ENDED"})
  void ordinaryLogoutAndClosedConnectionEndTheDurableAdmission(
      AdmittedGameplayTeardown.Outcome outcome) throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown));
    var ending =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            ending,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var logout = new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT");
    var socket = socket();
    ending.open(socket);
    var connection = ending.require(socket);
    var fixture = fixture();
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.empty());
    connection.ordinaryAttempt = attempt;

    // Nothing was dispatched, so there is no admission this owner could end.
    assertThat(receiver.receive(socket, logout).commandResult().errorCode())
        .isEqualTo("ADMISSION_UNAVAILABLE");
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    when(teardown.end(transition))
        .thenReturn(AdmittedGameplayTeardown.Outcome.NOT_ADMITTED)
        .thenThrow(new IllegalStateException("Controlled lost reply"))
        .thenReturn(outcome);
    assertThat(receiver.receive(socket, logout).commandResult().errorCode())
        .isEqualTo("ADMISSION_UNAVAILABLE");
    assertThat(receiver.receive(socket, logout).commandResult().accepted()).isFalse();
    assertThat(connection.ordinaryAttempt).isSameAs(attempt);
    verify(fixture.cleanup(), never()).abandonAndRetire(fixture.original());
    var loggedOut = receiver.receive(socket, logout);
    assertThat(loggedOut.commandResult().accepted()).isTrue();
    assertThat(loggedOut.outputs())
        .extracting(output -> output.text())
        .containsExactly(
            outcome == AdmittedGameplayTeardown.Outcome.CLOSING
                ? "Logged out of this connection. Character cleanup is pending; PLAY may be unavailable until it completes."
                : "Logged out of this connection");
    assertThat(connection.ordinaryAttempt).isNull();
    var repeated = receiver.receive(socket, logout);
    assertThat(repeated.commandResult().accepted()).isTrue();
    assertThat(repeated.outputs())
        .extracting(output -> output.text())
        .containsExactly("Logged out of this connection");
    verify(fixture.cleanup()).abandonAndRetire(fixture.original());
    ending.close(socket, CloseStatus.NORMAL);
    verify(teardown, org.mockito.Mockito.after(100).times(3)).end(transition);

    var dropped = socket();
    ending.open(dropped);
    var droppedTransition = UUID.randomUUID();
    var droppedAttempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(droppedAttempt.possiblyAdmittedTransition()).thenReturn(Optional.of(droppedTransition));
    ending.require(dropped).ordinaryAttempt = droppedAttempt;
    ending.close(dropped, CloseStatus.GOING_AWAY);
    verify(teardown, org.mockito.Mockito.timeout(5_000)).end(droppedTransition);
  }

  @Test
  void aConnectionNobodySignsInOnIsClosedAndTypingOnlyDelaysThat() throws Exception {
    var idle = new CloseStatus(1001, "idle_timeout");
    var now = new AtomicLong(-1L);
    var timed = new AuthenticatedDirectTextSessions(null, null, now::get);
    var quiet = socket("42");
    var typing = socket("43");
    timed.open(quiet);
    timed.open(typing);
    for (int minute = 1; minute < 10; minute++) {
      now.addAndGet(Duration.ofMinutes(1).toNanos());
      timed.require(typing).touch();
      closeIdle(timed);
      verify(quiet, times(minute < 2 ? 0 : 1)).close(idle);
      verify(typing, never()).close(any());
    }
    now.addAndGet(Duration.ofMinutes(1).toNanos());
    timed.require(typing).touch();
    closeIdle(timed);
    verify(typing).close(idle);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void onlyLosingAnInstalledLoginStartsANewSignedOutWindow(boolean logout) throws Exception {
    var now = new AtomicLong();
    var timed = new AuthenticatedDirectTextSessions(null, null, now::get);
    var socket = socket();
    timed.open(socket);
    var connection = timed.require(socket);
    connection.login(fixture().owner(), "player@example.test", "secret".toCharArray());

    now.addAndGet(Duration.ofMinutes(11).toNanos());
    connection.touch();
    connection.login(fixture().owner(), "other@example.test", "secret".toCharArray());
    now.addAndGet(Duration.ofMinutes(11).toNanos());
    closeIdle(timed);
    assertThat(connection.isLoggedIn()).isTrue();

    var refused = mock(InitialGameplayLoginOwner.class);
    var rejection = mock(InitialGameplayLoginOwner.Outcome.class);
    when(rejection.status()).thenReturn(InitialGameplayLoginOwner.Status.CLEANUP_ACCOUNT_NO_TOKEN);
    when(rejection.failureCode()).thenReturn(Optional.of("AUTH_INVALID_CREDENTIALS"));
    when(refused.receive(any())).thenReturn(rejection);
    for (int minute = 0; minute <= 10; minute++) {
      connection.touch();
      if (minute == 0 || minute == 9) {
        if (logout) {
          connection.logout();
        } else {
          assertThatThrownBy(
                  () -> connection.login(refused, "other@example.test", "bad".toCharArray()))
              .isInstanceOf(AuthenticatedDirectTextSessions.LoginRejectedException.class);
        }
        assertThat(connection.isLoggedIn()).isFalse();
      }
      closeIdle(timed);
      if (minute < 10) verify(socket, never()).close(any());
      now.addAndGet(Duration.ofMinutes(1).toNanos());
    }
    verify(socket).close(new CloseStatus(1001, "idle_timeout"));
  }

  @Test
  void aConnectionThatFloodsCommandsIsRefusedUntilItsOwnAllowanceReturns() throws Exception {
    var now = new AtomicLong();
    var timed = new AuthenticatedDirectTextSessions(null, null, now::get);
    var flooding = socket("42");
    var other = socket("43");
    timed.open(flooding);
    timed.open(other);
    var beans = new StaticListableBeanFactory();
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            timed,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var realms = new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo");
    for (int i = 0; i < AuthenticatedDirectTextSessions.COMMAND_BURST; i++) {
      assertThat(receiver.receive(flooding, realms).commandResult().errorCode())
          .isEqualTo("LOGIN_REQUIRED");
    }
    assertThat(receiver.receive(flooding, realms).commandResult().errorCode())
        .isEqualTo("RATE_LIMIT");
    assertThat(receiver.receive(other, realms).commandResult().errorCode())
        .isEqualTo("LOGIN_REQUIRED");
    now.addAndGet(Duration.ofMillis(100).toNanos());
    assertThat(timed.require(flooding).touch()).isTrue();
    assertThat(timed.require(flooding).touch()).isFalse();
  }

  @Test
  void threeRefusedLoginsInARowUseUpAConnectionAndASuccessStartsAgain() throws Exception {
    var socket = socket("42");
    var other = socket("43");
    sessions.open(socket);
    sessions.open(other);
    var refused = mock(InitialGameplayLoginOwner.class);
    when(refused.receive(any())).thenThrow(new IllegalStateException("no answer"));
    var connection = sessions.require(socket);
    for (int round = 0; round < 2; round++) {
      for (int i = 1; i < AuthenticatedDirectTextSessions.REFUSED_LOGINS; i++) {
        assertThatThrownBy(
                () -> connection.login(refused, "player@example.test", "wrong".toCharArray()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(sessions.refusedTooManyLogins(socket)).isFalse();
      }
      if (round == 0) {
        connection.login(fixture().owner(), "player@example.test", "secret".toCharArray());
      }
    }
    assertThatThrownBy(
            () -> connection.login(refused, "player@example.test", "wrong".toCharArray()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(sessions.refusedTooManyLogins(socket)).isTrue();
    assertThat(sessions.refusedTooManyLogins(other)).isFalse();
  }

  @Test
  void aSignedInPlayerIsClosedOnlyAfterFifteenQuietMinutesAndNeverDuringACommand()
      throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown));
    var now = new AtomicLong();
    var timed =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class), null, now::get);
    var socket = socket();
    timed.open(socket);
    var connection = timed.require(socket);
    connection.login(fixture().owner(), "player@example.test", "secret".toCharArray());
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    when(admitted.transitionId()).thenReturn(transition);
    connection.ordinaryAttempt = attempt;
    connection.admittedOrdinary = admitted;
    for (int minute = 0; minute < 3 * 60; minute += 14) {
      now.addAndGet(Duration.ofMinutes(14).toNanos());
      closeIdle(timed);
      connection.touch();
    }
    assertThat(timed.transitionIds()).containsExactly(transition);

    now.addAndGet(AuthenticatedDirectTextSessions.SIGNED_IN_QUIET.toNanos());
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var command =
          executor.submit(() -> {
            assertThat(connection.beginCommand()).isTrue();
            held.countDown();
            await(release);
            connection.endCommand();
          });
      await(held);
      closeIdle(timed);
      assertThat(timed.transitionIds()).containsExactly(transition);
      release.countDown();
      command.get(5, TimeUnit.SECONDS);
    }
    closeIdle(timed);
    verify(socket).close(new CloseStatus(1001, "idle_timeout"));
    assertThat(timed.transitionIds()).isEmpty();
    verify(teardown, org.mockito.Mockito.timeout(5_000)).end(transition);
  }

  @Test
  void anIdleConnectionThatCannotCloseDoesNotDelayAnother() throws Exception {
    var now = new AtomicLong();
    var timed = new AuthenticatedDirectTextSessions(null, null, now::get);
    var stuck = new CountDownLatch(1);
    var entered = new CountDownLatch(2);
    try {
      for (var id : List.of("42", "43")) {
        var blocked = socket(id);
        doAnswer(
                call -> {
                  entered.countDown();
                  stuck.await();
                  return null;
                })
            .when(blocked)
            .close(any());
        timed.open(blocked);
      }
      assertThat(timed.closeIdle()).isEmpty();
      now.addAndGet(AuthenticatedDirectTextSessions.SIGNED_OUT_QUIET.toNanos());
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            assertThat(timed.closeIdle()).hasSize(2);
            await(entered);

            var later = socket("44");
            timed.open(later);
            now.addAndGet(AuthenticatedDirectTextSessions.SIGNED_OUT_QUIET.toNanos());
            closeIdle(timed);
            verify(later).close(new CloseStatus(1001, "idle_timeout"));
          });
    } finally {
      stuck.countDown();
    }
  }

  @Test
  void aCommandThatArrivesWhileItsConnectionIsFoundIdleDoesNotStart() throws Exception {
    var now = new AtomicLong();
    var onRead = new AtomicReference<Runnable>();
    var timed =
        new AuthenticatedDirectTextSessions(
            null,
            null,
            () -> {
              var arrives = onRead.getAndSet(null);
              if (arrives != null) arrives.run();
              return now.get();
            });
    var socket = socket();
    timed.open(socket);
    var connection = timed.require(socket);
    now.addAndGet(AuthenticatedDirectTextSessions.SIGNED_OUT_QUIET.toNanos());
    var started = new CompletableFuture<Boolean>();
    onRead.set(() -> {
      var typing =
          Thread.startVirtualThread(() -> {
            connection.touch();
            try {
              started.complete(connection.beginCommand());
            } catch (RuntimeException closing) {
              started.complete(false);
            }
          });
      // The command has either been answered or is held back by the idle check.
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            while (!started.isDone() && typing.getState() != Thread.State.BLOCKED) Thread.sleep(1);
          });
    });
    closeIdle(timed);
    assertThat(started.get(5, TimeUnit.SECONDS)).isFalse();
    verify(socket).close(new CloseStatus(1001, "idle_timeout"));
  }

  @Test
  void anAdmissionWhosePlayDidNotFinishCountsAsConnectedUntilTheConnectionEnds() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var connection = sessions.require(socket);
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    connection.ordinaryAttempt = attempt;
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    when(attempt.admittedTransition()).thenReturn(Optional.empty());
    assertThat(sessions.transitionIds()).isEmpty();
    when(attempt.admittedTransition()).thenReturn(Optional.of(transition));
    assertThat(sessions.transitionIds()).containsExactly(transition);
    sessions.close(socket, CloseStatus.NORMAL);
    assertThat(sessions.transitionIds()).isEmpty();
  }

  @Test
  void oneBlockedSocketCannotDelayAHundredOthers() throws Exception {
    var blocked = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    var closed = new CountDownLatch(1);
    var slow = new AuthenticatedDirectTextSessions.SocketOutput(closed::countDown);
    try {
      assertThat(
              slow.offer(() -> {
                started.countDown();
                await(blocked);
                return true;
              }))
          .isTrue();
      assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
      var answered = new CountDownLatch(100);
      var unexpectedClose = new AtomicReference<AssertionError>();
      for (int i = 0; i < 100; i++) {
        var healthy =
            new AuthenticatedDirectTextSessions.SocketOutput(() -> {
              unexpectedClose.compareAndSet(null, new AssertionError("Healthy socket was closed"));
            });
        assertThat(
                healthy.offer(() -> {
                  answered.countDown();
                  return true;
                }))
            .isTrue();
      }
      assertThat(answered.await(1, TimeUnit.SECONDS)).isTrue();
      assertThat(closed.await(4, TimeUnit.SECONDS)).isTrue();
      assertThat(slow.offer(() -> true)).isFalse();
      var failure = unexpectedClose.get();
      if (failure != null) throw failure;
    } finally {
      blocked.countDown();
    }
  }

  @Test
  void aStalledSendCannotHoldTheSocketPastTheOutputLimit() throws Exception {
    var attributes = socket().getAttributes();
    var transport = mock(WsSession.class);
    var properties = new java.util.HashMap<String, Object>();
    when(transport.getUserProperties()).thenReturn(properties);
    var socket = mock(StandardWebSocketSession.class);
    when(socket.getAttributes()).thenReturn(attributes);
    when(socket.isOpen()).thenReturn(true);
    when(socket.getNativeSession()).thenReturn(transport);

    new AuthenticatedDirectTextSessions().open(socket);

    assertThat(properties).containsEntry(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY, 2000L);
  }

  @Test
  void aFullSocketQueueClosesOnlyThatSocket() throws Exception {
    var blocked = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    var closed = new CountDownLatch(1);
    var output = new AuthenticatedDirectTextSessions.SocketOutput(closed::countDown);
    try {
      assertThat(
              output.offer(() -> {
                started.countDown();
                await(blocked);
                return true;
              }))
          .isTrue();
      assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
      for (int i = 0; i < 32; i++) assertThat(output.offer(() -> true)).isTrue();
      assertThat(output.offer(() -> true)).isFalse();
      assertThat(closed.await(1, TimeUnit.SECONDS)).isTrue();
    } finally {
      blocked.countDown();
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void queuedOutputDistinguishesAnEndingRegistrationFromALostWriter(boolean ending)
      throws Exception {
    var admissions = mock(AdmittedSessions.class);
    var served = mock(AdmittedSessions.Session.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    when(admissions.serve(any(), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return served;
        });
    var beans = new StaticListableBeanFactory(Map.of("admissions", admissions));
    var sessions =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var regional = mock(RegionalPlay.class);
    sessions.regionalPlay(regional);
    var commands = mock(RegionPlayerCommands.class);
    var address = mock(Address.class);
    when(commands.address()).thenReturn(address);
    when(regional.open(any(), any(), any())).thenReturn(commands);
    var socket = socket();
    sessions.open(socket);
    var connection = sessions.require(socket);
    connection.ordinaryAttempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    connection.serve(mock(OrdinaryGameplayAdmissionOwner.Admitted.class));
    // Enqueued while served. The writer observes the removal before the callback runs.
    when(commands.served()).thenReturn(true, false);
    when(served.endingByCallback()).thenReturn(ending);
    when(commands.receive(any(), any(), any(), any()))
        .thenAnswer(call -> {
          RegionPlayerCommands.Answer answer = call.getArgument(2);
          return answer.write(mock(TextCommandInterpretationResult.class));
        });
    var write = mock(RegionPlayerCommands.Answer.class);
    try {
      assertThat(
              sessions.receiveRegional(
                  socket,
                  new TextCommand(TextCommandType.MOVE, List.of("north"), "north"),
                  "en",
                  write,
                  () -> true))
          .isTrue();
      if (ending) {
        verify(served, org.mockito.Mockito.timeout(3000)).endingByCallback();
        ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT);
        verify(socket).close(new CloseStatus(1000, "logout;subreason=admin_termination"));
        verify(regional).end(address, EndReason.ENDED_BY_ACCOUNT);
      } else {
        verify(socket, org.mockito.Mockito.timeout(3000))
            .close(new CloseStatus(1013, "output_unavailable"));
        verify(regional, org.mockito.Mockito.timeout(3000)).end(address, EndReason.DISCONNECTED);
      }
      verifyNoInteractions(write);
    } finally {
      sessions.closeAll();
    }
  }

  // Capture the active writer while its first preparation is held by the fixture.
  // Joining it observes the drain itself, not just the end of one write.
  static Thread outputWriter(AuthenticatedDirectTextSessions.Connection connection) {
    return outputWriter(
        (AuthenticatedDirectTextSessions.SocketOutput)
            Objects.requireNonNull(ReflectionTestUtils.getField(connection, "output")));
  }

  private static Thread outputWriter(AuthenticatedDirectTextSessions.SocketOutput output) {
    synchronized (output) {
      return (Thread) Objects.requireNonNull(ReflectionTestUtils.getField(output, "writer"));
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,false", "true,true"})
  void directReplyCannotPassAMoveWaitingForItsDestination(
      boolean failedLogout, boolean playerStopped) throws Exception {
    var regional = mock(RegionalPlay.class);
    var sessions = playing(regional, mock(AdmittedGameplayTeardown.class));
    var socket = socket();
    sessions.open(socket);
    var connection = sessions.require(socket);
    var commands = mock(RegionPlayerCommands.class);
    var address = mock(Address.class);
    when(commands.address()).thenReturn(address);
    when(commands.served()).thenReturn(true);
    when(regional.open(any(), any(), any())).thenReturn(commands);
    connection.ordinaryAttempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    connection.serve(mock(OrdinaryGameplayAdmissionOwner.Admitted.class));
    var release = new CountDownLatch(1);
    var reading = new CountDownLatch(1);
    var written = new java.util.concurrent.LinkedBlockingQueue<String>();
    doAnswer(
            call -> {
              written.add(((TextMessage) call.getArgument(0)).getPayload());
              return null;
            })
        .when(socket)
        .sendMessage(any());
    var move = mock(TextCommandInterpretationResult.class);
    when(commands.receive(any(), any(), any(), any()))
        .thenAnswer(call -> {
          RegionPlayerCommands.Answer answer = call.getArgument(2);
          return answer.prepare(() -> {
            assertThat(Thread.holdsLock(socket)).isFalse();
            reading.countDown();
            await(release);
            return () -> {
              assertThat(Thread.holdsLock(socket)).isTrue();
              return move;
            };
          });
        });
    try {
      assertThat(sessions.queueBehindRegional(socket, "idle")).isFalse();
      assertThat(
              sessions.receiveRegional(
                  socket,
                  new TextCommand(TextCommandType.MOVE, List.of("north"), "north"),
                  "en",
                  response -> response == move && written.add("move and room"),
                  () -> true))
          .isTrue();
      assertThat(reading.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(sessions.queueBehindRegional(socket, "help")).isTrue();
      assertThat(written).isEmpty();
      if (failedLogout) {
        assertThat(
                sessions.receiveRegional(
                    socket,
                    new TextCommand(TextCommandType.LOOK, List.of(), "look"),
                    "en",
                    response -> written.add("look"),
                    () -> false))
            .isTrue();
        var writer = outputWriter(connection);
        doAnswer(
                call -> {
                  release.countDown();
                  assertThat(writer.join(Duration.ofSeconds(3))).isTrue();
                  assertThat(written).containsExactly("move and room");
                  if (playerStopped) when(commands.served()).thenReturn(false);
                  throw new IllegalStateException("End pending");
                })
            .when(regional)
            .end(address, EndReason.LOGOUT);
        assertThat(connection.beginCommand()).isTrue();
        try {
          assertThatThrownBy(connection::endOrdinaryAdmission)
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("End pending");
        } finally {
          connection.endCommand();
        }
      }
      release.countDown();
      assertThat(written.poll(1, TimeUnit.SECONDS)).isEqualTo("move and room");
      if (playerStopped) {
        verify(socket, org.mockito.Mockito.timeout(5_000))
            .close(new CloseStatus(1013, "output_unavailable"));
        assertThat(written).isEmpty();
      } else {
        assertThat(written.poll(1, TimeUnit.SECONDS)).isEqualTo("help");
        if (failedLogout) assertThat(written.poll(1, TimeUnit.SECONDS)).isEqualTo("look");
        verify(socket, never()).close(any());
      }
    } finally {
      release.countDown();
      sessions.closeAll();
    }
  }

  @Test
  void failedWriteDuringFailedLogoutStillDisconnects() throws Exception {
    var closed = new CountDownLatch(1);
    var output = new AuthenticatedDirectTextSessions.SocketOutput(closed::countDown);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try {
      assertThat(
              output.offer(() -> {
                started.countDown();
                await(release);
                return false;
              }))
          .isTrue();
      assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
      output.suspend();
      var writer = outputWriter(output);
      release.countDown();
      assertThat(writer.join(Duration.ofSeconds(3))).isTrue();
      assertThat(closed.getCount()).isOne();
      output.resume();
      assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(output.offer(() -> true)).isFalse();
    } finally {
      release.countDown();
    }
  }

  @Test
  void replacingTheTransportClosesOnlyItsOriginalRegionalOutputAndDefersTeardown()
      throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var admissions = mock(AdmittedSessions.class);
    var beans =
        new StaticListableBeanFactory(Map.of("teardown", teardown, "admissions", admissions));
    var sessions =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var regional = mock(RegionalPlay.class);
    sessions.regionalPlay(regional);
    var socket = socket();
    sessions.open(socket);
    var connection = sessions.require(socket);
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var commands = mock(RegionPlayerCommands.class);
    var address = mock(Address.class);
    when(commands.address()).thenReturn(address);
    when(commands.served()).thenReturn(true);
    when(regional.open(any(), any(), any())).thenReturn(commands);
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(UUID.randomUUID()));
    connection.ordinaryAttempt = attempt;
    connection.serve(admitted);
    var pending = new AtomicReference<RegionPlayerCommands.Answer>();
    var pendingWait = new AtomicReference<Runnable>();
    var progress = mock(java.util.function.BooleanSupplier.class);
    when(commands.receive(any(), org.mockito.ArgumentMatchers.eq("en-NZ"), any(), any()))
        .thenAnswer(call -> {
          pending.set(call.getArgument(2));
          pendingWait.set(call.getArgument(3));
          return true;
        });
    var look = new TextCommand(TextCommandType.LOOK, List.of(), "look");
    var output = mock(RegionPlayerCommands.Answer.class);
    assertThat(sessions.receiveRegional(socket, look, "en-NZ", output, progress)).isTrue();
    var replacement = socket();
    sessions.open(replacement);
    assertThat(sessions.receiveRegional(socket, look, "en-NZ", output, progress)).isFalse();
    assertThat(sessions.receiveRegional(replacement, look, "en-NZ", output, progress)).isFalse();
    assertThat(pending.get().write(mock(TextCommandInterpretationResult.class))).isFalse();
    verify(regional).end(address, EndReason.DISCONNECTED);
    pendingWait.get().run();
    verifyNoInteractions(output, progress, teardown);
    sessions.closeAll();
  }

  static AuthenticatedDirectTextSessions playing(
      RegionalPlay regional, AdmittedGameplayTeardown teardown) {
    var beans =
        new StaticListableBeanFactory(
            Map.of("teardown", teardown, "admissions", mock(AdmittedSessions.class)));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    playing.regionalPlay(regional);
    return playing;
  }

  @ParameterizedTest
  @EnumSource(
      value = EndReason.class,
      names = {"LOGOUT", "DISCONNECTED"})
  void aLostPlayReplyStillEndsTheExactBindingBeforeAFreshPlay(EndReason reason) throws Exception {
    var regional = mock(RegionalPlay.class);
    var teardown = mock(AdmittedGameplayTeardown.class);
    var playing = playing(regional, teardown);
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var transition = UUID.randomUUID();
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    when(teardown.end(transition)).thenReturn(AdmittedGameplayTeardown.Outcome.ENDED);
    connection.ordinaryAttempt = attempt;
    var first = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var original = mock(Address.class);
    var next = mock(Address.class);
    var player = mock(RegionPlayerCommands.class);
    when(player.address()).thenReturn(next);
    var committed = new AtomicReference<Address>();
    when(regional.open(any(), any(), any()))
        .thenAnswer(call -> {
          boolean losingReply = call.getArgument(0) == first;
          var address = losingReply ? original : next;
          call.<Consumer<Address>>getArgument(2).accept(address);
          assertThat(committed.compareAndSet(null, address)).isTrue();
          if (losingReply) throw new IllegalStateException("Lost open reply");
          return player;
        });
    doAnswer(
            call -> {
              assertThat(committed.compareAndSet(call.getArgument(0), null)).isTrue();
              return null;
            })
        .when(regional)
        .end(any(), any());
    assertThatThrownBy(() -> connection.serve(first)).isInstanceOf(IllegalStateException.class);
    assertThat(committed.get()).isSameAs(original);
    if (reason == EndReason.LOGOUT) {
      assertThat(connection.beginCommand()).isTrue();
      try {
        assertThat(connection.endOrdinaryAdmission())
            .isEqualTo(AdmittedGameplayTeardown.Outcome.ENDED);
      } finally {
        connection.endCommand();
      }
    }
    playing.close(socket, CloseStatus.NORMAL);
    verify(regional).end(original, reason);
    verify(teardown, org.mockito.Mockito.timeout(5000)).end(transition);

    var fresh = socket();
    playing.open(fresh);
    playing.require(fresh).serve(mock(OrdinaryGameplayAdmissionOwner.Admitted.class));
    assertThat(committed.get()).isSameAs(next);
    playing.close(fresh, CloseStatus.NORMAL);
    verify(regional).end(next, EndReason.DISCONNECTED);
  }

  @Test
  void aRetryCanOnlyResumeTheOriginalRegionalOpen() throws Exception {
    var regional = mock(RegionalPlay.class);
    var teardown = mock(AdmittedGameplayTeardown.class);
    var playing = playing(regional, teardown);
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var address = mock(Address.class);
    var different = mock(Address.class);
    var commands = mock(RegionPlayerCommands.class);
    when(commands.address()).thenReturn(address);
    var attempts = new java.util.ArrayDeque<>(List.of(address, different, address));
    when(regional.open(any(), any(), any()))
        .thenAnswer(call -> {
          call.<Consumer<Address>>getArgument(2).accept(attempts.removeFirst());
          if (attempts.size() == 2) throw new IllegalStateException("Registration failed");
          return commands;
        });
    assertThatThrownBy(() -> connection.serve(admitted)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> connection.serve(admitted)).isInstanceOf(IllegalStateException.class);
    connection.serve(admitted);
    assertThat(attempts).isEmpty();
    playing.close(socket, CloseStatus.NORMAL);
    verify(regional).end(address, EndReason.DISCONNECTED);
    verify(regional, never()).end(org.mockito.ArgumentMatchers.eq(different), any());
    verifyNoInteractions(teardown);
  }

  @Test
  void aPlayThatEndedBeforeItWasRecordedLeavesTheRegionalConnectionUsable() throws Exception {
    var regional = mock(RegionalPlay.class);
    var teardown = mock(AdmittedGameplayTeardown.class);
    var playing = playing(regional, teardown);
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    connection.login(fixture().owner(), "player@example.test", "secret".toCharArray());
    var scope = mock(DirectTextAuthenticatedLobbyScope.class);
    var joinId = UUID.randomUUID();
    var stuck = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    connection.selectedScope = scope;
    connection.joinedOrdinary = new AuthenticatedDirectTextSessions.JoinedOrdinary(scope, joinId);
    connection.ordinaryAttempt = stuck;
    connection.ordinaryPlaySelector = "demo";
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    var selections = mock(DirectTextWorldSelectionService.class);
    var menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    when(menu.selectors()).thenReturn(List.of("demo"));
    when(selections.browse()).thenReturn(java.util.Optional.of(menu));
    var beans =
        new StaticListableBeanFactory(
            java.util.Map.of("ordinary", ordinary, "selections", selections));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            playing,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class),
            null,
            null,
            null,
            null,
            null,
            null,
            beans.getBeanProvider(OrdinaryGameplayAdmissionOwner.class),
            null);
    var worlds = new TextCommand(TextCommandType.WORLDS, List.of(), "WORLDS");
    java.util.function.Function<TextCommand, Boolean> type =
        command ->
            receiver
                .receive(
                    socket,
                    command,
                    () -> playing.receiveRegional(socket, command, "", result -> true, () -> true))
                .orElseThrow()
                .commandResult()
                .accepted();

    // While its durable owner cannot rule the attempt out, it keeps its place.
    assertThat(type.apply(worlds)).isFalse();
    assertThat(connection.ordinaryAttempt).isSameAs(stuck);

    when(ordinary.cancelExpiredUnstartedAttempt(stuck, scope, joinId)).thenReturn(true);
    assertThat(type.apply(worlds)).isTrue();
    assertThat(connection.ordinaryAttempt).isNull();
    assertThat(connection.joinedOrdinary).isNull();
    assertThat(connection.menu).isSameAs(menu);

    // Nothing was admitted, so LOGOUT has no regional session or durable admission to end.
    assertThat(type.apply(new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT"))).isTrue();
    assertThat(connection.isLogoutUnfinished()).isFalse();
    playing.close(socket, CloseStatus.NORMAL);
    verifyNoInteractions(regional, teardown);
  }

  @Test
  void failedLogoutDoesNotSwallowMovementOrLookWhileOutputIsStopped() throws Exception {
    var regional = mock(RegionalPlay.class);
    var teardown = mock(AdmittedGameplayTeardown.class);
    var playing = playing(regional, teardown);
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    connection.ordinaryAttempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    connection.joinedOrdinary = mock(AuthenticatedDirectTextSessions.JoinedOrdinary.class);
    var address = mock(Address.class);
    var commands = mock(RegionPlayerCommands.class);
    when(commands.address()).thenReturn(address);
    when(regional.open(any(), any(), any())).thenReturn(commands);
    connection.serve(mock(OrdinaryGameplayAdmissionOwner.Admitted.class));
    doThrow(new IllegalStateException("End pending"))
        .doNothing()
        .when(regional)
        .end(address, EndReason.LOGOUT);
    // Even an owner that would give this attempt up must not be asked while it is served.
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    when(ordinary.cancelExpiredUnstartedAttempt(any(), any(), any())).thenReturn(true);
    var attempt = connection.ordinaryAttempt;
    var beans = new StaticListableBeanFactory(java.util.Map.of("ordinary", ordinary));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            playing,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class),
            null,
            null,
            null,
            null,
            null,
            null,
            beans.getBeanProvider(OrdinaryGameplayAdmissionOwner.class),
            null);
    var logout = new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT");
    assertThat(receiver.receive(socket, logout).commandResult().accepted()).isFalse();
    assertThat(connection.isLogoutUnfinished()).isTrue();
    when(commands.receive(any(), any(), any(), any())).thenReturn(false);
    for (var command :
        List.of(
            new TextCommand(TextCommandType.MOVE, List.of("north"), "north"),
            new TextCommand(TextCommandType.LOOK, List.of(), "look"))) {
      assertThat(playing.receiveRegional(socket, command, "", result -> true, () -> true))
          .isFalse();
      assertThat(receiver.receive(socket, command).commandResult().errorCode())
          .isEqualTo("FEATURE_UNAVAILABLE");
    }
    var play =
        receiver.receive(
            socket, new TextCommand(TextCommandType.PLAY, List.of("demo"), "PLAY demo"));
    assertThat(play.commandResult().accepted()).isFalse();
    assertThat(play.commandResult().errorMessage())
        .isEqualTo("Your logout has not finished yet. Try LOGOUT again.");
    assertThat(connection.ordinaryAttempt).isSameAs(attempt);
    verifyNoInteractions(ordinary);
    assertThat(receiver.receive(socket, logout).commandResult().accepted()).isTrue();
    assertThat(connection.isLogoutUnfinished()).isFalse();
    verify(regional, org.mockito.Mockito.times(2)).end(address, EndReason.LOGOUT);
    playing.close(socket, CloseStatus.NORMAL);
    verifyNoInteractions(teardown);
  }

  @ParameterizedTest
  @CsvSource({"false,false", "true,false", "true,true"})
  void anEndedAdmissionClosesItsConnectionAndIsTornDown(boolean playingRegion, boolean endFails)
      throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var admissions = mock(AdmittedSessions.class);
    var served = mock(AdmittedSessions.Session.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown, "served", admissions));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var regional = mock(RegionalPlay.class);
    var address = mock(Address.class);
    if (playingRegion) {
      playing.regionalPlay(regional);
      if (endFails) {
        doThrow(new RejectedExecutionException("End scheduling stopped"))
            .when(regional)
            .end(address, EndReason.ENDED_BY_ACCOUNT);
      }
      var commands = mock(RegionPlayerCommands.class);
      when(commands.address()).thenReturn(address);
      when(regional.open(any(), any(), any())).thenReturn(commands);
    }
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(admitted), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return served;
        });
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    var fixture = fixture();
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    connection.ordinaryAttempt = attempt;
    connection.serve(admitted);
    assertThat(connection.admittedOrdinary).isSameAs(admitted);
    verify(served, never()).close();

    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var command =
          executor.submit(() -> {
            assertThat(connection.beginCommand()).isTrue();
            try {
              return connection.withLogin((original, result) -> {
                entered.countDown();
                await(release);
                return true;
              });
            } finally {
              connection.endCommand();
            }
          });
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var closing =
            executor.submit(() -> ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT));
        verify(socket, org.mockito.Mockito.timeout(5_000))
            .close(new CloseStatus(1000, "logout;subreason=admin_termination"));
        if (playingRegion) {
          verify(regional, org.mockito.Mockito.timeout(5_000))
              .end(address, EndReason.ENDED_BY_ACCOUNT);
        }
        assertThat(connection.isCurrent()).isFalse();
        verify(fixture.cleanup(), never()).abandonAndRetire(any());
        release.countDown();
        assertThatThrownBy(() -> command.get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(IllegalStateException.class);
        if (endFails) {
          assertThatThrownBy(() -> closing.get(5, TimeUnit.SECONDS))
              .hasRootCauseInstanceOf(RejectedExecutionException.class)
              .hasRootCauseMessage("End scheduling stopped");
        } else {
          closing.get(5, TimeUnit.SECONDS);
        }
      } finally {
        release.countDown();
      }
    }
    // A leaked command lock would report busy instead of rejecting the revoked connection.
    assertThatThrownBy(connection::beginCommand).isInstanceOf(IllegalStateException.class);
    verify(fixture.cleanup()).abandonAndRetire(fixture.original());
    verify(served).close();
    verify(socket).close(new CloseStatus(1000, "logout;subreason=admin_termination"));
    if (playingRegion) {
      verify(regional).end(address, EndReason.ENDED_BY_ACCOUNT);
      verifyNoInteractions(teardown);
    } else {
      verify(teardown, org.mockito.Mockito.timeout(5_000)).end(transition);
    }
  }

  @Test
  void anAdmissionEndedBeforeItsPlayerOpensStillClosesTheConnection() throws Exception {
    var admissions = mock(AdmittedSessions.class);
    var beans = new StaticListableBeanFactory(Map.of("served", admissions));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var regional = mock(RegionalPlay.class);
    playing.regionalPlay(regional);
    when(regional.open(any(), any(), any())).thenThrow(new IllegalStateException("not open yet"));
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    var served = mock(AdmittedSessions.Session.class);
    when(admissions.serve(any(), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return served;
        });
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    assertThatThrownBy(() -> connection.serve(admitted)).isInstanceOf(IllegalStateException.class);

    ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT);

    assertThat(connection.isCurrent()).isFalse();
    verify(served).close();
    verify(socket).close(any());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void anAccountEndAfterADisconnectWinsStillReachesOnlyTheOriginalSession(boolean retired)
      throws Exception {
    var admissions = mock(AdmittedSessions.class);
    var beans = new StaticListableBeanFactory(Map.of("served", admissions));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var regional = mock(RegionalPlay.class);
    playing.regionalPlay(regional);
    var first = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var second = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var original = mock(Address.class);
    var replacementAddress = mock(Address.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(first), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return mock(AdmittedSessions.Session.class);
        });
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(second), any()))
        .thenReturn(mock(AdmittedSessions.Session.class));
    when(regional.open(any(), any(), any()))
        .thenAnswer(call -> {
          var address = call.getArgument(0) == first ? original : replacementAddress;
          call.<Consumer<Address>>getArgument(2).accept(address);
          var player = mock(RegionPlayerCommands.class);
          when(player.address()).thenReturn(address);
          return player;
        });
    var closing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(
            call -> {
              closing.countDown();
              await(release);
              return null;
            })
        .when(regional)
        .end(original, EndReason.DISCONNECTED);
    var old = socket();
    playing.open(old);
    playing.require(old).serve(first);
    var disconnect = Thread.startVirtualThread(() -> playing.close(old, CloseStatus.GOING_AWAY));
    try {
      // The disconnect has already chosen its weaker reason.
      assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
      verify(regional, never()).end(original, EndReason.ENDED_BY_ACCOUNT);
      if (retired) {
        release.countDown();
        assertThat(disconnect.join(Duration.ofSeconds(5))).isTrue();
        var fresh = socket();
        playing.open(fresh);
        var next = playing.require(fresh);
        next.serve(second);
        ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT);
        assertThat(next.isCurrent()).isTrue();
        verify(fresh, never()).close(any());
      } else {
        ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT);
      }
      verify(regional).end(original, EndReason.ENDED_BY_ACCOUNT);
      verify(regional, never()).end(org.mockito.ArgumentMatchers.eq(replacementAddress), any());
    } finally {
      release.countDown();
    }
    assertThat(disconnect.join(Duration.ofSeconds(5))).isTrue();
    verify(regional).end(original, EndReason.DISCONNECTED);
    verify(old, org.mockito.Mockito.times(1)).close(any());
    playing.closeAll();
  }

  @Test
  void anAccountEndDuringAnUnfinishedPlayReplacesTheReasonOfAnEarlierDisconnect() throws Exception {
    var admissions = mock(AdmittedSessions.class);
    var beans = new StaticListableBeanFactory(Map.of("served", admissions));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var regional = mock(RegionalPlay.class);
    playing.regionalPlay(regional);
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var address = mock(Address.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    when(admissions.serve(any(), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return mock(AdmittedSessions.Session.class);
        });
    var opening = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(regional.open(any(), any(), any()))
        .thenAnswer(call -> {
          opening.countDown();
          await(release);
          call.<Consumer<Address>>getArgument(2).accept(address);
          throw new IllegalStateException("lost reply");
        });
    var socket = socket();
    playing.open(socket);
    var connection = playing.require(socket);
    connection.login(fixture().owner(), "player@example.test", "secret".toCharArray());
    try (var executor = Executors.newFixedThreadPool(2)) {
      var play =
          executor.submit(() ->
              connection.withLogin((original, login) -> {
                connection.serve(admitted);
                return true;
              }));
      try {
        assertThat(opening.await(5, TimeUnit.SECONDS)).isTrue();
        var disconnect = executor.submit(() -> playing.close(socket, CloseStatus.GOING_AWAY));
        org.awaitility.Awaitility.await()
            .atMost(5, TimeUnit.SECONDS)
            .until(() -> !connection.isCurrent());
        ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT);
        verify(regional, never()).end(any(), any());
        release.countDown();
        assertThatThrownBy(() -> play.get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(IllegalStateException.class);
        disconnect.get(5, TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }
    }
    verify(regional).end(address, EndReason.ENDED_BY_ACCOUNT);
    verify(regional, never()).end(address, EndReason.DISCONNECTED);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void stopWaitsForRegionalTeardownInsideTheExistingLimit(boolean stuck) throws Exception {
    var beans = new StaticListableBeanFactory(Map.of("admissions", mock(AdmittedSessions.class)));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class),
            stuck ? Duration.ofMillis(300) : Duration.ofSeconds(15));
    var regional = mock(RegionalPlay.class);
    playing.regionalPlay(regional);
    var address = mock(Address.class);
    var player = mock(RegionPlayerCommands.class);
    when(player.address()).thenReturn(address);
    when(regional.open(any(), any(), any())).thenReturn(player);
    var waiting = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    doAnswer(
            call -> {
              // The connection's end is recorded before the wait looks for finished sessions.
              verify(regional).end(address, EndReason.DISCONNECTED);
              waiting.countDown();
              try {
                release.await();
              } catch (InterruptedException expired) {
                interrupted.countDown();
                throw expired;
              }
              return null;
            })
        .when(regional)
        .awaitTeardowns();
    var socket = socket();
    playing.start();
    playing.open(socket);
    playing.require(socket).serve(mock(OrdinaryGameplayAdmissionOwner.Admitted.class));
    var stop = Thread.startVirtualThread(playing::stop);
    try {
      assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
      if (!stuck) {
        assertThat(stop.join(Duration.ofMillis(200))).isFalse();
        release.countDown();
      }
      assertThat(stop.join(Duration.ofSeconds(5))).isTrue();
      if (stuck) assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    } finally {
      release.countDown();
    }
  }

  @Test
  void aNewLoginCanPlayWhileThePreviousSocketIsStuckClosing() throws Exception {
    var admissions = mock(AdmittedSessions.class);
    var beans = new StaticListableBeanFactory(Map.of("served", admissions));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var old = socket("42");
    var fresh = socket("43");
    var first = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var second = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    var served = mock(AdmittedSessions.Session.class);
    var replacement = mock(AdmittedSessions.Session.class);
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(first), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return served;
        });
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(second), any())).thenReturn(replacement);
    var closing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(
            call -> {
              closing.countDown();
              await(release);
              return null;
            })
        .when(old)
        .close(any());
    playing.open(old);
    var previous = playing.require(old);
    previous.login(fixture().owner(), "player@example.test", "secret".toCharArray());
    previous.serve(first);
    var closingThread =
        Thread.startVirtualThread(
            () -> ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT));
    try {
      assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(previous.isCurrent()).isFalse();
      playing.open(fresh);
      var next = playing.require(fresh);
      next.login(fixture().owner(), "player@example.test", "secret".toCharArray());
      next.serve(second);
      ended.get().accept(AdmittedSessions.EndReason.ENDED_BY_ACCOUNT);
      assertThat(next.isCurrent()).isTrue();
    } finally {
      release.countDown();
    }
    assertThat(closingThread.join(Duration.ofSeconds(5))).isTrue();
    assertThat(playing.require(fresh).admittedOrdinary).isSameAs(second);
    verify(replacement, never()).close();
    verify(fresh, never()).close(any());
    playing.close(fresh, CloseStatus.NORMAL);
  }

  @Test
  void staleEndedCallbackDoesNotCloseReplacementLoginOrAdmission() throws Exception {
    var admissions = mock(AdmittedSessions.class);
    var served = mock(AdmittedSessions.Session.class);
    var newServed = mock(AdmittedSessions.Session.class);
    var beans = new StaticListableBeanFactory(Map.of("served", admissions));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var first = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var second = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var ended = new AtomicReference<Consumer<AdmittedSessions.EndReason>>();
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(first), any()))
        .thenAnswer(call -> {
          ended.set(call.getArgument(1));
          return served;
        });
    when(admissions.serve(org.mockito.ArgumentMatchers.eq(second), any())).thenReturn(newServed);
    var socket = socket();
    var fixture = fixture();
    var replacement = fixture();
    playing.open(socket);
    var connection = playing.require(socket);
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    when(ordinary.mayReplaceExpiredLocalAttempt(attempt)).thenReturn(true);
    connection.ordinaryAttempt = attempt;
    connection.serve(first);
    assertThat(connection.beginCommand()).isTrue();
    try {
      connection.login(replacement.owner(), ordinary, "new@example.test", "secret".toCharArray());
      verify(served).close();
      connection.serve(second);
    } finally {
      connection.endCommand();
    }
    ended.get().accept(AdmittedSessions.EndReason.UNCONFIRMED);
    assertThat(playing.require(socket)).isSameAs(connection);
    assertThat(connection.admittedOrdinary).isSameAs(second);
    verify(newServed, never()).close();
    verify(socket, never()).close(any());
    playing.close(socket, CloseStatus.NORMAL);
  }

  @Test
  void socketAndAdmissionTeardownProceedBeforeBlockedLoginRetirement() throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown));
    var playing =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    var socket = socket();
    var fixture = fixture();
    playing.open(socket);
    var connection = playing.require(socket);
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var transition = UUID.randomUUID();
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    connection.ordinaryAttempt = attempt;
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(fixture.cleanup().abandonAndRetire(fixture.original()))
        .thenAnswer(call -> {
          entered.countDown();
          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
          return null;
        });
    try (var executor = Executors.newSingleThreadExecutor()) {
      var closer = executor.submit(() -> playing.close(socket, CloseStatus.NORMAL));
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(closer.isDone()).isFalse();
        assertThat(connection.isCurrent()).isFalse();
        verify(socket, org.mockito.Mockito.timeout(5_000)).close(CloseStatus.NORMAL);
        verify(teardown, org.mockito.Mockito.timeout(5_000)).end(transition);
      } finally {
        release.countDown();
      }
      closer.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void stopWaitsForAnAdmissionWhoseConnectionIsAlreadyClosing() throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown));
    var ending =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class));
    ending.start();
    var socket = socket();
    ending.open(socket);
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    var fixture = fixture();
    ending.require(socket).login(fixture.owner(), "player@example.test", "secret".toCharArray());
    ending.require(socket).ordinaryAttempt = attempt;
    var closing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    org.mockito.Mockito.doAnswer(
            ignored -> {
              closing.countDown();
              assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
              return null;
            })
        .when(socket)
        .close(CloseStatus.GOING_AWAY);
    var tearingDown = new CountDownLatch(1);
    var releaseTeardown = new CountDownLatch(1);
    org.mockito.Mockito.doAnswer(
            ignored -> {
              tearingDown.countDown();
              assertThat(releaseTeardown.await(5, TimeUnit.SECONDS)).isTrue();
              return null;
            })
        .when(teardown)
        .end(transition);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var closer = executor.submit(() -> ending.close(socket, CloseStatus.GOING_AWAY));
      assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
      verify(fixture.cleanup(), org.mockito.Mockito.timeout(2_000))
          .abandonAndRetire(fixture.original());
      assertThatThrownBy(fixture.result()::compactJwtBytes)
          .isInstanceOf(IllegalStateException.class);
      var stop = executor.submit(() -> ending.stop());
      // Prove the stop caller actually entered the lifecycle before checking it is blocked.
      for (int i = 0; i < 1000 && ending.isRunning(); i++) Thread.sleep(1);
      assertThat(ending.isRunning()).isFalse();
      assertThatThrownBy(() -> stop.get(200, TimeUnit.MILLISECONDS))
          .isInstanceOf(java.util.concurrent.TimeoutException.class);
      release.countDown();
      assertThat(tearingDown.await(5, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> stop.get(200, TimeUnit.MILLISECONDS))
          .isInstanceOf(java.util.concurrent.TimeoutException.class);
      releaseTeardown.countDown();
      stop.get(5, TimeUnit.SECONDS);
      verify(teardown).end(transition);
      closer.get(5, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      releaseTeardown.countDown();
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void lifecycleDeadlineIncludesBlockedTransportAndPreservesCloseOwner(boolean alreadyClosing)
      throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown));
    var budget = Duration.ofMillis(300);
    var ending =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class),
            budget);
    ending.start();
    var socket = socket();
    ending.open(socket);
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    ending.require(socket).ordinaryAttempt = attempt;
    var closing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var transportCloseOwner = new CompletableFuture<Thread>();
    org.mockito.Mockito.doAnswer(
            ignored -> {
              transportCloseOwner.complete(Thread.currentThread());
              closing.countDown();
              await(release);
              return null;
            })
        .when(socket)
        .close(any());
    try (var executor = Executors.newFixedThreadPool(2)) {
      try {
        var closer =
            alreadyClosing
                ? executor.submit(() -> ending.close(socket, CloseStatus.GOING_AWAY))
                : null;
        if (alreadyClosing) assertThat(closing.await(2, TimeUnit.SECONDS)).isTrue();
        // Measure within the worker, not from submission; queueing and the caller's
        // latch wait must not become part of the lifecycle duration.
        var stop =
            executor.submit(() -> {
              long started = System.nanoTime();
              ending.stop();
              return System.nanoTime() - started;
            });
        assertThat(closing.await(2, TimeUnit.SECONDS)).isTrue();
        long stopElapsed = stop.get(2, TimeUnit.SECONDS);
        assertThat(stopElapsed)
            .as("blocked transport uses the configured lifecycle budget with scheduling tolerance")
            .isBetween(budget.minusMillis(50).toNanos(), budget.plusMillis(500).toNanos());
        assertThat(ending.isRunning()).isFalse();
        assertThatThrownBy(() -> ending.require(socket)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ending.open(socket("43")))
            .isInstanceOf(IllegalStateException.class);
        verify(teardown, org.mockito.Mockito.timeout(2_000).times(1)).end(transition);
        // The transport is still blocked. Destruction shares the already-expired
        // deadline rather than getting another 300 ms; allow 200 ms of scheduling tolerance.
        var destruction =
            executor.submit(() -> {
              long started = System.nanoTime();
              ending.closeAll();
              return System.nanoTime() - started;
            });
        assertThat(destruction.get(2, TimeUnit.SECONDS))
            .as("destruction must not renew the shutdown budget")
            .isLessThan(Duration.ofMillis(200).toNanos());
        verify(teardown, org.mockito.Mockito.times(1)).end(transition);
        assertThatThrownBy(ending::start).isInstanceOf(IllegalStateException.class);
        release.countDown();
        if (closer != null) {
          closer.get(2, TimeUnit.SECONDS);
        } else {
          // The lifecycle owns this virtual thread, not the caller's executor.
          // Wait for the complete close, not just the transport mock's return.
          assertThat(transportCloseOwner.get(2, TimeUnit.SECONDS).join(Duration.ofSeconds(2)))
              .as("shutdown-owned transport close has finished")
              .isTrue();
        }
        // A closed transport may have scheduled another asynchronous teardown.
        // The real lifecycle restart guard waits for all close owners and
        // registered teardown threads to drain before admitting a new generation.
        long drainedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (true) {
          try {
            ending.start();
            break;
          } catch (IllegalStateException stillClosing) {
            assertThat(System.nanoTime())
                .as("all previous lifecycle close and teardown owners have drained")
                .isLessThan(drainedBy);
            Thread.sleep(5);
          }
        }
        try {
          verify(teardown, org.mockito.Mockito.times(1)).end(transition);
          verify(socket, org.mockito.Mockito.times(1)).close(any());
        } finally {
          // No connections were opened in the empty restarted generation.
          ending.stop();
        }
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void restartWaitsForTeardownEvenAfterTheTransportHasClosed() throws Exception {
    var teardown = mock(AdmittedGameplayTeardown.class);
    var beans = new StaticListableBeanFactory(Map.of("teardown", teardown));
    var ending =
        new AuthenticatedDirectTextSessions(
            beans.getBeanProvider(AdmittedGameplayTeardown.class),
            beans.getBeanProvider(AdmittedSessions.class),
            Duration.ZERO);
    ending.start();
    var socket = socket();
    ending.open(socket);
    var transition = UUID.randomUUID();
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(attempt.possiblyAdmittedTransition()).thenReturn(Optional.of(transition));
    ending.require(socket).ordinaryAttempt = attempt;
    var teardownOwner = new CompletableFuture<Thread>();
    var releaseTeardown = new CountDownLatch(1);
    org.mockito.Mockito.doAnswer(
            ignored -> {
              teardownOwner.complete(Thread.currentThread());
              await(releaseTeardown);
              return null;
            })
        .when(teardown)
        .end(transition);
    try {
      // Close synchronously so stop has no transport worker left to block restart.
      ending.close(socket, CloseStatus.GOING_AWAY);
      verify(socket).close(CloseStatus.GOING_AWAY);
      Thread owner = teardownOwner.get(2, TimeUnit.SECONDS);
      ending.stop();
      assertThat(ending.isRunning()).isFalse();
      assertThatThrownBy(ending::start).isInstanceOf(IllegalStateException.class);
      releaseTeardown.countDown();
      assertThat(owner.join(Duration.ofSeconds(2))).isTrue();
      ending.start();
      assertThat(ending.isRunning()).isTrue();
    } finally {
      releaseTeardown.countDown();
      ending.stop();
    }
  }

  @Test
  void selectionFailuresPropagateThroughCustodyWithoutDiscardingExactLogin() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var fixture = fixture();
    var connection = sessions.require(socket);
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());

    var unknown = new DirectTextWorldSelectionService.UnknownWorldSelectorException();
    assertThatThrownBy(() ->
            connection.<Boolean>withLogin((original, result) ->
                connection.withCurrent(
                    original,
                    result,
                    transport -> {
                      throw unknown;
                    })))
        .isSameAs(unknown);

    var expired = new DirectTextWorldSelectionService.ExpiredWorldSelectionException();
    assertThatThrownBy(() ->
            connection.<Boolean>withLogin((original, result) ->
                connection.withCurrent(
                    original,
                    result,
                    transport -> {
                      throw expired;
                    })))
        .isSameAs(expired);

    assertThat(
            connection.<Boolean>withLogin((original, result) -> {
              assertThat(result).isSameAs(fixture.result());
              return connection.withCurrent(
                  original, result, transport -> transport.transportSessionId().equals("42"));
            }))
        .isTrue();

    sessions.close(socket, CloseStatus.NORMAL);
    verify(fixture.cleanup()).abandonAndRetire(fixture.original());
  }

  @Test
  void disconnectRevokesBeforeDrainingAndCleansOnlyAfterBorrowReturns() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var fixture = fixture();
    var connection = sessions.require(socket);
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var borrower =
          executor.submit(() ->
              connection.withLogin((original, result) -> {
                entered.countDown();
                await(release);
                return true;
              }));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var closer = executor.submit(() -> sessions.close(socket, CloseStatus.NORMAL));
      for (int i = 0; i < 1000 && connection.isCurrent(); i++) Thread.sleep(1);
      assertThat(connection.isCurrent()).isFalse();
      assertThat(closer.isDone()).isFalse();
      verify(fixture.cleanup(), never()).abandonAndRetire(any());
      verify(socket, never()).close(any());
      release.countDown();
      assertThatThrownBy(() -> borrower.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      closer.get(5, TimeUnit.SECONDS);
      verify(fixture.cleanup()).abandonAndRetire(fixture.original());
      verify(socket).close(CloseStatus.NORMAL);
    } finally {
      release.countDown();
    }
  }

  @Test
  void replacementCannotActivateBeforeOldGenerationDrainsOrReconstructOldLogin() throws Exception {
    var socket = socket();
    sessions.open(socket);
    var fixture = fixture();
    var connection = sessions.require(socket);
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var replacement = socket();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var borrower =
          executor.submit(() ->
              connection.withLogin((original, result) -> {
                entered.countDown();
                await(release);
                return true;
              }));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var replacing = executor.submit(() -> sessions.open(replacement));
      for (int i = 0; i < 1000 && connection.isCurrent(); i++) Thread.sleep(1);
      assertThat(connection.isCurrent()).isFalse();
      assertThatThrownBy(() -> sessions.require(replacement))
          .isInstanceOf(IllegalStateException.class);
      assertThat(replacing.isDone()).isFalse();
      release.countDown();
      assertThatThrownBy(() -> borrower.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      replacing.get(5, TimeUnit.SECONDS);
      var current = sessions.require(replacement);
      assertThatThrownBy(() -> current.withLogin((original, result) -> true))
          .isInstanceOf(IllegalStateException.class);
      verify(socket).close(new CloseStatus(1012, "backend_generation_closed"));
      sessions.close(socket, CloseStatus.NORMAL);
      assertThat(sessions.require(replacement)).isSameAs(current);
      sessions.close(replacement, CloseStatus.NORMAL);
      verify(fixture.cleanup()).abandonAndRetire(fixture.original());
    } finally {
      release.countDown();
    }
  }

  @Test
  void overlappingReplacementsDrainTheWholePredecessorChainBeforeActivation() throws Exception {
    var originalSocket = socket();
    sessions.open(originalSocket);
    var fixture = fixture();
    var originalConnection = sessions.require(originalSocket);
    originalConnection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var middle = socket();
    var latest = socket();
    try (var executor = Executors.newFixedThreadPool(3)) {
      var borrower =
          executor.submit(() ->
              originalConnection.withLogin((coordinates, result) -> {
                entered.countDown();
                await(release);
                return true;
              }));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var firstReplacement = executor.submit(() -> sessions.open(middle));
      for (int i = 0; i < 1000 && originalConnection.isCurrent(); i++) Thread.sleep(1);
      assertThat(originalConnection.isCurrent()).isFalse();
      var secondReplacement = executor.submit(() -> sessions.open(latest));
      for (int i = 0;
          i < 1000
              && !latest
                  .getAttributes()
                  .containsKey(AuthenticatedDirectTextSessions.class.getName());
          i++) Thread.sleep(1);
      assertThat(latest.getAttributes())
          .containsKey(AuthenticatedDirectTextSessions.class.getName());
      assertThatThrownBy(() -> sessions.require(latest)).isInstanceOf(IllegalStateException.class);
      assertThat(firstReplacement.isDone()).isFalse();
      assertThat(secondReplacement.isDone()).isFalse();
      verify(fixture.cleanup(), never()).abandonAndRetire(any());
      release.countDown();
      assertThatThrownBy(() -> borrower.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      firstReplacement.get(5, TimeUnit.SECONDS);
      secondReplacement.get(5, TimeUnit.SECONDS);
      var current = sessions.require(latest);
      assertThatThrownBy(() -> sessions.require(middle)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> current.withLogin((coordinates, result) -> true))
          .isInstanceOf(IllegalStateException.class);
      sessions.closeAll();
      verify(fixture.cleanup()).abandonAndRetire(fixture.original());
    } finally {
      release.countDown();
    }
  }

  @Test
  void shutdownRevokesEveryGenerationBeforeDrainingAndRefusesNewConnections() throws Exception {
    var first = socket("42");
    var second = socket("43");
    sessions.open(first);
    sessions.open(second);
    var firstFixture = fixture();
    var secondFixture = fixture();
    var firstConnection = sessions.require(first);
    var secondConnection = sessions.require(second);
    firstConnection.login(firstFixture.owner(), "player@example.test", "secret".toCharArray());
    secondConnection.login(secondFixture.owner(), "player@example.test", "secret".toCharArray());
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var borrower =
          executor.submit(() ->
              firstConnection.withLogin((original, result) -> {
                entered.countDown();
                await(release);
                return true;
              }));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      var shutdown = executor.submit(sessions::closeAll);
      for (int i = 0; i < 1000 && firstConnection.isCurrent(); i++) Thread.sleep(1);
      assertThat(firstConnection.isCurrent()).isFalse();
      assertThat(secondConnection.isCurrent()).isFalse();
      assertThat(shutdown.isDone()).isFalse();
      var newSocket = socket("44");
      assertThatThrownBy(() -> sessions.open(newSocket)).isInstanceOf(IllegalStateException.class);
      assertThat(newSocket.getAttributes())
          .doesNotContainKey(AuthenticatedDirectTextSessions.class.getName());
      release.countDown();
      assertThatThrownBy(() -> borrower.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      shutdown.get(5, TimeUnit.SECONDS);
      verify(firstFixture.cleanup()).abandonAndRetire(firstFixture.original());
      verify(secondFixture.cleanup()).abandonAndRetire(secondFixture.original());
      verify(first).close(new CloseStatus(1012, "backend_generation_closed"));
      verify(second).close(new CloseStatus(1012, "backend_generation_closed"));
      assertThatThrownBy(() -> sessions.open(newSocket)).isInstanceOf(IllegalStateException.class);
    } finally {
      release.countDown();
    }
  }

  @ParameterizedTest
  @CsvSource({"1000, logout", "1011, internal_error"})
  void callerCloseStatusIsRetainedAlongsideExactOriginalCleanup(int code, String reason)
      throws Exception {
    var socket = socket();
    sessions.open(socket);
    var fixture = fixture();
    var connection = sessions.require(socket);
    connection.login(fixture.owner(), "player@example.test", "secret".toCharArray());
    var status = new CloseStatus(code, reason);

    sessions.close(socket, status);
    sessions.close(socket, new CloseStatus(1012, "backend_generation_closed"));

    verify(socket).close(status);
    verify(fixture.cleanup()).abandonAndRetire(fixture.original());
    verify(socket, org.mockito.Mockito.times(1)).close(any());
    assertThat(connection.isCurrent()).isFalse();
    assertThatThrownBy(fixture.result()::compactJwtBytes).isInstanceOf(IllegalStateException.class);
  }

  private static WebSocketSession socket() throws Exception {
    return socket("42");
  }

  static WebSocketSession socket(String sessionId) throws Exception {
    var certificate = mock(X509Certificate.class);
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.of(List.of(6, "spiffe://firemud/ns/test/sa/spring-cloud-gateway")));
    when(certificate.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.2"));
    var request = new MockHttpServletRequest("GET", "/ws/game/tcp");
    request.setSecure(true);
    request.setLocalPort(8444);
    request.setAttribute(
        "jakarta.servlet.request.X509Certificate", new X509Certificate[] {certificate});
    request.addHeader("X-Client-IP", "203.0.113.7");
    request.addHeader("X-Proxy-Connection-Id", "99999999-9999-4999-8999-999999999999");
    request.addHeader("X-Firemud-Connection-Mode", "trusted_tcp_proxy");
    var ingress =
        AuthenticatedDirectTextIngress.authenticate(
            new ServletServerHttpRequest(request), 8444, "test", sessionId);
    var socket = mock(WebSocketSession.class);
    var attributes = new java.util.concurrent.ConcurrentHashMap<String, Object>();
    attributes.put(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress);
    when(socket.getAttributes()).thenReturn(attributes);
    when(socket.isOpen()).thenReturn(true);
    return socket;
  }

  private static Fixture fixture() throws Exception {
    var original =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 1);
    var evidence =
        new CanonicalGameplayLoginResult.NonSecretEvidence(
            UUID.randomUUID(),
            original.requestId(),
            original.callerContextId(),
            UUID.randomUUID(),
            "a".repeat(64),
            "game-session-account-delegation/v1",
            1000,
            1000,
            1200,
            "1",
            "3",
            ByteString.EMPTY,
            ByteString.EMPTY,
            ByteString.EMPTY);
    var resultConstructor =
        CanonicalGameplayLoginResult.class.getDeclaredConstructor(
            byte[].class, CanonicalGameplayLoginResult.NonSecretEvidence.class);
    resultConstructor.setAccessible(true);
    var result =
        resultConstructor.newInstance(
            "controlled-private-token".getBytes(StandardCharsets.US_ASCII), evidence);
    var cleanup = mock(InitialGameplayLoginCleanupOwner.class);
    when(cleanup.abandonAndRetire(original))
        .thenReturn(
            new InitialGameplayLoginCleanupOwner.CleanupObservation(
                original,
                InitialGameplayLoginCleanupOwner.Status.HELD,
                Optional.empty(),
                Optional.empty()));
    var installed =
        InitialGameplayLoginOwner.Outcome.class.getDeclaredMethod(
            "installed",
            InitialGameplayLoginAttemptCoordinates.class,
            CanonicalGameplayLoginResult.class,
            InitialGameplayLoginCleanupOwner.class);
    installed.setAccessible(true);
    var outcome =
        (InitialGameplayLoginOwner.Outcome) installed.invoke(null, original, result, cleanup);
    var owner = mock(InitialGameplayLoginOwner.class);
    when(owner.receive(any())).thenReturn(outcome);
    return new Fixture(owner, original, result, cleanup);
  }

  /** One idle sweep, and every close it started. */
  static void closeIdle(AuthenticatedDirectTextSessions sessions) throws InterruptedException {
    for (var closing : sessions.closeIdle()) {
      assertThat(closing.join(Duration.ofSeconds(5))).isTrue();
    }
  }

  static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private record Fixture(
      InitialGameplayLoginOwner owner,
      InitialGameplayLoginAttemptCoordinates original,
      CanonicalGameplayLoginResult result,
      InitialGameplayLoginCleanupOwner cleanup) {}
}
