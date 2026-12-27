package net.firedevops.firemud.gamesession.websocket;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.ContextClaims;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.ObservedDirectTextTransport;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyCustody;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.socket.WebSocketSession;

/** Runs PLAY through the receiver and lobby with a controlled connection and admission. */
public final class BrowserPlayFixture {
  private final WebSocketSession socket = mock(WebSocketSession.class);
  private final AuthenticatedDirectTextCommandReceiver receiver;

  public BrowserPlayFixture(
      InitialGameplayLoginAttemptCoordinates original,
      CanonicalGameplayLoginResult login,
      DirectTextAuthenticatedLobbyCustody custody,
      DirectTextWorldSelectionService selection,
      DirectTextAuthenticatedLobbyOwner lobby) {
    var sessions = mock(AuthenticatedDirectTextSessions.class);
    var connection = mock(AuthenticatedDirectTextSessions.Connection.class);
    when(sessions.require(socket)).thenReturn(connection);
    when(connection.isOrdinaryTransport()).thenReturn(true);
    var context = mock(ContextClaims.class);
    when(connection.connectContext()).thenReturn(Optional.of(context));
    when(connection.isCurrent()).thenReturn(true);
    when(connection.touch()).thenReturn(true);
    when(connection.beginCommand()).thenReturn(true);
    when(connection.permits(any())).thenReturn(true);
    when(connection.withLogin(any()))
        .thenAnswer(call -> {
          BiFunction<InitialGameplayLoginAttemptCoordinates, CanonicalGameplayLoginResult, Object>
              action = call.getArgument(0);
          return action.apply(original, login);
        });
    when(connection.withCurrent(any(), any(), any()))
        .thenAnswer(call -> {
          Function<ObservedDirectTextTransport, Object> action = call.getArgument(2);
          return custody.withCurrent(call.getArgument(0), call.getArgument(1), action);
        });
    var admission = mock(OrdinaryGameplayAdmissionOwner.class);
    var attempt = mock(OrdinaryGameplayAdmissionOwner.Attempt.class);
    var admitted = mock(OrdinaryGameplayAdmissionOwner.Admitted.class);
    when(admission.begin(any())).thenReturn(attempt);
    when(admission.admit(any(), any(), any(), any())).thenReturn(admitted);
    var beans =
        new StaticListableBeanFactory(
            Map.of("selection", selection, "lobby", lobby, "admission", admission));
    receiver =
        new AuthenticatedDirectTextCommandReceiver(
            sessions,
            null,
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
  }

  public CommandEnqueueResult worlds() {
    return receiver
        .receive(socket, new TextCommand(TextCommandType.WORLDS, List.of(), "WORLDS"))
        .commandResult();
  }

  public CommandEnqueueResult realms(String selector) {
    var command = new TextCommand(TextCommandType.REALMS, List.of(selector), "REALMS " + selector);
    return receiver.receive(socket, command).commandResult();
  }

  public CommandEnqueueResult play(String selector) {
    var command = new TextCommand(TextCommandType.PLAY, List.of(selector), "PLAY " + selector);
    return receiver.receive(socket, command).commandResult();
  }
}
