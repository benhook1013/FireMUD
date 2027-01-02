package net.firedevops.firemud.gamesession.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Stream;
import net.firedevops.firemud.account.v1.JoinPublicProductionMembershipResponse;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.ExpiredWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.StaleWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.UnknownWorldSelectorException;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandPayload;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.config.PresentationProperties;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.presentation.TextPlayerOutputRenderer;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryConflictException;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayHelpTopics;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.socket.WebSocketSession;

/** Wire-selector routing with controlled owners, not source qualification or admission proof. */
class AuthenticatedDirectTextCommandReceiverTest {
  @Test
  void authenticatedLoginWithoutOwnerRefusesBeforeDispatch() {
    var fixture = fixture();
    var command =
        new TextCommand(
            TextCommandType.LOGIN,
            List.of("player@example.test", "transient-secret"),
            "LOGIN player@example.test transient-secret");
    assertThat(command.credentialsPayload()).isPresent();

    var result = fixture.receiver.receive(fixture.socket, command);

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("UNAVAILABLE");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("Authenticated gameplay authority unavailable");
    verifyOnlyTransportRead(fixture.connection);
    verifyNoInteractions(fixture.lobby, fixture.selections);
  }

  @Test
  @SuppressWarnings("unchecked")
  void emailNormalizationRejectionReturnsUsageBeforeProtectedOwnerLookup() {
    var socket = mock(WebSocketSession.class);
    var sessions = mock(AuthenticatedDirectTextSessions.class);
    var connection = mock(AuthenticatedDirectTextSessions.Connection.class);
    when(connection.touch()).thenReturn(true);
    when(connection.beginCommand()).thenReturn(true);
    when(sessions.require(socket)).thenReturn(connection);
    ObjectProvider<InitialGameplayLoginOwner> logins = mock(ObjectProvider.class);
    ObjectProvider<DirectTextWorldSelectionService> selections = mock(ObjectProvider.class);
    ObjectProvider<DirectTextAuthenticatedLobbyOwner> lobbies = mock(ObjectProvider.class);
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(sessions, logins, selections, lobbies);
    var malformedEmail = " \u0000 ";
    var command =
        new TextCommand(
            TextCommandType.LOGIN,
            List.of(malformedEmail, "secret"),
            "LOGIN malformed secret",
            "LOGIN",
            new TextCommandPayload.Credentials(malformedEmail, "secret"));

    var result = receiver.receive(socket, command);

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage()).isEqualTo("Usage: LOGIN <email> <password>");
    verify(logins, never()).getIfAvailable();
    verifyOnlyTransportRead(connection);
  }

  @Test
  void joinUsesOneFriendlyWorldSelectorButDispatchesOnlyTheRetainedScope() {
    var fixture = fixture();
    when(fixture.lobby.join(null, null, fixture.connection, null))
        .thenReturn(
            new DirectTextAuthenticatedLobbyOwner.Observation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING,
                Optional.of(JoinPublicProductionMembershipResponse.getDefaultInstance())));
    var result =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));
    assertThat(result.commandResult().accepted()).isTrue();
    verify(fixture.selections).resolve(fixture.connection.menu, "demo");
    verify(fixture.lobby).join(null, null, fixture.connection, null);
  }

  @Test
  void unknownRealmSelectorReturnsActionableInvalidArgument() {
    var fixture = fixture();
    when(fixture.lobby.realms(null, null, fixture.connection, fixture.connection.menu, "missing"))
        .thenThrow(new UnknownWorldSelectorException());

    var result =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.REALMS, List.of("missing"), "REALMS missing"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("Unknown or ambiguous world selector. Run WORLDS and choose a listed selector.");
  }

  @Test
  void rejectedRealmSelectorPreservesAdmissionUntilReplacementSucceeds() {
    var fixture = fixture();
    var priorScope = fixture.connection.selectedScope;
    var joined =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            priorScope, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    var admitted = mock(InstalledFixtureFinalAdmission.Admitted.class);
    fixture.connection.joinedFixture = joined;
    fixture.connection.admittedFixture = admitted;
    when(fixture.lobby.realms(null, null, fixture.connection, fixture.connection.menu, "missing"))
        .thenThrow(new UnknownWorldSelectorException());

    var rejected =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.REALMS, List.of("missing"), "REALMS missing"));

    assertThat(rejected.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(fixture.connection.selectedScope).isSameAs(priorScope);
    assertThat(fixture.connection.joinedFixture).isSameAs(joined);
    assertThat(fixture.connection.admittedFixture).isSameAs(admitted);

    var replacement = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = mock(CanonicalPlayableTarget.class);
    when(replacement.publicTarget()).thenReturn(target);
    when(target.realmDisplayName()).thenReturn("Replacement realm");
    when(fixture.lobby.realms(null, null, fixture.connection, fixture.connection.menu, "other"))
        .thenReturn(replacement);

    var accepted =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.REALMS, List.of("other"), "REALMS other"));

    assertThat(accepted.commandResult().accepted()).isTrue();
    assertThat(fixture.connection.selectedScope).isSameAs(replacement);
    assertThat(fixture.connection.joinedFixture).isNull();
    assertThat(fixture.connection.admittedFixture).isNull();
  }

  @ParameterizedTest
  @EnumSource(
      value = TextCommandType.class,
      names = {"JOIN", "PLAY"})
  void concurrentLobbyOrPlayCommandCannotCrossAnInFlightRealmChange(TextCommandType next)
      throws Exception {
    var fixture = fixture();
    var originalScope = fixture.connection.selectedScope;
    var originalJoin =
        new AuthenticatedDirectTextSessions.JoinedFixture(
            originalScope, CanonicalInitialPlayerLocationRequest.getDefaultInstance());
    fixture.connection.joinedFixture = originalJoin;
    var replacement = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = originalScope.publicTarget();
    when(replacement.publicTarget()).thenReturn(target);
    when(target.realmDisplayName()).thenReturn("Replacement realm");
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(fixture.lobby.realms(null, null, fixture.connection, fixture.connection.menu, "demo"))
        .thenAnswer(invocation -> {
          entered.countDown();
          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
          return replacement;
        });
    when(fixture.lobby.join(null, null, fixture.connection, null))
        .thenReturn(
            new DirectTextAuthenticatedLobbyOwner.Observation(
                UUID.randomUUID(),
                UUID.randomUUID(),
                DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING,
                Optional.of(JoinPublicProductionMembershipResponse.getDefaultInstance())));
    var started = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var realms =
          executor.submit(() ->
              fixture.receiver.receive(
                  fixture.socket,
                  new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo")));
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var concurrent =
            executor.submit(() -> {
              started.countDown();
              return fixture.receiver.receive(
                  fixture.socket, new TextCommand(next, List.of("demo"), next + " demo"));
            });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> concurrent.get(200, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        verify(fixture.lobby, never()).join(null, null, fixture.connection, null);
        assertThat(fixture.connection.selectedScope).isSameAs(originalScope);
        assertThat(fixture.connection.joinedFixture).isSameAs(originalJoin);

        release.countDown();
        assertThat(realms.get(5, TimeUnit.SECONDS).commandResult().accepted()).isTrue();
        var result = concurrent.get(5, TimeUnit.SECONDS).commandResult();
        assertThat(fixture.connection.selectedScope).isSameAs(replacement);
        assertThat(fixture.connection.joinedFixture).isNull();
        if (next == TextCommandType.JOIN) {
          assertThat(result.accepted()).isTrue();
          verify(fixture.lobby).join(null, null, fixture.connection, null);
        } else {
          assertThat(result.errorCode()).isEqualTo("ADMISSION_UNAVAILABLE");
        }
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void unknownJoinSelectorReturnsActionableInvalidArgumentBeforeLobbyDispatch() {
    var fixture = fixture();
    when(fixture.selections.resolve(fixture.connection.menu, "missing"))
        .thenThrow(new UnknownWorldSelectorException());

    var result =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.JOIN, List.of("missing"), "JOIN missing"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("Unknown or ambiguous world selector. Run WORLDS and choose a listed selector.");
    verifyNoInteractions(fixture.lobby);
  }

  @Test
  void expiredRealmMenuReturnsActionableInvalidArgumentAfterTheGuardedLobbyCall() {
    var fixture = fixture();
    when(fixture.lobby.realms(null, null, fixture.connection, fixture.connection.menu, "demo"))
        .thenThrow(new ExpiredWorldSelectionException());

    var result =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("World menu expired. Run WORLDS and choose a listed selector again.");
    verify(fixture.lobby).realms(null, null, fixture.connection, fixture.connection.menu, "demo");
  }

  @Test
  void expiredJoinMenuReturnsActionableInvalidArgumentBeforeLobbyDispatch() {
    var fixture = fixture();
    when(fixture.selections.resolve(fixture.connection.menu, "demo"))
        .thenThrow(new ExpiredWorldSelectionException());

    var result =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("World menu expired. Run WORLDS and choose a listed selector again.");
    verifyNoInteractions(fixture.lobby);
  }

  @Test
  void staleRealmMenuReturnsActionableSelectionStaleAfterTheGuardedLobbyCall() {
    var fixture = fixture();
    when(fixture.lobby.realms(null, null, fixture.connection, fixture.connection.menu, "demo"))
        .thenThrow(new StaleWorldSelectionException());

    var result =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("SELECTION_STALE");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("World selection is stale. Run WORLDS, then REALMS.");
    verify(fixture.lobby).realms(null, null, fixture.connection, fixture.connection.menu, "demo");
  }

  @Test
  void staleJoinMenuReturnsActionableSelectionStaleBeforeLobbyDispatch() {
    var fixture = fixture();
    when(fixture.selections.resolve(fixture.connection.menu, "demo"))
        .thenThrow(new StaleWorldSelectionException());

    var result =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("SELECTION_STALE");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("World selection is stale. Run WORLDS, then REALMS.");
    verifyNoInteractions(fixture.lobby);
  }

  @Test
  void refusedJoinReportsTheExactInvalidArgumentOrUnavailableError() {
    var fixture = fixture();
    var empty =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.JOIN, List.of(), "JOIN"));
    assertThat(empty.commandResult().accepted()).isFalse();
    assertThat(empty.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(empty.commandResult().errorMessage()).isEqualTo("Usage: JOIN <world>");

    var excessive =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.JOIN, List.of("demo", "production"), "JOIN"));
    assertThat(excessive.commandResult().accepted()).isFalse();
    assertThat(excessive.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(excessive.commandResult().errorMessage()).isEqualTo("Usage: JOIN <world>");

    var unresolved = fixture();
    when(unresolved.selections.resolve(unresolved.connection.menu, "demo"))
        .thenReturn(Optional.empty());
    var unresolvedResult =
        unresolved.receiver.receive(
            unresolved.socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));
    assertThat(unresolvedResult.commandResult().accepted()).isFalse();
    assertThat(unresolvedResult.commandResult().errorCode()).isEqualTo("UNAVAILABLE");
    assertThat(unresolvedResult.commandResult().errorMessage())
        .isEqualTo("Authenticated gameplay authority unavailable");
    verifyNoInteractions(unresolved.lobby);
  }

  @Test
  void loginAndLobbyObservationsNeverSubstituteForCanonicalPlayAdmission() {
    var fixture = fixture();
    var command =
        new TextCommand(
            TextCommandType.PLAY,
            List.of("demo", "production", "hero"),
            "PLAY demo production hero");
    var result = fixture.receiver.receive(fixture.socket, command);
    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("ADMISSION_UNAVAILABLE");
    var wireResponse =
        new TextPlayerOutputRenderer(new PresentationProperties())
            .renderAll(command, result.commandResult(), result.outputs());
    assertThat(wireResponse)
        .isEqualTo("ERROR ADMISSION_UNAVAILABLE Canonical gameplay admission unavailable")
        .doesNotContain("ENTITLEMENT_UNAVAILABLE");
    verifyNoInteractions(fixture.lobby, fixture.selections);
  }

  @Test
  void ordinaryOwnerNeverUsesFixtureWebSocketOrUnjoinedPlay() {
    var socket = mock(WebSocketSession.class);
    var sessions = mock(AuthenticatedDirectTextSessions.class);
    var connection = mock(AuthenticatedDirectTextSessions.Connection.class);
    when(connection.touch()).thenReturn(true);
    when(sessions.require(socket)).thenReturn(connection);
    var ordinary =
        mock(net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner.class);
    var beans = new StaticListableBeanFactory(Map.of("ordinary", ordinary));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class),
            null,
            null,
            null,
            null,
            null,
            null,
            beans.getBeanProvider(
                net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner.class),
            null);
    var command = new TextCommand(TextCommandType.PLAY, List.of("demo"), "PLAY demo");
    when(connection.isOrdinaryTransport()).thenReturn(false);
    assertThat(receiver.receive(socket, command).commandResult().errorCode())
        .isEqualTo("ADMISSION_UNAVAILABLE");
    verify(connection, never()).beginCommand();
    verifyNoInteractions(ordinary);

    when(connection.isOrdinaryTransport()).thenReturn(true);
    when(connection.beginCommand()).thenReturn(false);
    assertThat(receiver.receive(socket, command).commandResult().errorCode())
        .isEqualTo("UNAVAILABLE");
    verify(connection, never()).endCommand();
    verifyNoInteractions(ordinary);

    when(connection.beginCommand()).thenReturn(true);
    when(connection.withLogin(any()))
        .thenAnswer(invocation -> {
          BiFunction<InitialGameplayLoginAttemptCoordinates, CanonicalGameplayLoginResult, Object>
              action = invocation.getArgument(0);
          return action.apply(null, null);
        });
    assertThat(connection.joinedOrdinary).isNull();

    var unjoined = receiver.receive(socket, command);

    assertThat(unjoined.commandResult().accepted()).isFalse();
    assertThat(unjoined.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(unjoined.commandResult().errorMessage())
        .isEqualTo("Run JOIN <world> before PLAY <world>");
    verify(connection).withLogin(any());
    verify(connection).endCommand();
    for (var input :
        List.of(
            new TextCommand(TextCommandType.LOOK, List.of(), "LOOK"),
            new TextCommand(TextCommandType.MOVE, List.of("north"), "MOVE north"))) {
      var refusal = receiver.receive(socket, input).commandResult();
      assertThat(refusal.errorCode()).isEqualTo("ADMISSION_UNAVAILABLE");
      assertThat(refusal.errorMessage()).isEqualTo("Complete PLAY before " + input.type().name());
    }
    verifyNoInteractions(ordinary);
  }

  @Test
  void joinedOrdinaryPlayRetainsAdmissionAndRevalidatesAfterMenuExpiry() {
    var socket = mock(WebSocketSession.class);
    var sessions = mock(AuthenticatedDirectTextSessions.class);
    var connection = mock(AuthenticatedDirectTextSessions.Connection.class);
    when(connection.touch()).thenReturn(true);
    when(sessions.require(socket)).thenReturn(connection);
    when(connection.isOrdinaryTransport()).thenReturn(true);
    when(connection.beginCommand()).thenReturn(true);
    when(connection.isCurrent()).thenReturn(true);
    var original = mock(InitialGameplayLoginAttemptCoordinates.class);
    var login = mock(CanonicalGameplayLoginResult.class);
    when(connection.withLogin(any()))
        .thenAnswer(invocation -> {
          BiFunction<InitialGameplayLoginAttemptCoordinates, CanonicalGameplayLoginResult, Object>
              action = invocation.getArgument(0);
          return action.apply(original, login);
        });
    var menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    var scope = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = mock(CanonicalPlayableTarget.class);
    var scopeId = UUID.randomUUID();
    var joinId = UUID.randomUUID();
    when(scope.recordId()).thenReturn(scopeId);
    when(scope.publicTarget()).thenReturn(target);
    when(target.realmDisplayName()).thenReturn("Production");
    connection.menu = menu;
    connection.selectedScope = scope;
    var selections = mock(DirectTextWorldSelectionService.class);
    var expired = new AtomicBoolean();
    when(selections.resolve(menu, "demo"))
        .thenAnswer(invocation -> {
          if (expired.get()) throw new ExpiredWorldSelectionException();
          return Optional.of(target);
        });
    var lobby = mock(DirectTextAuthenticatedLobbyOwner.class);
    when(lobby.join(original, login, connection, scopeId))
        .thenReturn(
            new DirectTextAuthenticatedLobbyOwner.Observation(
                scopeId,
                joinId,
                DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING,
                Optional.of(JoinPublicProductionMembershipResponse.getDefaultInstance())));
    var currentJoin = mock(DirectTextAuthenticatedLobbyOwner.CurrentJoin.class);
    when(lobby.withCurrentCompletedJoin(
            eq(original), eq(login), eq(connection), eq(scopeId), eq(joinId), any()))
        .thenAnswer(invocation -> {
          Function<DirectTextAuthenticatedLobbyOwner.CurrentJoin, Object> action =
              invocation.getArgument(5);
          return action.apply(currentJoin);
        });
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    doAnswer(
            invocation -> {
              connection.admittedOrdinary = invocation.getArgument(0);
              return null;
            })
        .when(connection)
        .serve(admitted);
    var interrupted = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    when(ordinary.begin(currentJoin)).thenReturn(interrupted, attempt);
    when(ordinary.admit(eq(interrupted), eq(currentJoin), eq(login), any()))
        .thenThrow(
            OrdinaryGameplayAdmissionOwner.RegionStartingException.class,
            CanonicalGameplayBindingInventoryConflictException.CharacterInPlay.class);
    when(ordinary.mayReplaceExpiredLocalAttempt(interrupted)).thenReturn(false, true);
    when(ordinary.admit(eq(attempt), eq(currentJoin), eq(login), any()))
        .thenAnswer(invocation -> {
          assertThat(invocation.<BooleanSupplier>getArgument(3).getAsBoolean()).isTrue();
          return admitted;
        });
    when(ordinary.requireAdmitted(eq(admitted), eq(scope), eq(joinId), eq(login), any()))
        .thenAnswer(invocation -> {
          assertThat(invocation.<BooleanSupplier>getArgument(4).getAsBoolean()).isTrue();
          return mock(OrdinaryGameplayAdmissionOwner.VerifiedAdmission.class);
        });
    var beans =
        new StaticListableBeanFactory(
            Map.of("ordinary", ordinary, "lobby", lobby, "selections", selections));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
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

    var join =
        receiver.receive(
            socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));
    assertThat(join.commandResult().accepted()).isTrue();
    assertThat(connection.joinedOrdinary.scope()).isSameAs(scope);
    assertThat(connection.joinedOrdinary.joinRequestId()).isEqualTo(joinId);
    var command = new TextCommand(TextCommandType.PLAY, List.of("demo"), "PLAY demo");
    // An unavailable scheduler leaves one attempt. Reuse it until the durable settlement
    // excludes FINAL. The next PLAY on this same live JOIN may then start a fresh one.
    for (var reason : List.of("The region is still starting", "already in play")) {
      var waiting = receiver.receive(socket, command).commandResult();
      assertThat(waiting.accepted()).isFalse();
      assertThat(waiting.errorMessage()).contains(reason).containsIgnoringCase("try PLAY again");
      assertThat(connection.ordinaryAttempt).isSameAs(interrupted);
      assertThat(connection.admittedOrdinary).isNull();
    }
    verify(ordinary).begin(currentJoin);
    var first = receiver.receive(socket, command);

    assertThat(first.commandResult().accepted()).isTrue();
    assertThat(connection.ordinaryAttempt).isSameAs(attempt);
    assertThat(connection.admittedOrdinary).isSameAs(admitted);
    assertThat(connection.ordinaryPlaySelector).isEqualTo("demo");
    verify(ordinary, times(2)).begin(currentJoin);
    verify(ordinary).admit(eq(attempt), eq(currentJoin), eq(login), any());
    verify(ordinary, never()).requireAdmitted(any(), any(), any(), any(), any());

    // Any new menu resolution would refuse expiry, so retained PLAY must not consult it.
    expired.set(true);
    var retry = receiver.receive(socket, command);

    assertThat(retry.commandResult().accepted()).isTrue();
    assertThat(
            new TextPlayerOutputRenderer(new PresentationProperties())
                .renderAll(command, retry.commandResult(), retry.outputs()))
        .contains("Now playing Production");
    assertThat(connection.ordinaryAttempt).isSameAs(attempt);
    assertThat(connection.admittedOrdinary).isSameAs(admitted);
    // A LOGOUT that stopped partway leaves the admission in place. PLAY must not resume it.
    when(connection.isLogoutUnfinished()).thenReturn(true);
    var leaving = receiver.receive(socket, command).commandResult();
    assertThat(leaving.accepted()).isFalse();
    assertThat(leaving.errorCode()).isEqualTo("UNAVAILABLE");
    assertThat(leaving.errorMessage()).contains("Try LOGOUT again");
    when(connection.isLogoutUnfinished()).thenReturn(false);
    // Even after a successful PLAY, a command the regional path did not take must
    // never fall through to the fixture or the numeric interpreter.
    for (var unhandled :
        List.of(
            new TextCommand(TextCommandType.BLOCK, List.of(), "BLOCK"),
            new TextCommand(TextCommandType.WEAR, List.of("torch"), "WEAR torch"),
            new TextCommand(TextCommandType.REMOVE, List.of("torch"), "REMOVE torch"),
            new TextCommand(TextCommandType.GET, List.of("stone"), "GET stone"),
            new TextCommand(
                TextCommandType.PUT, List.of("stone", "INTO", "bag"), "PUT stone INTO bag"),
            new TextCommand(
                TextCommandType.TAKE, List.of("stone", "FROM", "bag"), "TAKE stone FROM bag"))) {
      assertThat(receiver.receive(socket, unhandled).commandResult().errorCode())
          .as(unhandled.rawLine())
          .isEqualTo("FEATURE_UNAVAILABLE");
    }
    assertThat(connection.admittedOrdinary).isSameAs(admitted);
    verify(ordinary).requireAdmitted(eq(admitted), eq(scope), eq(joinId), eq(login), any());
    verify(ordinary, times(2)).begin(currentJoin);
    verify(ordinary).admit(eq(attempt), eq(currentJoin), eq(login), any());
    verify(ordinary, times(2)).admit(eq(interrupted), eq(currentJoin), eq(login), any());
    verify(ordinary, times(2)).mayReplaceExpiredLocalAttempt(interrupted);
    verify(ordinary, times(2))
        .recoverAdmitted(eq(interrupted), eq(scope), eq(joinId), eq(login), any());
    verify(selections, times(4)).resolve(menu, "demo");
    verify(lobby).join(original, login, connection, scopeId);
    verify(lobby, times(3))
        .withCurrentCompletedJoin(
            eq(original), eq(login), eq(connection), eq(scopeId), eq(joinId), any());
    verifyNoMoreInteractions(ordinary, lobby, selections);
  }

  @Test
  void helpListsOnlyWhatWorksHereAndAddsTheWorldsTopicsInPlay() {
    var socket = mock(WebSocketSession.class);
    var sessions = mock(AuthenticatedDirectTextSessions.class);
    var connection = mock(AuthenticatedDirectTextSessions.Connection.class);
    when(connection.touch()).thenReturn(true);
    when(sessions.require(socket)).thenReturn(connection);
    when(connection.isOrdinaryTransport()).thenReturn(true);
    when(connection.beginCommand()).thenReturn(true);
    var ordinary = mock(OrdinaryGameplayAdmissionOwner.class);
    var published = mock(OrdinaryGameplayHelpTopics.class);
    var beans = new StaticListableBeanFactory(Map.of("ordinary", ordinary, "help", published));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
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
            beans.getBeanProvider(OrdinaryGameplayHelpTopics.class));

    assertThat(help(receiver, socket)).contains("LOGIN", "WORLDS").doesNotContain("LOOK", "PLAY <");
    when(connection.isLoggedIn()).thenReturn(true);
    assertThat(help(receiver, socket)).contains("REALMS", "JOIN", "PLAY").doesNotContain("LOOK");
    assertThat(help(receiver, socket, "lawn")).startsWith("ERROR HELP_UNKNOWN_TOPIC ");
    verifyNoInteractions(published);

    connection.admittedOrdinary = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    var scope = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = mock(CanonicalPlayableTarget.class);
    when(scope.publicTarget()).thenReturn(target);
    connection.joinedOrdinary =
        new AuthenticatedDirectTextSessions.JoinedOrdinary(scope, UUID.randomUUID());
    assertThat(help(receiver, socket, "look")).contains("ways out");
    verifyNoInteractions(published);
    when(published.read(target)).thenReturn(WorldContentFixture.twoRooms().topics());
    assertThat(help(receiver, socket))
        .startsWith("OK HELP\nCommands:\n")
        .contains("LOOK", "MOVE", "LOGOUT", "- HELP GARDEN: The test garden")
        .contains("SAY", "WHISPER", "TELL", "INVENTORY", "GET", "DROP", "PUT", "TAKE", "WEAR")
        .contains("REMOVE", "AFK")
        .doesNotContain("LOGIN", "PLAY");
    for (var word : List.of("garden", "LAWN")) {
      assertThat(help(receiver, socket, word))
          .contains("The test garden\n\nIt lies east of the hall.\nThat is all.");
    }
    assertThat(help(receiver, socket, "north")).contains("MOVE <direction>");
    assertThat(help(receiver, socket, "inv")).contains("INVENTORY\n");
    assertThat(help(receiver, socket, "put")).contains("PUT <item> IN <container>");
    assertThat(help(receiver, socket, "attic"))
        .startsWith("ERROR HELP_UNKNOWN_TOPIC ")
        .doesNotContain("attic");
    assertThat(help(receiver, socket, "the", "garden"))
        .startsWith("ERROR INVALID_ARGUMENT Usage: HELP");

    // The commands stay readable when the world's own topics are not.
    when(published.read(target)).thenThrow(new IllegalStateException("private-source"));
    assertThat(help(receiver, socket)).contains("LOOK", "can't be read").doesNotContain("private");
    assertThat(help(receiver, socket, "look")).contains("ways out");
    assertThat(help(receiver, socket, "garden")).startsWith("ERROR UNAVAILABLE ");
  }

  @Test
  void aTopicCanNeverHideACommand() {
    // Every word the parser knows, whether or not the first walk supports that command yet.
    for (var word : WorldContent.COMMAND_WORDS) {
      assertThat(TextCommandType.fromToken(word)).as(word).isNotEqualTo(TextCommandType.UNKNOWN);
    }
    for (var type : TextCommandType.values()) {
      if (TextCommandType.fromToken(type.name()) == type && type != TextCommandType.UNKNOWN) {
        assertThat(WorldContent.COMMAND_WORDS).contains(type.name().toLowerCase(Locale.ROOT));
      }
    }
  }

  private static String help(
      AuthenticatedDirectTextCommandReceiver receiver, WebSocketSession socket, String... words) {
    var command =
        new TextCommand(
            TextCommandType.HELP, List.of(words), ("HELP " + String.join(" ", words)).strip());
    var result = receiver.receive(socket, command);
    return new TextPlayerOutputRenderer(new PresentationProperties())
        .renderAll(command, result.commandResult(), result.outputs());
  }

  @ParameterizedTest
  @MethodSource("malformedCommands")
  void malformedCommandsReturnUsageBeforeOwnerOrLoginDispatch(TextCommand command) {
    var fixture = fixture();

    var result = fixture.receiver.receive(fixture.socket, command);

    assertThat(result.commandResult().accepted()).isFalse();
    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage()).startsWith("Usage: " + command.type());
    assertThat(
            new TextPlayerOutputRenderer(new PresentationProperties())
                .renderAll(command, result.commandResult(), result.outputs()))
        .startsWith("ERROR INVALID_ARGUMENT Usage: " + command.type());
    verifyOnlyTransportRead(fixture.connection);
    verifyNoInteractions(fixture.lobby, fixture.selections);
  }

  private static Stream<TextCommand> malformedCommands() {
    return Stream.of(
        new TextCommand(TextCommandType.LOGIN, List.of(), "LOGIN"),
        new TextCommand(TextCommandType.LOGIN, List.of("player@example.test"), "LOGIN"),
        new TextCommand(
            TextCommandType.LOGIN, List.of("player@example.test", "secret", "extra"), "LOGIN"),
        new TextCommand(TextCommandType.LOGIN, List.of(" ", "secret"), "LOGIN"),
        new TextCommand(TextCommandType.LOGIN, List.of("player@example.test", ""), "LOGIN"),
        new TextCommand(
            TextCommandType.LOGIN,
            List.of("player@example.test", "secret"),
            "LOGIN",
            "LOGIN",
            new TextCommandPayload.Credentials(null, "secret")),
        new TextCommand(
            TextCommandType.LOGIN,
            List.of("player@example.test", "secret"),
            "LOGIN",
            "LOGIN",
            new TextCommandPayload.Credentials("player@example.test", null)),
        new TextCommand(TextCommandType.REALMS, List.of(), "REALMS"),
        new TextCommand(TextCommandType.REALMS, List.of("demo", "extra"), "REALMS"),
        new TextCommand(TextCommandType.REALMS, List.of(" "), "REALMS"),
        new TextCommand(TextCommandType.JOIN, List.of(), "JOIN"),
        new TextCommand(TextCommandType.JOIN, List.of("demo", "extra"), "JOIN"),
        new TextCommand(TextCommandType.JOIN, List.of(" "), "JOIN"));
  }

  @Test
  void realmsBeforeWorldsExplainsTheRequiredLocalSequence() {
    var fixture = fixture();
    fixture.connection.menu = null;

    var result =
        fixture.receiver.receive(
            fixture.socket,
            new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo"));

    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage()).isEqualTo("Run WORLDS before REALMS <world>");
    verifyNoInteractions(fixture.lobby, fixture.selections);
  }

  @Test
  void joinBeforeRealmsExplainsTheRequiredLocalSequence() {
    var fixture = fixture();
    fixture.connection.selectedScope = null;

    var result =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));

    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage())
        .isEqualTo("Run WORLDS and REALMS <world> before JOIN <world>");
    verifyNoInteractions(fixture.lobby, fixture.selections);
  }

  @Test
  void differentResolvedWorldRequiresItsOwnRealmsSelection() {
    var fixture = fixture();
    when(fixture.selections.resolve(fixture.connection.menu, "other"))
        .thenReturn(Optional.of(mock(CanonicalPlayableTarget.class)));

    var result =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.JOIN, List.of("other"), "JOIN other"));

    assertThat(result.commandResult().errorCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.commandResult().errorMessage()).contains("REALMS <world>");
    verifyNoInteractions(fixture.lobby);
  }

  @Test
  void protectedOwnerAndSelectionFailuresRemainUnavailableRatherThanUsageErrors() {
    for (RuntimeException failure :
        List.of(
            new IllegalArgumentException("private-source"),
            new IllegalStateException("private-custody"))) {
      var realms = fixture();
      when(realms.lobby.realms(null, null, realms.connection, realms.connection.menu, "demo"))
          .thenThrow(failure);
      var realmResult =
          realms.receiver.receive(
              realms.socket,
              new TextCommand(TextCommandType.REALMS, List.of("demo"), "REALMS demo"));
      assertThat(realmResult.commandResult().errorCode()).isEqualTo("UNAVAILABLE");
      assertThat(realmResult.commandResult().errorMessage())
          .isEqualTo("Authenticated gameplay authority unavailable");

      var join = fixture();
      when(join.selections.resolve(join.connection.menu, "demo")).thenThrow(failure);
      var joinResult =
          join.receiver.receive(
              join.socket, new TextCommand(TextCommandType.JOIN, List.of("demo"), "JOIN demo"));
      assertThat(joinResult.commandResult().errorCode()).isEqualTo("UNAVAILABLE");
      assertThat(joinResult.commandResult().errorMessage())
          .isEqualTo("Authenticated gameplay authority unavailable");
      verifyNoInteractions(join.lobby);
    }
  }

  @Test
  void fixtureHelpUsesTheCommonCommandLease() {
    var fixture = fixture();
    var result =
        fixture.receiver.receive(
            fixture.socket, new TextCommand(TextCommandType.HELP, List.of(), "HELP"));
    assertThat(result.commandResult().accepted()).isTrue();
    verify(fixture.connection).beginCommand();
    verify(fixture.connection).endCommand();
  }

  private static void verifyOnlyTransportRead(AuthenticatedDirectTextSessions.Connection value) {
    verify(value).touch();
    verify(value).beginCommand();
    verify(value).endCommand();
    verify(value, atLeast(0)).connectContext();
    verifyNoMoreInteractions(value);
  }

  private Fixture fixture() {
    var socket = mock(WebSocketSession.class);
    var sessions = mock(AuthenticatedDirectTextSessions.class);
    var connection = mock(AuthenticatedDirectTextSessions.Connection.class);
    when(connection.touch()).thenReturn(true);
    when(connection.beginCommand()).thenReturn(true);
    when(sessions.require(socket)).thenReturn(connection);
    when(connection.withLogin(any()))
        .thenAnswer(invocation -> {
          BiFunction<InitialGameplayLoginAttemptCoordinates, CanonicalGameplayLoginResult, Object>
              action = invocation.getArgument(0);
          return action.apply(null, null);
        });
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    connection.selectedScope = mock(DirectTextAuthenticatedLobbyScope.class);
    var target = mock(CanonicalPlayableTarget.class);
    when(connection.selectedScope.publicTarget()).thenReturn(target);
    var selections = mock(DirectTextWorldSelectionService.class);
    when(selections.resolve(connection.menu, "demo")).thenReturn(Optional.of(target));
    var lobby = mock(DirectTextAuthenticatedLobbyOwner.class);
    var beans = new StaticListableBeanFactory(Map.of("lobby", lobby, "selections", selections));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    return new Fixture(socket, connection, selections, lobby, receiver);
  }

  private record Fixture(
      WebSocketSession socket,
      AuthenticatedDirectTextSessions.Connection connection,
      DirectTextWorldSelectionService selections,
      DirectTextAuthenticatedLobbyOwner lobby,
      AuthenticatedDirectTextCommandReceiver receiver) {}
}
