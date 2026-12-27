package net.firedevops.firemud.gamesession.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.account.v1.JoinPublicProductionMembershipResponse;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewayContextMetadata;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewaySigningKey;
import net.firedevops.firemud.gamesession.client.DirectTextIssuedConnectScope;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.config.FirstPartyConnectContextProperties;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.FirstPartyConnectContextService;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketSession;

/** A browser socket: what Gateway must present, and what its player may then type. */
class BrowserGameplaySocketTest {
  private static final String GATEWAY = "spiffe://firemud/ns/test/sa/spring-cloud-gateway";
  private static final UUID ACCOUNT = UUID.randomUUID();
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID REALM = UUID.randomUUID();
  private static final UUID NAMESPACE = UUID.randomUUID();
  private static final UUID INSTANCE = UUID.randomUUID();
  private static final UUID TOKEN = UUID.randomUUID();
  private static KeyPair keys;

  @BeforeAll
  static void createGatewayKey() throws Exception {
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    keys = generator.generateKeyPair();
  }

  @Test
  void gatewaysSignedContextIsTheOnlySourceOfThePlayer() throws Exception {
    var ingress = accepted(request(GATEWAY, context(ACCOUNT, 30_000L)));

    assertThat(ingress.loginTransport())
        .isEqualTo(GameplayLoginTransportClass.GAMEPLAY_LOGIN_TRANSPORT_CLASS_FIRST_PARTY_WEB);
    assertThat(ingress.clientAddress()).isEqualTo("203.0.113.7");
    assertThat(ingress.connectContext().orElseThrow().accountId()).isEqualTo(ACCOUNT);
    assertThat(ingress.connectContext().orElseThrow().connectTokenJti())
        .isEqualTo(TOKEN.toString());
    assertThat(ingress.transport().transportSessionId()).matches("[0-9]+");
  }

  @Test
  void refusesOtherPeersBadContextsAndMixedHeaders() throws Exception {
    String valid = context(ACCOUNT, 30_000L);
    refused(request("spiffe://firemud/ns/test/sa/account-service", valid));
    refused(request("spiffe://firemud/ns/other/sa/spring-cloud-gateway", valid));
    refused(request(GATEWAY, null));
    refused(request(GATEWAY, valid + "A"));
    refused(request(GATEWAY, context(ACCOUNT, System.currentTimeMillis() - 2_000L, 1_000L)));

    var twoContexts = request(GATEWAY, valid);
    twoContexts.addHeader("X-Firemud-Connect-Context", valid);
    refused(twoContexts);
    for (String foreign :
        List.of("X-Client-IP", "X-Proxy-Connection-Id", "X-Firemud-Transport-Session-Id")) {
      var mixed = request(GATEWAY, valid);
      mixed.addHeader(foreign, "203.0.113.9");
      refused(mixed);
    }
    var publicListener = request(GATEWAY, valid);
    publicListener.setLocalPort(8080);
    refused(publicListener);
    // A context on another gameplay path never becomes a browser player.
    var telnetPath = request(GATEWAY, valid);
    telnetPath.setRequestURI("/ws/game/tcp");
    refused(telnetPath);
  }

  @Test
  void bareLoginUsesTheConnectTokenAndNeverSendsATypedPassword() throws Exception {
    var player = new Player(ACCOUNT, 30_000L);

    var typed = player.type("LOGIN player@example.test secret");
    assertThat(typed.errorCode()).isEqualTo("INVALID_ARGUMENT");
    verify(player.connection, never()).loginWithConnectToken(any(), any());

    assertThat(player.type("LOGIN").accepted()).isTrue();
    verify(player.connection).loginWithConnectToken(player.logins, player.admissions);
    verify(player.connection, never()).login(any(), any(), any(), any());
  }

  @Test
  void missingLoginGuidanceMatchesTheAuthenticatedTransport() throws Exception {
    var browser = accepted(request(GATEWAY, context(ACCOUNT, 30_000L)));
    var tcpRequest = request(GATEWAY, null);
    tcpRequest.setRequestURI(AuthenticatedDirectTextIngress.TCP_PATH);
    tcpRequest.removeHeader("X-Firemud-Connection-Mode");
    tcpRequest.addHeader("X-Firemud-Connection-Mode", "trusted_tcp_proxy");
    tcpRequest.addHeader("X-Client-IP", "203.0.113.7");
    tcpRequest.addHeader("X-Proxy-Connection-Id", UUID.randomUUID().toString());
    var tcp =
        AuthenticatedDirectTextIngress.authenticate(
            new ServletServerHttpRequest(tcpRequest), 8444, "test", "123");

    assertMissingLoginGuidance(browser, "Use LOGIN before REALMS or JOIN");
    assertMissingLoginGuidance(tcp, "Use LOGIN <email> <password> before REALMS or JOIN");
  }

