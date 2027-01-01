package net.firedevops.firemud.gamesession.websocket;

import io.grpc.Deadline;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.common.EmailCanonicalization;
import net.firedevops.firemud.common.authoring.WorldContent.Topic;
import net.firedevops.firemud.common.logging.FailureCauses;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.InstalledFixtureLookClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextHelp;
import net.firedevops.firemud.gamesession.command.text.DirectTextHelp.Place;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.ExpiredWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.StaleWorldSelectionException;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService.UnknownWorldSelectorException;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryConflictException;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureInitialAccountBarrier;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayHelpTopics;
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
  private final ObjectProvider<OrdinaryGameplayAdmissionOwner> ordinaryAdmissions;
  private final ObjectProvider<OrdinaryGameplayHelpTopics> helpTopics;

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
    this(
        sessions,
        logins,
        selections,
        lobbies,
        fixturePlacements,
        fixtureEntitlements,
        fixtureInitialAccount,
        fixtureOriginalNew,
        fixtureFinalAdmission,
        fixtureLook,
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
      ObjectProvider<InstalledFixtureLookClient> fixtureLook,
      ObjectProvider<OrdinaryGameplayAdmissionOwner> ordinaryAdmissions,
      ObjectProvider<OrdinaryGameplayHelpTopics> helpTopics) {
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
    this.ordinaryAdmissions = ordinaryAdmissions;
    this.helpTopics = helpTopics;
  }

  public TextCommandInterpretationResult receive(WebSocketSession socket, TextCommand command) {
    return receive(socket, command, () -> false).orElseThrow();
  }

  /** Count the command once. A region that takes it will deliver its own answer. */
  Optional<TextCommandInterpretationResult> receive(
      WebSocketSession socket, TextCommand command, BooleanSupplier receiveRegional) {
    final AuthenticatedDirectTextSessions.Connection connection;
    try {
      connection = sessions.require(socket);
    } catch (RuntimeException unavailable) {
      return Optional.of(failure("UNAVAILABLE", "Authenticated gameplay authority unavailable"));
    }
    if (!connection.touch()) {
      return Optional.of(failure("RATE_LIMIT", "Too many commands at once; wait a moment"));
    }
    if (receiveRegional.getAsBoolean()) return Optional.empty();
    return Optional.of(receiveLocal(socket, command, connection));
  }

  private TextCommandInterpretationResult receiveLocal(
      WebSocketSession socket,
      TextCommand command,
      AuthenticatedDirectTextSessions.Connection connection) {
    final OrdinaryGameplayAdmissionOwner ordinary;
    try {
      ordinary = ordinaryOwner();
    } catch (RuntimeException unavailable) {
      return failure("UNAVAILABLE", "Authenticated gameplay authority unavailable");
    }
    boolean serialize =
        ordinary != null || connection.joinedOrdinary != null || connection.ordinaryAttempt != null;
    if (serialize) {
      // Ordinary admission already uses its exact per-connection fail-fast command lease.
      return receiveCurrent(socket, command, connection, ordinary, true);
    }
    // Fixture and non-admitting routes keep their monitor serialization. All local
    // commands also take the command lease used by the idle sweep.
    // External close and generation replacement can still invalidate and drain borrowed LOGIN.
    synchronized (connection) {
      return receiveCurrent(socket, command, connection, ordinary, false);
    }
  }

  private TextCommandInterpretationResult receiveCurrent(
      WebSocketSession socket,
      TextCommand command,
      AuthenticatedDirectTextSessions.Connection connection,
      OrdinaryGameplayAdmissionOwner ordinary,
      boolean serialize) {
    boolean fixturePlay = false;
    try {
      if (sessions.require(socket) != connection) throw new IllegalStateException();
      if (ordinary != null && !connection.isOrdinaryTransport()) {
        return failure("ADMISSION_UNAVAILABLE", "Canonical gameplay admission unavailable");
      }
      if (!connection.beginCommand()) {
        return failure("UNAVAILABLE", "Another gameplay command is still running");
      }
      try {
        if (ordinary != null) connection.cancelExpiredUnstartedOrdinary(ordinary);
        return switch (command.type()) {
          case LOGIN -> {
            if (connection.pendingBrowserJoin != null) yield originalBrowserJoinRequired();
            if (connection.connectContext().isPresent()) {
              yield loginWithConnectToken(connection, command, ordinary);
            }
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
            connection.login(owner, ordinary, email, credentials.password().toCharArray());
            yield connection.withLogin((original, result) -> success("Logged in as " + email));
          }
          case WORLDS -> {
            if (connection.pendingBrowserJoin != null) yield originalBrowserJoinRequired();
            if (serialize) connection.requireNoOrdinaryAttempt();
            connection.menu = required(selections).browse().orElseThrow();
            yield success(String.join("\n", connection.menu.selectors()));
          }
          case REALMS -> {
            if (connection.pendingBrowserJoin != null) yield originalBrowserJoinRequired();
            var request = command.realmBrowsePayload().orElse(null);
            if (command.args().size() != 1
                || request == null
                || request.worldSelector() == null
                || request.worldSelector().isBlank())
              yield failure("INVALID_ARGUMENT", "Usage: REALMS <world>");
            yield connection.withLogin((original, result) -> {
              if (connection.menu == null)
                return failure("INVALID_ARGUMENT", "Run WORLDS before REALMS <world>");
              if (serialize) connection.requireNoOrdinaryAttempt();
              if (connection.hasFixtureAttempt()) {
                return originalFixturePlayRequired();
              }
              var replacement =
                  required(lobbies)
                      .realms(
                          original, result, connection, connection.menu, request.worldSelector());
              connection.joinedFixture = null;
              connection.admittedFixture = null;
              connection.joinedOrdinary = null;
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
              var pending = connection.pendingBrowserJoin;
              if (pending != null) {
                if (ordinary == null || !pending.selector().equals(request.worldSelector()))
                  return originalBrowserJoinRequired();
                if (!stillSelected(connection, pending)) return reconnectForBrowserJoin();
                if (serialize) connection.requireNoOrdinaryAttempt();
                joinSelected(connection, ordinary, original, result, pending.selector());
                return success("Joined public production realm");
              }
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
              if (serialize) connection.requireNoOrdinaryAttempt();
              joinSelected(connection, ordinary, original, result, request.worldSelector());
              if (ordinary == null && fixturePlacements != null) {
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
            if (ordinary != null) {
              yield playOrdinary(connection, command, ordinary);
            }
            if (connection.joinedOrdinary != null || connection.ordinaryAttempt != null) {
              yield failure("ADMISSION_UNAVAILABLE", "Canonical gameplay admission unavailable");
            }
            if (fixtureEntitlements != null) {
              var entitlements = fixtureEntitlements.getIfAvailable();
              if (entitlements != null) {
                fixturePlay = true;
                yield verifyInstalledFixtureEntitlement(connection, command, entitlements);
              }
            }
            yield failure("ADMISSION_UNAVAILABLE", "Canonical gameplay admission unavailable");
          }
          case LOOK, MOVE -> {
            // An admitted regional command was already routed to the original socket.
            if (ordinary == null && connection.joinedOrdinary == null) {
              yield command.type() == TextCommandType.LOOK
                  ? lookInstalledFixture(connection, command)
                  : failure("FEATURE_UNAVAILABLE", "Command unavailable");
            }
            if (command.type() == TextCommandType.LOOK && !command.args().isEmpty())
              yield failure("INVALID_ARGUMENT", "Usage: LOOK");
            if (command.type() == TextCommandType.MOVE
                && (command.args().size() != 1 || command.directionalPayload().isEmpty()))
              yield failure("INVALID_ARGUMENT", "Usage: MOVE <direction>");
            if (connection.admittedOrdinary == null)
              yield failure(
                  "ADMISSION_UNAVAILABLE", "Complete PLAY before " + command.type().name());
            yield failure("FEATURE_UNAVAILABLE", "Canonical gameplay command owner unavailable");
          }
          case HELP -> help(connection, command, ordinary);
          case LOGOUT -> {
            var teardown = AdmittedGameplayTeardown.Outcome.NOT_ADMITTED;
            if (connection.ordinaryAttempt != null || connection.admittedOrdinary != null) {
              teardown = connection.endOrdinaryAdmission();
              if (teardown == AdmittedGameplayTeardown.Outcome.NOT_ADMITTED) {
                yield failure(
                    "ADMISSION_UNAVAILABLE", "Canonical gameplay logout requires its actual owner");
              }
            }
            connection.logout();
            yield success(
                teardown == AdmittedGameplayTeardown.Outcome.CLOSING
                    ? "Logged out of this connection. Character cleanup is pending; PLAY may be unavailable until it completes."
                    : "Logged out of this connection");
          }
          default -> failure("FEATURE_UNAVAILABLE", "Command unavailable");
        };
      } finally {
        connection.endCommand();
      }
    } catch (OrdinaryGameplayAdmissionOwner.RegionStartingException starting) {
      return failure("UNAVAILABLE", "The region is still starting. Try PLAY again shortly.");
    } catch (CanonicalGameplayBindingInventoryConflictException.CharacterInPlay playing) {
      return failure(
          "ADMISSION_UNAVAILABLE",
          "This character is already in play on another connection. If that connection was lost,"
              + " wait two minutes and try PLAY again.");
    } catch (OrdinaryGameplayAdmissionOwner.DurableCapacityDeniedException denied) {
      LOG.warn(
          "Gameplay admission unresolved command={} causes={}",
          command.type(),
          FailureCauses.of(denied));
      return failure(
          "ADMISSION_UNAVAILABLE",
          "Account denied the original gameplay admission; its owner must resolve retained work");
    } catch (OrdinaryGameplayAdmissionOwner.RecoveryRequiredException pending) {
      LOG.warn(
          "Gameplay admission unresolved command={} causes={}",
          command.type(),
          FailureCauses.of(pending));
      return failure(
          "ADMISSION_RECOVERY_REQUIRED",
          "Original gameplay admission is unresolved; its owner must recover it");
    } catch (AuthenticatedDirectTextSessions.FixtureAdmissionRecoveryRequiredException pending) {
      return failure("ADMISSION_RECOVERY_REQUIRED", pending.getMessage());
    } catch (AuthenticatedDirectTextSessions.GameplayReloginUnavailableException unavailable) {
      return failure("LOGIN_UNAVAILABLE", unavailable.getMessage());
    } catch (AuthenticatedDirectTextSessions.GameplayLogoutUnavailableException unavailable) {
      return failure("LOGOUT_UNAVAILABLE", "Canonical gameplay logout requires its actual owner");
    } catch (AuthenticatedDirectTextSessions.LoginRequiredException missingLogin) {
      return failure(
          "LOGIN_REQUIRED",
          connection.connectContext().isPresent()
              ? "Use LOGIN before REALMS or JOIN"
              : "Use LOGIN <email> <password> before REALMS or JOIN");
    } catch (DirectTextAuthenticatedLobbyOwner.TargetNotPermittedException otherRealm) {
      return scopeMismatch();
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
      if (unavailable instanceof DirectTextAuthenticatedLobbyOwner.SelectedScopeMismatchException
          && connection.pendingBrowserJoin != null) return reconnectForBrowserJoin();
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
      } else {
        LOG.warn(
            "Gameplay command unavailable command={} causes={}",
            command.type(),
            FailureCauses.of(unavailable));
      }
      return failure("UNAVAILABLE", "Authenticated gameplay authority unavailable");
    }
  }

  private OrdinaryGameplayAdmissionOwner ordinaryOwner() {
    var ordinary = ordinaryAdmissions == null ? null : ordinaryAdmissions.getIfAvailable();
    // Trusted TCP ingress is also used by the isolated fixture. Explicit compositions must
    // never overlap or substitute the fixture owner for a refused ordinary admission.
    if (ordinary != null
        && fixturePlacements != null
        && fixturePlacements.getIfAvailable() != null) {
      throw new IllegalStateException("Ordinary and fixture admission owners cannot overlap");
    }
    return ordinary;
  }

  private TextCommandInterpretationResult playOrdinary(
      AuthenticatedDirectTextSessions.Connection connection,
      TextCommand command,
      OrdinaryGameplayAdmissionOwner owner) {
    var request = command.playRequestPayload().orElse(null);
    if (command.args().size() != 1
        || request == null
        || request.worldSelector() == null
        || request.worldSelector().isBlank()) {
      return failure("INVALID_ARGUMENT", "Usage: PLAY <world>");
    }
    if (!connection.isOrdinaryTransport()) {
      return failure("ADMISSION_UNAVAILABLE", "Canonical gameplay admission unavailable");
    }
    if (connection.isLogoutUnfinished()) {
      return failure("UNAVAILABLE", "Your logout has not finished yet. Try LOGOUT again.");
    }
    if (connection.connectContext().isPresent()
        && connection.joinedOrdinary == null
        && connection.ordinaryAttempt == null) {
      var refusal = joinConnectScope(connection, request.worldSelector(), owner);
      if (refusal.isPresent()) return refusal.orElseThrow();
    }
    return connection.withLogin((original, login) -> {
      var joined = connection.joinedOrdinary;
      if (joined == null || joined.scope() != connection.selectedScope || connection.menu == null) {
        return failure("INVALID_ARGUMENT", "Run JOIN <world> before PLAY <world>");
      }
      BooleanSupplier current =
          () ->
              connection.isCurrent()
                  && connection.joinedOrdinary == joined
                  && connection.selectedScope == joined.scope();
      var pending = connection.ordinaryAttempt;
      // A retained final result uses final-session continuity, not an expiring lobby
      // menu or second JOIN. An uncertain final dispatch is finished here by its exact
      // original owner while that lease lives; never use an expired menu/new JOIN to
      // recreate that original.
      if (pending != null) {
        if (!request.worldSelector().equals(connection.ordinaryPlaySelector)) {
          return failure("INVALID_ARGUMENT", "Use the original joined world for PLAY");
        }
        if (connection.admittedOrdinary != null) {
          owner.requireAdmitted(
              connection.admittedOrdinary, joined.scope(), joined.joinRequestId(), login, current);
          return success(
              "Now playing "
                  + joined.scope().publicTarget().realmDisplayName()
                  + connection.walkingPace());
        }
        var recovered =
            owner.recoverAdmitted(pending, joined.scope(), joined.joinRequestId(), login, current);
        if (recovered.isPresent()) {
          if (!current.getAsBoolean()) throw new IllegalStateException();
          connection.serve(recovered.orElseThrow());
          return success(
              "Now playing "
                  + joined.scope().publicTarget().realmDisplayName()
                  + connection.walkingPace());
        }
      }
      if (required(selections)
          .resolve(connection.menu, request.worldSelector())
          .filter(joined.scope().publicTarget()::equals)
          .isEmpty()) {
        return failure("INVALID_ARGUMENT", "Use the original joined world for PLAY");
      }
      var admitted =
          required(lobbies)
              .withCurrentCompletedJoin(
                  original,
                  login,
                  connection,
                  joined.scope().recordId(),
                  joined.joinRequestId(),
                  currentJoin -> {
                    // An unanswered preparation can have been settled by its durable owner.
                    // Keep its exact IDs until then. A fresh PLAY still requires this live JOIN
                    // and must pass every durable character and capacity fence again.
                    if (pending == null || owner.mayReplaceExpiredLocalAttempt(pending)) {
                      connection.ordinaryAttempt = owner.begin(currentJoin);
                      connection.ordinaryPlaySelector = request.worldSelector();
                    }
                    return owner.admit(connection.ordinaryAttempt, currentJoin, login, current);
                  });
      if (!current.getAsBoolean()) throw new IllegalStateException();
      connection.serve(admitted);
      return success(
          "Now playing "
              + joined.scope().publicTarget().realmDisplayName()
              + connection.walkingPace());
    });
  }

  /** Completes the JOIN of the selected realm and retains it for PLAY. */
  private void joinSelected(
      AuthenticatedDirectTextSessions.Connection connection,
      OrdinaryGameplayAdmissionOwner ordinary,
      InitialGameplayLoginAttemptCoordinates original,
      CanonicalGameplayLoginResult result,
      String worldSelector) {
    if (ordinary != null
        && connection.connectContext().isPresent()
        && connection.pendingBrowserJoin == null) {
      // Both an explicit browser JOIN and the JOIN inside PLAY may lose their readback.
      // Keep the selection before the lobby freezes or dispatches the request.
      connection.pendingBrowserJoin =
          new AuthenticatedDirectTextSessions.PendingBrowserJoin(
              worldSelector, connection.menu, connection.selectedScope);
    }
    connection.joinedFixture = null;
    connection.admittedFixture = null;
    connection.joinedOrdinary = null;
    var observation =
        required(lobbies).join(original, result, connection, connection.selectedScope.recordId());
    if (observation.status()
            != DirectTextAuthenticatedLobbyOwner.Status.COMPLETED_CURRENT_NON_ADMITTING
        || observation.currentReply().isEmpty()) throw new IllegalStateException();
    if (ordinary == null) return;
    if (!connection.isOrdinaryTransport()) {
      throw new IllegalStateException("Ordinary gameplay transport unavailable");
    }
    if (!observation.scopeRecordId().equals(connection.selectedScope.recordId())) {
      throw new IllegalStateException("Current ordinary JOIN scope differs");
    }
    connection.pendingBrowserJoin = null;
    connection.joinedOrdinary =
        new AuthenticatedDirectTextSessions.JoinedOrdinary(
            connection.selectedScope, observation.requestId());
  }

  /**
   * The bare LOGIN of a browser socket. The player signed in to get the connect token, so typing a
   * password here is refused rather than sent on.
   */
  private TextCommandInterpretationResult loginWithConnectToken(
      AuthenticatedDirectTextSessions.Connection connection,
      TextCommand command,
      OrdinaryGameplayAdmissionOwner ordinary) {
    if (!command.args().isEmpty()) {
      return failure("INVALID_ARGUMENT", "Usage: LOGIN (this page has already signed you in)");
    }
    var context = connection.connectContext().orElseThrow();
    if (System.currentTimeMillis() >= context.expiresAtMillis()) {
      return failure("CONNECT_CONTEXT_INVALID", "This connection has expired; connect again");
    }
    connection.loginWithConnectToken(required(logins), ordinary);
    boolean sameAccount =
        connection.withLogin(
            (original, result) -> result.evidence().accountId().equals(context.accountId()));
    if (!sameAccount) {
      connection.logout();
      return failure("ACCOUNT_MISMATCH", "This connection belongs to another account");
    }
    return success("Logged in");
  }

  /** A browser already chose its realm, so its first PLAY also does WORLDS, REALMS and JOIN. */
  private Optional<TextCommandInterpretationResult> joinConnectScope(
      AuthenticatedDirectTextSessions.Connection connection,
      String worldSelector,
      OrdinaryGameplayAdmissionOwner owner) {
    return connection.withLogin((original, result) -> {
      var pending = connection.pendingBrowserJoin;
      if (pending == null) {
        var menu = required(selections).browse().orElseThrow();
        var selected = required(lobbies).realms(original, result, connection, menu, worldSelector);
        connection.menu = menu;
        connection.selectedScope = selected;
      } else {
        if (!pending.selector().equals(worldSelector)) {
          return Optional.of(failure("INVALID_ARGUMENT", "Use the original joined world for PLAY"));
        }
        if (!stillSelected(connection, pending)) return Optional.of(reconnectForBrowserJoin());
      }
      joinSelected(connection, owner, original, result, worldSelector);
      return Optional.empty();
    });
  }

  private boolean stillSelected(
      AuthenticatedDirectTextSessions.Connection connection,
      AuthenticatedDirectTextSessions.PendingBrowserJoin pending) {
    try {
      return connection.menu == pending.menu()
          && connection.selectedScope == pending.scope()
          && required(lobbies).isScopeLive(pending.scope())
          && required(selections)
              .resolve(pending.menu(), pending.selector())
              .filter(pending.scope().publicTarget()::equals)
              .isPresent();
    } catch (ExpiredWorldSelectionException
        | StaleWorldSelectionException
        | UnknownWorldSelectorException invalid) {
      // WORLDS would replace the selection of an unresolved JOIN on this connection.
      return false;
    }
  }

  private static TextCommandInterpretationResult reconnectForBrowserJoin() {
    return failure(
        "CONNECT_SCOPE_MISMATCH",
        "The pending world selection is no longer current. Reconnect to choose again.");
  }

  private static TextCommandInterpretationResult scopeMismatch() {
    return failure(
        "CONNECT_SCOPE_MISMATCH", "This connection is for another world or an older version of it");
  }

  private static TextCommandInterpretationResult originalBrowserJoinRequired() {
    return failure(
        "ADMISSION_UNAVAILABLE", "Retry the original JOIN or PLAY, or reconnect to choose again.");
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
            // The command monitor and borrowed LOGIN pin the original attempt through the
            // entitlement response and any subsequent owner invocation.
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
              // A definitive denial can release only an original attempt that has never
              // invoked INITIAL. Wrong source and unavailable reads prove no such absence.
              if (attempt != null
                  && fixtureSource
                  && (!membershipAllowed
                      || Boolean.FALSE.equals(facts.get("gameplayAvailable"))
                      || Boolean.FALSE.equals(facts.get("allowNewGameplayBindings")))) {
                connection.releasePreDispatchDeniedFixtureAttempt(joined, attempt);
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
                if (attempt != null) connection.markFixtureAttemptMayHaveEffects(joined, attempt);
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

  /** Answers for itself at every stage; only the world's own topics need another owner. */
  private TextCommandInterpretationResult help(
      AuthenticatedDirectTextSessions.Connection connection,
      TextCommand command,
      OrdinaryGameplayAdmissionOwner owner) {
    if (command.args().size() > 1) return failure("INVALID_ARGUMENT", "Usage: HELP [topic]");
    if (!command.args().isEmpty()) {
      // A topic can never hide a command, so a command's help needs no read of the world's own.
      var builtIn = DirectTextHelp.read(command.args().getFirst(), Map.of());
      if (builtIn.isPresent()) return help(builtIn.orElseThrow());
    }
    var place = connection.isLoggedIn() ? Place.LOBBY : Place.SIGNED_OUT;
    Map<String, Topic> topics = Map.of();
    boolean topicsMissing = false;
    if (connection.admittedOrdinary != null) {
      place = Place.WORLD;
      var published = helpTopics == null ? null : helpTopics.getIfAvailable();
      try {
        connection.requireOrdinaryAdmission(owner);
        if (published == null) throw new IllegalStateException("HELP_TOPICS_UNAVAILABLE");
        topics = published.read(connection.joinedOrdinary.scope().publicTarget());
      } catch (RuntimeException unavailable) {
        LOG.warn("HELP topics unavailable causes={}", FailureCauses.of(unavailable));
        topicsMissing = true;
      }
    }
    if (command.args().isEmpty()) {
      String list = DirectTextHelp.list(place, topics);
      return help(
          topicsMissing ? list + "\nThis world's own topics can't be read right now." : list);
    }
    var answer = DirectTextHelp.read(command.args().getFirst(), topics);
    if (answer.isPresent()) return help(answer.orElseThrow());
    return topicsMissing
        ? failure("UNAVAILABLE", "This world's own topics can't be read right now")
        : failure("HELP_UNKNOWN_TOPIC", "There is no help on that. Type HELP for the list");
  }

  private static TextCommandInterpretationResult help(String text) {
    return new TextCommandInterpretationResult(
        CommandEnqueueResult.success(), List.of(PlayerOutput.notice(text)));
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
