package net.firedevops.firemud.gamesession.websocket;

import io.grpc.Deadline;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.common.EmailCanonicalization;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.InstalledFixtureLookClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.ExpiredWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.StaleWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.UnknownWorldSelectorException;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureInitialAccountBarrier;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.InstalledFixtureActorPlacement;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
  private final ObjectProvider<InstalledFixtureFinalAdmission> fixtureFinalAdmission;
  private final ObjectProvider<InstalledFixtureLookClient> fixtureLook;

  public AuthenticatedDirectTextCommandReceiver(
      AuthenticatedDirectTextSessions sessions,
      ObjectProvider<InitialGameplayLoginOwner> logins,
      ObjectProvider<DirectTextWorldSelectionService> selections,
      ObjectProvider<DirectTextAuthenticatedLobbyOwner> lobbies) {
    this(sessions, logins, selections, lobbies, null, null, null, null);
  }

  public AuthenticatedDirectTextCommandReceiver(
      AuthenticatedDirectTextSessions sessions,
      ObjectProvider<InitialGameplayLoginOwner> logins,
      ObjectProvider<DirectTextWorldSelectionService> selections,
      ObjectProvider<DirectTextAuthenticatedLobbyOwner> lobbies,
      ObjectProvider<InstalledFixtureActorPlacement> fixturePlacements,
      ObjectProvider<AccountPlayerAdmissionEntitlementClient> fixtureEntitlements,
      ObjectProvider<InstalledFixtureInitialAccountBarrier> fixtureInitialAccount,
      ObjectProvider<InstalledFixtureOriginalNewCandidate> fixtureOriginalNew) {
    this(
        sessions,
        logins,
        selections,
        lobbies,
        fixturePlacements,
        fixtureEntitlements,
        fixtureInitialAccount,
        fixtureOriginalNew,
        null,
        null);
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
      ObjectProvider<InstalledFixtureOriginalNewCandidate> fixtureOriginalNew,
      ObjectProvider<InstalledFixtureFinalAdmission> fixtureFinalAdmission,
      ObjectProvider<InstalledFixtureLookClient> fixtureLook) {
    this.sessions = sessions;
    this.logins = logins;
    this.selections = selections;
    this.lobbies = lobbies;
    this.fixturePlacements = fixturePlacements;
    this.fixtureEntitlements = fixtureEntitlements;
    this.fixtureInitialAccount = fixtureInitialAccount;
    this.fixtureOriginalNew = fixtureOriginalNew;
    this.fixtureFinalAdmission = fixtureFinalAdmission;
    this.fixtureLook = fixtureLook;
  }

  public TextCommandInterpretationResult receive(WebSocketSession socket, TextCommand command) {
    final AuthenticatedDirectTextSessions.Connection connection;
    try {
      connection = sessions.require(socket);
    } catch (RuntimeException unavailable) {
      return failure("UNAVAILABLE", "Authenticated gameplay authority unavailable");
    }
    // This monitor serializes commands, not the connection lifecycle. External close and
    // generation replacement can still invalidate and drain the borrowed login.
    synchronized (connection) {
      return receiveCurrent(socket, command, connection);
    }
  }

  private TextCommandInterpretationResult receiveCurrent(
      WebSocketSession socket,
      TextCommand command,
      AuthenticatedDirectTextSessions.Connection connection) {
    boolean fixturePlay = false;
    try {
      if (sessions.require(socket) != connection) throw new IllegalStateException();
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
            if (connection.hasFixtureAttempt()) {
              return originalFixturePlayRequired();
            }
            var replacement =
                required(lobbies)
                    .realms(original, result, connection, connection.menu, request.worldSelector());
            connection.joinedFixture = null;
            connection.admittedFixture = null;
            connection.selectedScope = replacement;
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
            if (connection.hasFixtureAttempt()) {
              return originalFixturePlayRequired();
            }
            var selected =
                required(selections)
                    .resolve(connection.menu, request.worldSelector())
                    .orElseThrow();
            if (!selected.equals(connection.selectedScope.publicTarget()))
              return failure(
                  "INVALID_ARGUMENT", "Use REALMS <world> before JOIN of a different world");
            connection.joinedFixture = null;
            connection.admittedFixture = null;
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
            if (entitlements != null) {
              fixturePlay = true;
              yield verifyInstalledFixtureEntitlement(connection, command, entitlements);
            }
          }
          yield failure("ADMISSION_UNAVAILABLE", "Canonical gameplay admission unavailable");
        }
        case LOOK -> lookInstalledFixture(connection, command);
        case LOGOUT -> {
          connection.logout();
          yield success("Logged out");
        }
        default -> failure("FEATURE_UNAVAILABLE", "Command unavailable");
      };
    } catch (AuthenticatedDirectTextSessions.FixtureAdmissionRecoveryRequiredException pending) {
      return failure("ADMISSION_RECOVERY_REQUIRED", pending.getMessage());
    } catch (AuthenticatedDirectTextSessions.GameplayReloginUnavailableException unavailable) {
      return failure(
          "LOGIN_UNAVAILABLE",
          "Canonical gameplay reauthentication requires its actual termination owner");
    } catch (AuthenticatedDirectTextSessions.GameplayLogoutUnavailableException unavailable) {
      return failure("LOGOUT_UNAVAILABLE", "Canonical gameplay logout requires its actual owner");
    } catch (AuthenticatedDirectTextSessions.LoginRequiredException missingLogin) {
      return failure("LOGIN_REQUIRED", "Use LOGIN <email> <password> before REALMS or JOIN");
    } catch (ExpiredWorldSelectionException expiredSelection) {
      return failure(
          "INVALID_ARGUMENT", "World menu expired. Run WORLDS and choose a listed selector again.");
    } catch (StaleWorldSelectionException staleSelection) {
      return failure("SELECTION_STALE", "World selection is stale. Run WORLDS, then REALMS.");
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
      boolean fixtureWebSocket =
          socket.getAttributes().get(AuthenticatedDirectTextIngress.ATTRIBUTE)
                  instanceof AuthenticatedDirectTextIngress ingress
              && ingress.loginTransport()
                  == GameplayLoginTransportClass
                      .GAMEPLAY_LOGIN_TRANSPORT_CLASS_RUN_OWNED_FIXTURE_WEBSOCKET;
      if (fixturePlay || fixtureWebSocket) {
        String origin =
            Arrays.stream(unavailable.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith("net.firedevops.firemud."))
                .findFirst()
                .map(frame ->
                    frame.getClassName()
                        + "."
                        + frame.getMethodName()
                        + ":"
                        + frame.getLineNumber())
                .orElse("unavailable");
        String sqlState =
            Stream.<Throwable>iterate(unavailable, Objects::nonNull, Throwable::getCause)
                .limit(8)
                .filter(org.jooq.exception.DataAccessException.class::isInstance)
                .map(org.jooq.exception.DataAccessException.class::cast)
                .map(org.jooq.exception.DataAccessException::sqlState)
                .filter(state -> state != null && state.matches("[0-9A-Z]{5}"))
                .findFirst()
                .orElse("unavailable");
        LOG.warn(
            "Installed fixture command unavailable command={} type={} origin={} sqlState={}",
            command.type(),
            unavailable.getClass().getSimpleName(),
            origin,
            sqlState);
      }
      return failure("UNAVAILABLE", "Authenticated gameplay authority unavailable");
    }
  }

  private static TextCommandInterpretationResult originalFixturePlayRequired() {
    return failure(
        "ADMISSION_UNAVAILABLE",
        "Retry the original fixture PLAY. Change worlds only after owner recovery.");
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
            var provisional =
                fixtureOriginalNew == null ? null : fixtureOriginalNew.getIfAvailable();
            var finish =
                fixtureFinalAdmission == null ? null : fixtureFinalAdmission.getIfAvailable();
            BooleanSupplier current =
                () ->
                    connection.isCurrent()
                        && connection.joinedFixture == joined
                        && connection.selectedScope == joined.scope();
            var admitted = connection.admittedFixture;
            if (admitted != null && finish != null) {
              if (!admitted.placement().equals(joined.placement())) {
                throw new IllegalStateException(
                    "The current JOIN differs from the installed admission");
              }
              finish.requireAdmitted(admitted, current);
              return success("Now playing " + joined.scope().publicTarget().realmDisplayName());
            }
            // The command monitor and borrowed LOGIN pin this fresh attempt until the
            // exact entitlement response has been classified.
            boolean freshAttempt = provisional != null && !connection.hasFixtureAttempt();
            var attempt = provisional == null ? null : connection.fixtureAttempt(joined);
            var evidence =
                entitlements.read(
                    joined.scope(),
                    original,
                    transport,
                    attempt == null ? UUID.randomUUID() : attempt.requestId(),
                    login,
                    current);
            var facts = evidence.fields();
            boolean fixtureSource = evidence.isRunOwnedFixtureSource();
            boolean membershipAllowed = evidence.membershipSource().gameplayAdmissionAllowed();
            if (!fixtureSource
                || !membershipAllowed
                || !Boolean.TRUE.equals(facts.get("gameplayAvailable"))
                || !Boolean.TRUE.equals(facts.get("allowNewGameplayBindings"))) {
              // The evaluation retains Account evidence, but no initializer, provisional
              // candidate or admission lease has been dispatched for a fresh denied PLAY.
              // A retained attempt, wrong source or unavailable read proves no such absence.
              if (freshAttempt
                  && fixtureSource
                  && (!membershipAllowed
                      || Boolean.FALSE.equals(facts.get("gameplayAvailable"))
                      || Boolean.FALSE.equals(facts.get("allowNewGameplayBindings")))) {
                connection.releaseFreshDeniedFixtureAttempt(joined, attempt);
              }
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
                if (provisional != null) {
                  if (!current.getAsBoolean()) throw new IllegalStateException();
                  Supplier<CanonicalGameplayAdmissionDecision> candidate =
                      () ->
                          provisional.install(
                              attempt,
                              login,
                              joined.scope().publicTarget(),
                              joined.placement(),
                              placements.readCurrentPlacement(joined.placement()));
                  if (finish != null) {
                    var completed =
                        finish.admitWithinCheckedScope(
                            current,
                            () ->
                                initial.warmCurrentForPlay(
                                    original, login, joined.scope().publicTarget()),
                            () ->
                                finish.complete(
                                    attempt,
                                    candidate.get(),
                                    login,
                                    joined.placement(),
                                    current,
                                    () ->
                                        entitlements.read(
                                            joined.scope(),
                                            original,
                                            transport,
                                            attempt.requestId(),
                                            login,
                                            current)));
                    if (!current.getAsBoolean()) throw new IllegalStateException();
                    connection.admittedFixture = completed;
                    return success(
                        "Now playing " + joined.scope().publicTarget().realmDisplayName());
                  }
                  candidate.get();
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

  private TextCommandInterpretationResult lookInstalledFixture(
      AuthenticatedDirectTextSessions.Connection connection, TextCommand command) {
    var look = fixtureLook == null ? null : fixtureLook.getIfAvailable();
    var admission = fixtureFinalAdmission == null ? null : fixtureFinalAdmission.getIfAvailable();
    if (look == null || admission == null) {
      return failure("FEATURE_UNAVAILABLE", "Command unavailable");
    }
    if (!command.args().isEmpty()) return failure("INVALID_ARGUMENT", "Usage: LOOK");
    return connection.withLogin((original, login) -> {
      var joined = connection.joinedFixture;
      var admitted = connection.admittedFixture;
      if (joined == null || admitted == null || !joined.placement().equals(admitted.placement())) {
        return failure("ADMISSION_UNAVAILABLE", "Complete PLAY before LOOK");
      }
      BooleanSupplier current =
          () ->
              connection.isCurrent()
                  && connection.joinedFixture == joined
                  && connection.selectedScope == joined.scope()
                  && connection.admittedFixture == admitted;
      admission.requireAdmitted(admitted, current);
      var currentPlacement = required(fixturePlacements).readCurrentPlacement(admitted.placement());
      var output =
          look.look(
              currentPlacement.lifecycleAssignment().request(),
              admitted.placement(),
              "R-" + currentPlacement.observation().getObservedRuntimeRoomKey(),
              "",
              Deadline.after(5, TimeUnit.SECONDS));
      admission.requireAdmitted(admitted, current);
      return new TextCommandInterpretationResult(CommandEnqueueResult.success(), List.of(output));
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