  private static void assertMissingLoginGuidance(
      AuthenticatedDirectTextIngress ingress, String expected) {
    var socket = mock(WebSocketSession.class);
    var attributes = new HashMap<String, Object>();
    attributes.put(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress);
    when(socket.getAttributes()).thenReturn(attributes);
    when(socket.isOpen()).thenReturn(true);
    var sessions = new AuthenticatedDirectTextSessions();
    sessions.open(socket);
    var receiver = new AuthenticatedDirectTextCommandReceiver(sessions, null, null, null);
    for (var type : List.of(TextCommandType.REALMS, TextCommandType.JOIN)) {
      var command = new TextCommand(type, List.of("world"), type.name() + " world");
      var result = receiver.receive(socket, command).commandResult();
      assertThat(result.accepted()).isFalse();
      assertThat(result.errorCode()).isEqualTo("LOGIN_REQUIRED");
      assertThat(result.errorMessage()).isEqualTo(expected);
    }
  }

  @Test
  void bareLoginRefusesAnExpiredConnectionAndAnotherAccount() throws Exception {
    var late = new Player(ACCOUNT, 1_000L);
    Thread.sleep(1_100L);
    assertThat(late.type("LOGIN").errorCode()).isEqualTo("CONNECT_CONTEXT_INVALID");
    verify(late.connection, never()).loginWithConnectToken(any(), any());

    var other = new Player(UUID.randomUUID(), 30_000L);
    assertThat(other.type("LOGIN").errorCode()).isEqualTo("ACCOUNT_MISMATCH");
    verify(other.connection).logout();
  }

