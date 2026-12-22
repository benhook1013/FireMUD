package net.firedevops.firemud.gamesession.websocket;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.common.EmailCanonicalization;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.ExpiredWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.UnknownWorldSelectorException;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.InstalledFixtureActorPlacement;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureInitialAccountBarrier;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/** Public receiving path. An unavailable protected owner never falls back to numeric authority. */
@Component
public final class AuthenticatedDirectTextCommandReceiver {
  private static final Logger LOG =
      LoggerFactory.getLogger(AuthenticatedDirectTextCommandReceiver.class);
  private final AuthenticatedDirectTextSessions sessions;
  private final ObjectProvider<InitialGameplayLoginOwner> logins;
  private final ObjectProvider<DirectTextWorldSelectionService> selections;
  private final ObjectProvider<DirectTextAuthenticatedLobbyOwner> lobbies;
  private final ObjectProvider<InstalledFixtureActorPlacement> fixturePlacements;
  private final ObjectProvider<AccountPlayerAdmissionEntitlementClient> fixtureEntitlements;
  private final ObjectProvider<InstalledFixtureInitialAccountBarrier> fixtureInitialAccount;
  private final ObjectProvider<InstalledFixtureOriginalNewCandidate> fixtureOriginalNew;

  public AuthenticatedDirectTextCommandReceiver(
      AuthenticatedDirectTextSessions sessions,
      ObjectProvider<InitialGameplayLoginOwner> logins,
      ObjectProvider<DirectTextWorldSelectionService> selections,
      ObjectProvider<DirectTextAuthenticatedLobbyOwner> lobbies) {
    this(sessions, logins, selections, lobbies, null, null, null, null);
  }

  @Autowired
  public AuthenticatedDirectTextCommandReceiver(
      AuthenticatedDirectTextSessions sessions,
      ObjectProvider<InitialGameplayLoginOwner> logins,
      ObjectProvider<DirectTextWorldSelectionService> selections,
      ObjectProvider<DirectTextAuthenticatedLobbyOwner> lobbies,
      ObjectProvider<InstalledFixtureActorPlacement> fixturePlacements,
      ObjectProvider<AccountPlayerAdmissionEntitlementClient> fixtureEntitlements,
      ObjectProvider<InstalledFixtureInitialAccountBarrier> fixtureInitialAccount,
      ObjectProvider<InstalledFixtureOriginalNewCandidate> fixtureOriginalNew) {
    this.sessions = sessions;
    this.logins = logins;
    this.selections = selections;
    this.lobbies = lobbies;
    this.fixturePlacements = fixturePlacements;
    this.fixtureEntitlements = fixtureEntitlements;
    this.fixtureInitialAccount = fixtureInitialAccount;
    this.fixtureOriginalNew = fixtureOriginalNew;
  }