  @Test
  void playJoinsTheTokensOwnRealmWithoutBrowsingFirst() throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);

    // The mocked admission returns nothing to admit; reaching it proves the JOIN was retained.
    player.type("PLAY world");

    assertThat(player.connection.selectedScope).isSameAs(player.scope);
    assertThat(player.connection.joinedOrdinary.scope()).isSameAs(player.scope);
    var selected = player.scope.recordId();
    verify(player.lobbies).join(any(), any(), eq(player.connection), eq(selected));
  }

  @ParameterizedTest
  @ValueSource(strings = {"PLAY world", "JOIN world"})
  void continuesAnExplicitBrowserJoinAfterItsAnswerIsLost(String retry) throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);
    var selected = player.scope.recordId();
    var target = player.scope.publicTarget();
    var menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    player.connection.menu = menu;
    when(player.selections.resolve(menu, "world")).thenReturn(Optional.of(target));
    when(player.selections.resolve(menu, "1")).thenReturn(Optional.of(target));
    var joinId = UUID.randomUUID();
    when(player.lobbies.join(any(), any(), eq(player.connection), eq(selected)))
        .thenThrow(new IllegalStateException("Lost JOIN answer"))
        .thenReturn(
            new DirectTextAuthenticatedLobbyOwner.Observation(
                selected,
                joinId,
                DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING,
                Optional.of(JoinPublicProductionMembershipResponse.getDefaultInstance())));

    assertThat(player.type("REALMS world").accepted()).isTrue();
    assertThat(player.type("JOIN world").errorCode()).isEqualTo("UNAVAILABLE");
    var pending = player.connection.pendingBrowserJoin;
    assertThat(pending).isNotNull();
    for (var command : List.of("WORLDS", "REALMS world", "JOIN 1", "LOGIN")) {
      var refusal = player.type(command);
      assertThat(refusal.errorCode()).isEqualTo("ADMISSION_UNAVAILABLE");
      assertThat(refusal.errorMessage()).contains("original JOIN or PLAY");
      assertThat(player.connection.pendingBrowserJoin).isSameAs(pending);
      assertThat(player.connection.menu).isSameAs(menu);
      assertThat(player.connection.selectedScope).isSameAs(player.scope);
    }
    player.type(retry);
    assertThat(player.connection.pendingBrowserJoin).isNull();
    assertThat(player.connection.joinedOrdinary.scope()).isSameAs(player.scope);
    assertThat(player.connection.joinedOrdinary.joinRequestId()).isEqualTo(joinId);
    verify(player.connection, never()).loginWithConnectToken(any(), any());
    verify(player.selections, never()).browse();
    verify(player.lobbies).realms(any(), any(), eq(player.connection), any(), eq("world"));
    verify(player.lobbies, times(2)).join(any(), any(), eq(player.connection), eq(selected));
  }

  @ParameterizedTest
  @ValueSource(strings = {"JOIN world", "PLAY world"})
  void newerRetainedScopeAfterLostRealmsReadbackRequiresReconnect(String retry) throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);
    var selected = player.scope.recordId();
    var menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    player.connection.menu = menu;
    var target = player.scope.publicTarget();
    when(player.selections.resolve(menu, "world")).thenReturn(Optional.of(target));
    when(player.lobbies.realms(any(), any(), eq(player.connection), any(), eq("world")))
        .thenReturn(player.scope)
        .thenThrow(new IllegalStateException("Lost newer REALMS readback"));
    when(player.lobbies.join(any(), any(), eq(player.connection), eq(selected)))
        .thenThrow(new DirectTextAuthenticatedLobbyOwner.SelectedScopeMismatchException());

    assertThat(player.type("REALMS world").accepted()).isTrue();
    assertThat(player.type("REALMS world").errorCode()).isEqualTo("UNAVAILABLE");
    assertThat(player.connection.selectedScope).isSameAs(player.scope);

    var first = player.type("JOIN world");
    assertThat(first.errorCode()).isEqualTo("CONNECT_SCOPE_MISMATCH");
    assertThat(first.errorMessage()).contains("Reconnect");
    var pending = player.connection.pendingBrowserJoin;
    assertThat(pending).isNotNull();
    var repeated = player.type(retry);
    assertThat(repeated.errorCode()).isEqualTo("CONNECT_SCOPE_MISMATCH");
    assertThat(repeated.errorMessage()).contains("Reconnect");
    assertThat(player.connection.pendingBrowserJoin).isSameAs(pending);
    assertThat(player.connection.menu).isSameAs(menu);
    assertThat(player.connection.selectedScope).isSameAs(player.scope);
    assertThat(player.connection.joinedOrdinary).isNull();
    verify(player.selections, never()).browse();
    verify(player.lobbies, times(2))
        .realms(any(), any(), eq(player.connection), any(), eq("world"));
    verify(player.lobbies, times(2)).join(any(), any(), eq(player.connection), eq(selected));
  }

  @Test
  void pendingBrowserJoinWithAnExpiredMenuDirectsThePlayerToReconnect() throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);
    var selected = player.scope.recordId();
    when(player.lobbies.join(any(), any(), eq(player.connection), eq(selected)))
        .thenThrow(new IllegalStateException("Lost JOIN answer"));
    assertThat(player.type("PLAY world").errorCode()).isEqualTo("UNAVAILABLE");
    var pending = player.connection.pendingBrowserJoin;
    when(player.selections.resolve(pending.menu(), "world"))
        .thenThrow(new DirectTextWorldSelectionService.ExpiredWorldSelectionException());

    for (var command : List.of("JOIN world", "PLAY world")) {
      var refusal = player.type(command);
      assertThat(refusal.accepted()).isFalse();
      assertThat(refusal.errorMessage()).contains("Reconnect").doesNotContain("WORLDS");
      assertThat(player.connection.pendingBrowserJoin).isSameAs(pending);
    }
    verify(player.lobbies).join(any(), any(), eq(player.connection), eq(selected));
  }

  @Test
  void pendingBrowserJoinWithAnExpiredScopeDirectsThePlayerToReconnect() throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);
    var selected = player.scope.recordId();
    when(player.lobbies.join(any(), any(), eq(player.connection), eq(selected)))
        .thenThrow(new IllegalStateException("Lost JOIN answer"));
    assertThat(player.type("PLAY world").errorCode()).isEqualTo("UNAVAILABLE");
    var pending = player.connection.pendingBrowserJoin;
    // The unchanged menu still resolves the exact target, but its issued scope has expired.
    var target = player.scope.publicTarget();
    when(player.selections.resolve(pending.menu(), "world")).thenReturn(Optional.of(target));
    when(player.scope.issued().isLive(any())).thenReturn(false);

    for (var command : List.of("JOIN world", "PLAY world")) {
      var refusal = player.type(command);
      assertThat(refusal.errorCode()).isEqualTo("CONNECT_SCOPE_MISMATCH");
      assertThat(refusal.errorMessage()).contains("Reconnect");
      assertThat(player.connection.pendingBrowserJoin).isSameAs(pending);
      assertThat(player.connection.menu).isSameAs(pending.menu());
      assertThat(player.connection.selectedScope).isSameAs(pending.scope());
      assertThat(player.connection.joinedOrdinary).isNull();
    }
    verify(player.lobbies).join(any(), any(), eq(player.connection), eq(selected));
    verify(player.lobbies).realms(any(), any(), eq(player.connection), any(), eq("world"));
    verify(player.selections).browse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void logoutOrSocketReplacementClearsThePendingJoinButReloginCannot(boolean logout)
      throws Exception {
    var ingress = accepted(request(GATEWAY, context(ACCOUNT, 30_000L)));
    var sessions = new AuthenticatedDirectTextSessions();
    var socket = openBrowser(sessions, ingress);
    var connection = sessions.require(socket);
    connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    connection.selectedScope = mock(DirectTextAuthenticatedLobbyScope.class);
    var pending =
        new AuthenticatedDirectTextSessions.PendingBrowserJoin(
            "world", connection.menu, connection.selectedScope);
    connection.pendingBrowserJoin = pending;
    var owner = mock(InitialGameplayLoginOwner.class);
    assertThatThrownBy(() -> connection.loginWithConnectToken(owner, null))
        .isInstanceOf(AuthenticatedDirectTextSessions.GameplayReloginUnavailableException.class);
    assertThat(connection.pendingBrowserJoin).isSameAs(pending);
    if (logout) {
      var receiver = new AuthenticatedDirectTextCommandReceiver(sessions, null, null, null);
      var command = new TextCommand(TextCommandType.LOGOUT, List.of(), "LOGOUT");
      assertThat(receiver.receive(socket, command).commandResult().accepted()).isTrue();
    } else {
      var next = sessions.require(openBrowser(sessions, ingress));
      assertThat(next.pendingBrowserJoin).isNull();
      assertThat(next.menu).isNull();
      assertThat(next.selectedScope).isNull();
    }
    assertThat(connection.pendingBrowserJoin).isNull();
    assertThat(connection.menu).isNull();
    assertThat(connection.selectedScope).isNull();
    sessions.closeAll();
  }

  @Test
  void repeatedBareLoginPreservesInstalledBrowserLoginAndSelection() throws Exception {
    var ingress = accepted(request(GATEWAY, context(ACCOUNT, 30_000L)));
    var sessions = new AuthenticatedDirectTextSessions();
    var socket = openBrowser(sessions, ingress);
    var connection = sessions.require(socket);
    var owner = mock(InitialGameplayLoginOwner.class);
    var installed = mock(InitialGameplayLoginOwner.Outcome.class);
    var rejected = mock(InitialGameplayLoginOwner.Outcome.class);
    var original =
        new InitialGameplayLoginAttemptCoordinates(UUID.randomUUID(), UUID.randomUUID(), 1);
    var login = mock(CanonicalGameplayLoginResult.class);
    var evidence = mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
    when(login.evidence()).thenReturn(evidence);
    when(evidence.accountId()).thenReturn(ACCOUNT);
    when(installed.status()).thenReturn(InitialGameplayLoginOwner.Status.INSTALLED_NON_ADMITTING);
    when(installed.coordinates()).thenReturn(original);
    when(installed.withOwnedPrivateResult(any()))
        .thenAnswer(invocation -> {
          java.util.function.Function<CanonicalGameplayLoginResult, Object> action =
              invocation.getArgument(0);
          return action.apply(login);
        });
    // Model the Account exchange: the installed token's second use cannot replace the first.
    when(rejected.status()).thenReturn(InitialGameplayLoginOwner.Status.CLEANUP_ACCOUNT_NO_TOKEN);
    when(rejected.failureCode()).thenReturn(Optional.of("AUTH_INVALID_CREDENTIALS"));
    when(owner.receive(any())).thenReturn(installed, rejected);
    var beans = new StaticListableBeanFactory(Map.of("logins", owner));
    var receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            beans.getBeanProvider(InitialGameplayLoginOwner.class),
            beans.getBeanProvider(DirectTextWorldSelectionService.class),
            beans.getBeanProvider(DirectTextAuthenticatedLobbyOwner.class));
    var command = new TextCommand(TextCommandType.LOGIN, List.of(), "LOGIN");
    try {
      assertThat(receiver.receive(socket, command).commandResult().accepted()).isTrue();
      var menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
      var scope = mock(DirectTextAuthenticatedLobbyScope.class);
      connection.menu = menu;
      connection.selectedScope = scope;

      var repeated = receiver.receive(socket, command).commandResult();
      assertThat(repeated.accepted()).isFalse();
      assertThat(repeated.errorCode()).isEqualTo("LOGIN_UNAVAILABLE");
      assertThat(repeated.errorMessage()).isEqualTo("Already logged in on this connection");
      verify(owner, times(1)).receive(any());
      verify(installed, never()).close();
      assertThat(connection.menu).isSameAs(menu);
      assertThat(connection.selectedScope).isSameAs(scope);
      assertThat(
              connection.<Boolean>withLogin((retainedOriginal, retainedLogin) ->
                  original.equals(retainedOriginal) && retainedLogin == login))
          .isTrue();
    } finally {
      sessions.closeAll();
    }
    verify(installed).close();
  }

  private static WebSocketSession openBrowser(
      AuthenticatedDirectTextSessions sessions, AuthenticatedDirectTextIngress ingress) {
    var socket = mock(WebSocketSession.class);
    var attributes = new HashMap<String, Object>();
    attributes.put(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress);
    when(socket.getAttributes()).thenReturn(attributes);
    when(socket.isOpen()).thenReturn(true);
    sessions.open(socket);
    return socket;
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void telnetStillBrowsesExplicitlyAfterAnUnansweredOrReplacedJoin(boolean scopeChanged)
      throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);
    when(player.connection.connectContext()).thenReturn(Optional.empty());
    var selected = player.scope.recordId();
    var target = player.scope.publicTarget();
    var menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    when(menu.selectors()).thenReturn(List.of("world"));
    when(player.selections.browse()).thenReturn(Optional.of(menu));
    player.connection.menu = menu;
    when(player.selections.resolve(menu, "world")).thenReturn(Optional.of(target));
    when(player.lobbies.join(any(), any(), eq(player.connection), eq(selected)))
        .thenThrow(
            scopeChanged
                ? new DirectTextAuthenticatedLobbyOwner.SelectedScopeMismatchException()
                : new IllegalStateException("Lost JOIN answer"));

    assertThat(player.type("REALMS world").accepted()).isTrue();
    assertThat(player.type("JOIN world").errorCode()).isEqualTo("UNAVAILABLE");
    assertThat(player.connection.pendingBrowserJoin).isNull();
    assertThat(player.type("PLAY world").errorMessage()).contains("Run JOIN");
    assertThat(player.type("WORLDS").accepted()).isTrue();
    assertThat(player.type("REALMS world").accepted()).isTrue();
    verify(player.lobbies, times(2))
        .realms(any(), any(), eq(player.connection), any(), eq("world"));
    verify(player.lobbies).join(any(), any(), eq(player.connection), eq(selected));
  }

  @Test
  void retryWithAMissingLocalSelectionCannotStartAnotherJoin() throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(INSTANCE);
    var selected = player.scope.recordId();
    when(player.lobbies.join(any(), any(), eq(player.connection), eq(selected)))
        .thenThrow(new IllegalStateException("Lost JOIN answer"));
    assertThat(player.type("PLAY world").errorCode()).isEqualTo("UNAVAILABLE");

    player.connection.selectedScope = null;
    assertThat(player.type("PLAY world").errorCode()).isEqualTo("CONNECT_SCOPE_MISMATCH");
    verify(player.selections).browse();
    verify(player.lobbies).realms(any(), any(), eq(player.connection), any(), eq("world"));
    verify(player.lobbies).join(any(), any(), eq(player.connection), eq(selected));
  }

  @Test
  void anotherOrRelaunchedRealmIsAScopeMismatch() throws Exception {
    var player = new Player(ACCOUNT, 30_000L);
    player.realmIs(UUID.randomUUID());

    assertThat(player.type("PLAY world").errorCode()).isEqualTo("CONNECT_SCOPE_MISMATCH");
    assertThat(player.connection.selectedScope).isNull();
    verify(player.lobbies, never()).join(any(), any(), any(), any());

    player.connection.menu = mock(DirectTextWorldSelectionService.SelectionSnapshot.class);
    assertThat(player.type("REALMS world").errorCode()).isEqualTo("CONNECT_SCOPE_MISMATCH");
    assertThat(player.connection.selectedScope).isNull();
  }

  private static final class Player {
    private final WebSocketSession socket = mock(WebSocketSession.class);
    private final AuthenticatedDirectTextSessions.Connection connection =
        mock(AuthenticatedDirectTextSessions.Connection.class);
    private final InitialGameplayLoginOwner logins = mock(InitialGameplayLoginOwner.class);
    private final OrdinaryGameplayAdmissionOwner admissions =
        mock(OrdinaryGameplayAdmissionOwner.class);
    private final DirectTextWorldSelectionService selections =
        mock(DirectTextWorldSelectionService.class);
    private final DirectTextAuthenticatedLobbyOwner lobbies =
        mock(DirectTextAuthenticatedLobbyOwner.class);
    private final DirectTextAuthenticatedLobbyScope scope =
        mock(DirectTextAuthenticatedLobbyScope.class);
    private final AuthenticatedDirectTextCommandReceiver receiver;

    private Player(UUID tokenAccount, long lifetimeMillis) throws Exception {
      var ingress = accepted(request(GATEWAY, context(tokenAccount, lifetimeMillis)));
      var login = mock(CanonicalGameplayLoginResult.class);
      var evidence = mock(CanonicalGameplayLoginResult.NonSecretEvidence.class);
      when(login.evidence()).thenReturn(evidence);
      when(evidence.accountId()).thenReturn(ACCOUNT);
      var sessions = mock(AuthenticatedDirectTextSessions.class);
      when(sessions.require(socket)).thenReturn(connection);
      when(connection.connectContext()).thenReturn(ingress.connectContext());
      when(connection.isOrdinaryTransport()).thenReturn(true);
      when(connection.beginCommand()).thenReturn(true);
      when(connection.withLogin(any()))
          .thenAnswer(invocation -> {
            BiFunction<InitialGameplayLoginAttemptCoordinates, CanonicalGameplayLoginResult, Object>
                action = invocation.getArgument(0);
            return action.apply(null, login);
          });
      var beans =
          new StaticListableBeanFactory(
              Map.of(
                  "logins", logins,
                  "admissions", admissions,
                  "selections", selections,
                  "lobbies", lobbies));
      receiver =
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
              beans.getBeanProvider(OrdinaryGameplayAdmissionOwner.class));
    }

    /** The current realm, as the owners read it, runs this instance. */
    private void realmIs(UUID instance) {
      var target = mock(CanonicalPlayableTarget.class);
      when(target.canonicalTenantId()).thenReturn(TENANT);
      when(target.realmId()).thenReturn(REALM);
      when(target.realmDisplayName()).thenReturn("Production");
      when(target.worldSlug()).thenReturn("world");
      when(target.realmSlug()).thenReturn("production");
      when(target.playableStateNamespaceId()).thenReturn(NAMESPACE);
      when(target.playableStateScope()).thenReturn("SHARED");
      when(target.canonicalGameInstanceId()).thenReturn(instance);
      when(target.catalogRevision()).thenReturn(2L);
      when(target.pointerVersion()).thenReturn(3L);
      var record = UUID.randomUUID();
      var issuedScope = mock(DirectTextIssuedConnectScope.class);
      when(issuedScope.isLive(any())).thenReturn(true);
      when(scope.issued()).thenReturn(issuedScope);
      when(scope.publicTarget()).thenReturn(target);
      when(scope.recordId()).thenReturn(record);
      when(selections.browse())
          .thenReturn(Optional.of(mock(DirectTextWorldSelectionService.SelectionSnapshot.class)));
      when(connection.permits(any())).thenCallRealMethod();
      when(lobbies.realms(any(), any(), eq(connection), any(), eq("world")))
          .thenAnswer(invocation -> {
            // As the owner does, before anything is issued or retained.
            if (!connection.permits(target)) {
              throw new DirectTextAuthenticatedLobbyOwner.TargetNotPermittedException();
            }
            return scope;
          });
      when(lobbies.join(any(), any(), eq(connection), eq(record)))
          .thenReturn(
              new DirectTextAuthenticatedLobbyOwner.Observation(
                  record,
                  UUID.randomUUID(),
                  DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING,
                  Optional.of(JoinPublicProductionMembershipResponse.getDefaultInstance())));
    }

    private CommandEnqueueResult type(String line) {
      var words = List.of(line.split(" "));
      var command =
          new TextCommand(
              TextCommandType.valueOf(words.getFirst()), words.subList(1, words.size()), line);
      return receiver.receive(socket, command).commandResult();
    }
  }

  private static AuthenticatedDirectTextIngress accepted(MockHttpServletRequest request) {
    var attributes = new HashMap<String, Object>();
    var response = new MockHttpServletResponse();
    assertThat(handshake(request, attributes, response)).isTrue();
    // Without a connection mode the output projector answers in the same plain text as Telnet.
    assertThat(attributes)
        .doesNotContainKey(GameSessionWebSocketHandshakeInterceptor.CONNECTION_MODE_ATTR);
    return (AuthenticatedDirectTextIngress)
        attributes.get(AuthenticatedDirectTextIngress.ATTRIBUTE);
  }

  private static void refused(MockHttpServletRequest request) {
    var attributes = new HashMap<String, Object>();
    var response = new MockHttpServletResponse();
    assertThat(handshake(request, attributes, response)).isFalse();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(attributes).doesNotContainKey(AuthenticatedDirectTextIngress.ATTRIBUTE);
  }

  private static boolean handshake(
      MockHttpServletRequest request,
      Map<String, Object> attributes,
      MockHttpServletResponse response) {
    var interceptor = new GameSessionWebSocketHandshakeInterceptor(true, 8444, "test");
    var contexts =
        new FirstPartyConnectContextService(
            new FirstPartyConnectContextProperties(),
            keyId -> "gateway-key".equals(keyId) ? (RSAPublicKey) keys.getPublic() : null,
            CanonicalPlayerRouteReadService.unavailable(),
            java.time.Clock.systemUTC(),
            new SimpleMeterRegistry());
    interceptor.firstPartyConnectContexts(
        new StaticListableBeanFactory(Map.of("contexts", contexts))
            .getBeanProvider(FirstPartyConnectContextService.class));
    return interceptor.beforeHandshake(
        new ServletServerHttpRequest(request),
        new ServletServerHttpResponse(response),
        null,
        attributes);
  }

  private static MockHttpServletRequest request(String peer, String context) throws Exception {
    var request = new MockHttpServletRequest("GET", AuthenticatedDirectTextIngress.WEB_PATH);
    request.setSecure(true);
    request.setLocalPort(8444);
    var certificate = mock(X509Certificate.class);
    when(certificate.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.2"));
    when(certificate.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, peer)));
    request.setAttribute(
        "jakarta.servlet.request.X509Certificate", new X509Certificate[] {certificate});
    request.addHeader("X-Firemud-Connection-Mode", "first_party_web");
    if (context != null) request.addHeader("X-Firemud-Connect-Context", context);
    return request;
  }

  private static String context(UUID account, long lifetimeMillis) {
    return context(account, System.currentTimeMillis(), lifetimeMillis);
  }

  private static String context(UUID account, long now, long lifetimeMillis) {
    // The context may end before its token, never after it.
    long expiresAt = now + lifetimeMillis;
    String tenant = TENANT.toString();
    var source =
        new GameplayConnectSource(
            account,
            TENANT,
            REALM,
            "world",
            "production",
            NAMESPACE,
            "SHARED",
            INSTANCE,
            "3",
            "2",
            "scope",
            "request-1",
            new AuthorityTuple(
                "1", "1", Map.of(tenant, "1"), Map.of(tenant, "1"), List.of(), null, Map.of()),
            Map.of(tenant, "1"),
            TOKEN.toString(),
            "1",
            null,
            null,
            now / 1_000L + 31L);
    return GatewayFirstPartyConnectContextEnvelope.sign(
        source,
        new GatewayContextMetadata("203.0.113.7", "gateway-request", now, now, expiresAt),
        new GatewaySigningKey("gateway-key", keys.getPrivate()));
  }
}