  public TextCommandInterpretationResult receive(WebSocketSession socket, TextCommand command) {
    try {
      var connection = sessions.require(socket);
      return switch (command.type()) {
        case LOGIN -> {
          var credentials = command.credentialsPayload().orElse(null);
          if (command.args().size() != 2
              || credentials == null
              || credentials.loginName() == null
              || credentials.loginName().isBlank()
              || credentials.password() == null
              || credentials.password().isEmpty())
            yield failure("INVALID_ARGUMENT", "Usage: LOGIN <email> <password>");
          String email;
          try {
            email = EmailCanonicalization.normalize(credentials.loginName());
          } catch (IllegalArgumentException invalidEmail) {
            yield failure("INVALID_ARGUMENT", "Usage: LOGIN <email> <password>");
          }
          var owner = required(logins);
          connection.login(owner, email, credentials.password().toCharArray());
          yield connection.withLogin((original, result) -> success("Logged in as " + email));
        }
        case WORLDS -> {
          connection.menu = required(selections).browse().orElseThrow();
          yield success(String.join("\n", connection.menu.selectors()));
        }
        case REALMS -> {
          var request = command.realmBrowsePayload().orElse(null);
          if (command.args().size() != 1
              || request == null
              || request.worldSelector() == null
              || request.worldSelector().isBlank())
            yield failure("INVALID_ARGUMENT", "Usage: REALMS <world>");
          yield connection.withLogin((original, result) -> {
            if (connection.menu == null)
              return failure("INVALID_ARGUMENT", "Run WORLDS before REALMS <world>");
            connection.joinedFixture = null;
            connection.selectedScope =
                required(lobbies)
                    .realms(original, result, connection, connection.menu, request.worldSelector());
            return success(connection.selectedScope.publicTarget().realmDisplayName());
          });
        }
        case JOIN -> {
          var request = command.joinRequestPayload().orElse(null);
          if (command.args().size() != 1
              || request == null
              || request.worldSelector() == null
              || request.worldSelector().isBlank())
            yield failure("INVALID_ARGUMENT", "Usage: JOIN <world>");
          yield connection.withLogin((original, result) -> {
            if (connection.menu == null || connection.selectedScope == null)
              return failure(
                  "INVALID_ARGUMENT", "Run WORLDS and REALMS <world> before JOIN <world>");
            var selected =
                required(selections)
                    .resolve(connection.menu, request.worldSelector())
                    .orElseThrow();
            if (!selected.equals(connection.selectedScope.publicTarget()))
              return failure(
                  "INVALID_ARGUMENT", "Use REALMS <world> before JOIN of a different world");
            connection.joinedFixture = null;
            var observation = required(lobbies).join(original, result, connection);
            if (observation.status()
                    != DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING
                || observation.currentReply().isEmpty()) throw new IllegalStateException();
            if (fixturePlacements != null) {
              var placement = fixturePlacements.getIfAvailable();
              if (placement != null) {
                var scope = connection.selectedScope;
                connection.joinedFixture =
                    new AuthenticatedDirectTextSessions.JoinedFixture(
                        scope, placement.placeAfterJoin(result, selected));
              }
            }
            return success("Joined public production realm");
          });
        }
        // LOGIN and JOIN are not admission. Until the canonical binding owner is qualified, the
        // retired numeric entitlement route must never be selected by this protected receiver.
        case PLAY -> {
          if (fixtureEntitlements != null) {
            var entitlements = fixtureEntitlements.getIfAvailable();
            if (entitlements != null)
              yield verifyInstalledFixtureEntitlement(connection, command, entitlements);
          }
          yield failure("ADMISSION_UNAVAILABLE", "Canonical gameplay admission unavailable");
        }
        case LOGOUT -> {
          connection.joinedFixture = null;
          yield success("Logged out");
        }
        default -> failure("FEATURE_UNAVAILABLE", "Command unavailable");
      };
    } catch (AuthenticatedDirectTextSessions.LoginRequiredException missingLogin) {
      return failure("LOGIN_REQUIRED", "Use LOGIN <email> <password> before REALMS or JOIN");
    } catch (ExpiredWorldSelectionException expiredSelection) {
      return failure(
          "INVALID_ARGUMENT", "World menu expired. Run WORLDS and choose a listed selector again.");
    } catch (UnknownWorldSelectorException unknownSelector) {
      return failure(
          "INVALID_ARGUMENT",
          "Unknown or ambiguous world selector. Run WORLDS and choose a listed selector.");
    } catch (AuthenticatedDirectTextSessions.LoginRejectedException rejected) {
      return switch (rejected.code()) {
        case AuthenticationErrorCodes.INVALID_CREDENTIALS ->
            failure("INVALID_CREDENTIALS", "Invalid credentials");
        case AuthenticationErrorCodes.ACCOUNT_LOCKED ->
            failure("ACCOUNT_LOCKED", "Account is locked");
        case AuthenticationErrorCodes.RETRY_LATER ->
            failure("RETRY_LATER", "Too many failed attempts; try again later");
        case "IDEMPOTENCY_CONFLICT", "RESPONSE_RECOVERY_EXPIRED" ->
            failure(rejected.code(), "Login rejected");
        default -> failure("UNAVAILABLE", "Authenticated gameplay authority unavailable");
      };
    } catch (RuntimeException unavailable) {
      return failure("UNAVAILABLE", "Authenticated gameplay authority unavailable");
    }
  }

  private TextCommandInterpretationResult verifyInstalledFixtureEntitlement(
      AuthenticatedDirectTextSessions.Connection connection,
      TextCommand command,
      AccountPlayerAdmissionEntitlementClient entitlements) {
    var request = command.playRequestPayload().orElse(null);
    if (command.args().size() != 1
        || request == null
        || request.worldSelector() == null
        || request.worldSelector().isBlank()) {
      return failure("INVALID_ARGUMENT", "Usage: PLAY <world>");
    }
    return connection.withLogin((original, login) -> {
      var joined = connection.joinedFixture;
      if (joined == null
          || joined.scope() != connection.selectedScope
          || connection.menu == null
          || required(selections)
              .resolve(connection.menu, request.worldSelector())
              .filter(joined.scope().publicTarget()::equals)
              .isEmpty()) {
        return failure("INVALID_ARGUMENT", "Run JOIN <world> before PLAY <world>");
      }
      return connection.withCurrent(
          original,
          login,
          transport -> {
            var placements = required(fixturePlacements);
            placements.readCurrentPlacement(joined.placement());
            var evidence =
                entitlements.read(
                    joined.scope(),
                    original,
                    transport,
                    UUID.randomUUID(),
                    login,
                    () ->
                        connection.isCurrent()
                            && connection.joinedFixture == joined
                            && connection.selectedScope == joined.scope());
            var facts = evidence.fields();
            if (!evidence.isRunOwnedFixtureSource()
                || !evidence.membershipSource().gameplayAdmissionAllowed()
                || !Boolean.TRUE.equals(facts.get("gameplayAvailable"))
                || !Boolean.TRUE.equals(facts.get("allowNewGameplayBindings"))) {
              return failure(
                  "ENTITLEMENT_UNAVAILABLE", "Current Account gameplay entitlement unavailable");
            }
            LOG.info(
                "Installed fixture Account entitlement verified snapshot={}",
                facts.get("snapshotIdentity"));
            if (fixtureInitialAccount != null) {
              var initial = fixtureInitialAccount.getIfAvailable();
              if (initial != null) {
                if (!initial.verifyOrInitialize(
                    original, login, joined.scope().publicTarget(), joined.placement())) {
                  return failure("ADMISSION_UNAVAILABLE", "Initial Account barrier unavailable");
                }
                var provisional =
                    fixtureOriginalNew == null ? null : fixtureOriginalNew.getIfAvailable();
                if (provisional != null) {
                  if (!connection.isCurrent()
                      || connection.joinedFixture != joined
                      || connection.selectedScope != joined.scope())
                    throw new IllegalStateException();
                  provisional.install(
                      connection.fixtureAttempt(),
                      login,
                      joined.scope().publicTarget(),
                      joined.placement(),
                      placements.readCurrentPlacement(joined.placement()));
                  return failure(
                      "ADMISSION_UNAVAILABLE",
                      "Canonical admission pending after verified provisional candidate");
                }
                return failure(
                    "ADMISSION_UNAVAILABLE",
                    "Canonical admission pending after verified initial Account barrier");
              }
            }
            return failure(
                "ADMISSION_UNAVAILABLE",
                "Canonical admission pending after verified Account entitlement");
          });
    });
  }

  private static <T> T required(ObjectProvider<T> provider) {
    T value = provider.getIfAvailable();
    if (value == null) throw new IllegalStateException("Protected owner unavailable");
    return value;
  }

  private static TextCommandInterpretationResult success(String message) {
    return new TextCommandInterpretationResult(
        CommandEnqueueResult.success(),
        List.of(PlayerOutput.message(message, "message.gameplay.received")));
  }

  private static TextCommandInterpretationResult failure(String code, String message) {
    return new TextCommandInterpretationResult(
        CommandEnqueueResult.failure(code, message),
        List.of(PlayerOutput.error(code, message, "error.gameplay.unavailable", Map.of())));
  }
}
