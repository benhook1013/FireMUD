package net.firedevops.firemud.gamesession.websocket;

import jakarta.annotation.PreDestroy;
import jakarta.websocket.CloseReason;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.ContextClaims;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.command.text.ObservedDirectTextTransport;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.region.RegionPlayerCommands;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.AdmittedSessions;
import net.firedevops.firemud.gamesession.repository.ConnectedAdmissions;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureFinalAdmission;
import net.firedevops.firemud.gamesession.repository.InstalledFixtureOriginalNewCandidate;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.RegionalPlay;
import net.firedevops.firemud.gamesession.service.FirstPartyConnectContextService;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCredentialPresentation;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyCustody;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyScope;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.apache.tomcat.websocket.Constants;
import org.apache.tomcat.websocket.WsSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.WebSocketSessionDecorator;

/**
 * Exact live backend-generation custody. Numeric session IDs and SQL observations cannot mint it.
 */
@Component
public final class AuthenticatedDirectTextSessions implements SmartLifecycle, ConnectedAdmissions {
  private static final Logger LOG = LoggerFactory.getLogger(AuthenticatedDirectTextSessions.class);
  private static final String ATTRIBUTE = AuthenticatedDirectTextSessions.class.getName();
  private static final CloseStatus GENERATION_CLOSED =
      new CloseStatus(1012, "backend_generation_closed");
  private static final CloseStatus IDLE = new CloseStatus(1001, "idle_timeout");

  /** How long a signed-out connection may send nothing. */
  static final Duration SIGNED_OUT_QUIET = Duration.ofMinutes(2);

  /** How long a connection may stay signed out at all. */
  static final Duration SIGNED_OUT_LIMIT = Duration.ofMinutes(10);

  /**
   * Long enough to read or think. It also frees a character whose player vanished without the
   * network noticing, so it can't be hours.
   */
  static final Duration SIGNED_IN_QUIET = Duration.ofMinutes(15);

  /**
   * Each refused LOGIN costs a password check and a durable attempt; a new connection may retry.
   */
  static final int REFUSED_LOGINS = 3;

  /** Commands a connection may send at once, and how fast that allowance comes back. */
  static final int COMMAND_BURST = 20;

  private static final long COMMAND_NANOS = Duration.ofMillis(100).toNanos();

  /** Account ended this player's authority, or could not confirm it for too long. */
  private static final CloseStatus ADMISSION_ENDED =
      new CloseStatus(1000, "logout;subreason=admin_termination");

  private static final Duration OUTPUT_LIMIT = Duration.ofSeconds(2);

  // An orderly stop waits this long for its players' admissions to end.
  private static final Duration TEARDOWN_WAIT = Duration.ofSeconds(15);
  private final Map<String, Connection> current = new ConcurrentHashMap<>();
  private final Set<Thread> ending = ConcurrentHashMap.newKeySet();
  private final Object lifecycleMonitor = new Object();
  private final Duration teardownWait;
  // Retained until the next lifecycle; PreDestroy must not grant a fresh shutdown budget.
  private java.util.List<Thread> closingWorkers = java.util.List.of();
  private long shutdownDeadline;
  private final ObjectProvider<AdmittedGameplayTeardown> teardowns;
  private final ObjectProvider<AdmittedSessions> admissions;
  private final LongSupplier nanos;
  private boolean shuttingDown;
  private volatile boolean running;
  private RegionalPlay regional;

  @Autowired(required = false)
  void regionalPlay(RegionalPlay owner) {
    regional = owner;
  }

  boolean receiveRegional(
      WebSocketSession socket,
      TextCommand command,
      String locale,
      RegionPlayerCommands.Answer output,
      BooleanSupplier reportWait) {
    if (regional == null) return false;
    Connection connection;
    try {
      connection = require(socket);
    } catch (RuntimeException unavailable) {
      return false;
    }
    var player = connection.player;
    if (player == null) return false;
    return player.receive(
        command,
        locale,
        (RegionPlayerCommands.QueuedAnswer)
            prepare ->
                offerRegional(
                    socket,
                    connection,
                    player,
                    () -> {
                      var response = prepare.get();
                      return () -> output.write(response.atWrite());
                    }),
        () -> offerRegional(socket, connection, player, () -> reportWait));
  }

  void observeRegional(WebSocketSession socket, RegionPlayerCommands.Answer output) {
    if (regional == null) return;
    var connection = require(socket);
    var player = connection.player;
    if (player != null)
      player.observe(
          result -> offerRegional(socket, connection, player, () -> () -> output.write(result)),
          () -> connection.output.congested(player::outputAvailable));
  }

  /** Keep a direct reply behind a regional write already in progress on this socket. */
  boolean queueBehindRegional(WebSocketSession socket, String text) {
    if (!(socket.getAttributes().get(ATTRIBUTE) instanceof Connection connection)
        || connection.socket != socket) return false;
    var player = connection.player;
    if (player == null) return false;
    return connection.output.follow(() -> {
      synchronized (socket) {
        if (!connection.isCurrent() || connection.player != player) return false;
        if (!player.served()) return connection.cancelledByAdmissionEnd(player);
        try {
          socket.sendMessage(new TextMessage(text));
          return true;
        } catch (IOException gone) {
          return false;
        }
      }
    });
  }

  /** Progress and results go only to the original live socket, including at write time. */
  private static boolean offerRegional(
      WebSocketSession socket,
      Connection connection,
      RegionPlayerCommands player,
      Supplier<BooleanSupplier> prepare) {
    if (connection.player != player || !connection.isCurrent() || !player.served()) return false;
    return connection.output.offer(() -> {
      if (connection.player != player || !connection.isCurrent()) return false;
      if (!player.served()) return connection.cancelledByAdmissionEnd(player);
      var write = prepare.get();
      synchronized (socket) {
        if (connection.player != player || !connection.isCurrent()) return false;
        if (!player.served()) return connection.cancelledByAdmissionEnd(player);
        return write.getAsBoolean();
      }
    });
  }

  /**
   * The authenticated listener runs on Tomcat. Ask it to send the terminal frame without waiting
   * for the peer's reply. A blocked send or synchronous close callback can still hold that call. A
   * second immediate close while Tomcat is closing drops the underlying connection directly. Keep
   * the exact session here: the transport ID may already belong to a new login.
   */
  private static void closeRevokedTransport(WebSocketSession socket) throws IOException {
    if (WebSocketSessionDecorator.unwrap(socket) instanceof NativeWebSocketSession standard
        && standard.getNativeSession() instanceof WsSession transport) {
      var reason =
          new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ADMISSION_ENDED.getReason());
      Thread.startVirtualThread(() -> {
        try {
          Thread.sleep(Duration.ofMillis(750));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        transport.closeImmediately(reason);
      });
      transport.closeImmediately(reason);
    } else if (socket.isOpen()) {
      socket.close(ADMISSION_ENDED);
    }
  }

  /** Without a durable teardown owner, a LOGOUT of an ordinary admission stays refused. */
  AuthenticatedDirectTextSessions() {
    this(null, null, TEARDOWN_WAIT);
  }

  @Autowired
  public AuthenticatedDirectTextSessions(
      ObjectProvider<AdmittedGameplayTeardown> teardowns,
      ObjectProvider<AdmittedSessions> admissions) {
    this(teardowns, admissions, TEARDOWN_WAIT, System::nanoTime);
  }

  AuthenticatedDirectTextSessions(
      ObjectProvider<AdmittedGameplayTeardown> teardowns,
      ObjectProvider<AdmittedSessions> admissions,
      Duration teardownWait) {
    this(teardowns, admissions, teardownWait, System::nanoTime);
  }

  AuthenticatedDirectTextSessions(
      ObjectProvider<AdmittedGameplayTeardown> teardowns,
      ObjectProvider<AdmittedSessions> admissions,
      LongSupplier nanos) {
    this(teardowns, admissions, TEARDOWN_WAIT, nanos);
  }

  private AuthenticatedDirectTextSessions(
      ObjectProvider<AdmittedGameplayTeardown> teardowns,
      ObjectProvider<AdmittedSessions> admissions,
      Duration teardownWait,
      LongSupplier nanos) {
    this.teardowns = teardowns;
    this.admissions = admissions;
    this.teardownWait = teardownWait;
    this.nanos = nanos;
  }

  private AdmittedGameplayTeardown teardown() {
    return teardowns == null ? null : teardowns.getIfAvailable();
  }

  @Override
  public void start() {
    synchronized (lifecycleMonitor) {
      if (closingWorkers.stream().anyMatch(Thread::isAlive) || !ending.isEmpty()) {
        throw unavailable();
      }
      closingWorkers = java.util.List.of();
      shuttingDown = false;
      running = true;
    }
  }

  /**
   * Ends every admission while Redis, PostgreSQL and Account can still be reached. Left to the next
   * process, a character would stay taken for minutes, until its session continuity is over.
   */
  @Override
  public void stop() {
    closeAll();
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @PreDestroy
  public void closeAll() {
    long deadline = System.nanoTime() + teardownWait.toNanos();
    java.util.List<Thread> closing;
    synchronized (lifecycleMonitor) {
      if (!shuttingDown) {
        var connections = java.util.List.copyOf(current.values());
        connections.forEach(Connection::requireExternalLifecycle);
        shuttingDown = true;
        running = false;
        shutdownDeadline = deadline;
        current.clear();
        // No caller performing the stop can block in a transport close or the drain of a
        // borrower. Keep the actual close owners alive even after the bounded wait expires.
        closingWorkers =
            connections.stream()
                .map(connection ->
                    Thread.ofVirtual()
                        .name("authenticated-direct-text-close")
                        .unstarted(() -> connection.close(GENERATION_CLOSED)))
                .toList();
        closingWorkers.forEach(Thread::start);
      }
      closing = closingWorkers;
      deadline = shutdownDeadline;
    }
    try {
      for (var worker : closing) {
        if (!awaitUntil(worker, deadline)) {
          LOG.warn(
              "Game Session stops before every connection closed; its sweep resumes unresolved"
                  + " admissions");
          return;
        }
      }
      // Every closing connection has now registered (and started) its admission teardown.
      for (var teardown : ending) {
        if (!awaitUntil(teardown, deadline)) {
          LOG.warn("Game Session stops before every teardown finished; its sweep resumes them");
          return;
        }
      }
      if (regional != null) awaitRegional(regional, deadline);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** The regional scheduler tears its admissions down, and stops only after this returns. */
  private static void awaitRegional(RegionalPlay regional, long deadline)
      throws InterruptedException {
    var waiter =
        Thread.ofVirtual()
            .name("regional-teardown-wait")
            .start(() -> {
              try {
                regional.awaitTeardowns();
              } catch (InterruptedException expired) {
                Thread.currentThread().interrupt();
              }
            });
    try {
      if (!awaitUntil(waiter, deadline)) {
        LOG.warn("Game Session stops before every regional teardown finished; a restart resumes");
      }
    } finally {
      waiter.interrupt();
    }
  }

  private static boolean awaitUntil(Thread worker, long deadline) throws InterruptedException {
    return worker.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
  }

  /**
   * Tomcat waits 20 seconds by default for a client that has stopped reading. Any reply behind that
   * write, such as the answer to LOGOUT, waits with it. Let a send take no longer than the output
   * queue allows. Tomcat then closes the connection.
   */
  private static void limitSends(WebSocketSession socket) {
    if (WebSocketSessionDecorator.unwrap(socket) instanceof NativeWebSocketSession standard
        && standard.getNativeSession() instanceof WsSession transport) {
      transport
          .getUserProperties()
          .put(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY, OUTPUT_LIMIT.toMillis());
    }
  }

  public void open(WebSocketSession socket) {
    var ingress = ingress(socket);
    limitSends(socket);
    Connection replacement;
    synchronized (lifecycleMonitor) {
      if (shuttingDown) throw unavailable();
      replacement =
          current.compute(
              ingress.transport().transportSessionId(),
              (id, previous) -> {
                if (previous != null) previous.requireExternalLifecycle();
                Connection next = new Connection(socket, ingress, previous);
                socket.getAttributes().put(ATTRIBUTE, next);
                return next;
              });
    }
    replacement.drainPredecessor();
    if (current.get(ingress.transport().transportSessionId()) == replacement && socket.isOpen())
      replacement.live.set(true);
    else replacement.close(GENERATION_CLOSED);
  }

  public Connection require(WebSocketSession socket) {
    Object value = socket.getAttributes().get(ATTRIBUTE);
    if (!(value instanceof Connection connection)
        || connection.socket != socket
        || current.get(connection.ingress.transport().transportSessionId()) != connection)
      throw unavailable();
    connection.requireLive();
    return connection;
  }

  /** Whether this connection used up its refused LOGINs and must be closed after its answer. */
  boolean refusedTooManyLogins(WebSocketSession socket) {
    return socket.getAttributes().get(ATTRIBUTE) instanceof Connection connection
        && connection.socket == socket
        && connection.refusedLogins.get() >= REFUSED_LOGINS;
  }

  public void close(WebSocketSession socket, CloseStatus status) {
    Objects.requireNonNull(status, "Close status required");
    Object value = socket.getAttributes().get(ATTRIBUTE);
    if (value instanceof Connection connection && connection.socket == socket) {
      connection.requireExternalLifecycle();
      connection.close(status);
    }
  }

  /**
   * Each close runs on its own, because it can wait for a command that is ending or for a client
   * that stopped reading. Returns the closes it started.
   */
  @Scheduled(fixedDelayString = "${firemud.game-session.idle-connections.sweep-ms:15000}")
  java.util.List<Thread> closeIdle() {
    return current.values().stream()
        .filter(Connection::beginIdleClose)
        .map(connection ->
            Thread.ofVirtual()
                .name("idle-connection-close")
                .start(() -> {
                  try {
                    connection.finishClose(IDLE);
                  } catch (RuntimeException unresolved) {
                    LOG.warn("An idle connection did not close cleanly", unresolved);
                  }
                }))
        .toList();
  }

  @Override
  public Set<UUID> transitionIds() {
    var connected = new HashSet<UUID>();
    for (var connection : current.values()) {
      if (!connection.isCurrent()) continue;
      var admitted = connection.admittedOrdinary;
      var attempt = connection.ordinaryAttempt;
      if (admitted != null) connected.add(admitted.transitionId());
      // Admitted, but its PLAY did not finish. The next PLAY on this connection resumes it.
      else if (attempt != null) attempt.admittedTransition().ifPresent(connected::add);
    }
    return connected;
  }

  private static AuthenticatedDirectTextIngress ingress(WebSocketSession socket) {
    Object value = socket.getAttributes().get(AuthenticatedDirectTextIngress.ATTRIBUTE);
    if (!(value instanceof AuthenticatedDirectTextIngress ingress)) throw unavailable();
    return ingress;
  }

  record JoinedFixture(
      DirectTextAuthenticatedLobbyScope scope, CanonicalInitialPlayerLocationRequest placement) {}

  record PendingBrowserJoin(
      String selector,
      DirectTextWorldSelectionService.SelectionSnapshot menu,
      DirectTextAuthenticatedLobbyScope scope) {}

  record JoinedOrdinary(DirectTextAuthenticatedLobbyScope scope, UUID joinRequestId) {}

  /** Accepting a reply commits this socket to writing it in order or closing the connection. */
  static final class SocketOutput {
    private final ArrayDeque<BooleanSupplier> pending = new ArrayDeque<>();
    private final Runnable disconnect;
    private Thread writer;
    private boolean failed;
    private boolean finishing;

    SocketOutput(Runnable disconnect) {
      this.disconnect = disconnect;
    }

    private Runnable whenAvailable;

    synchronized boolean congested(Runnable onAvailable) {
      if (pending.size() < 16) return false;
      whenAvailable = onAvailable;
      return true;
    }

    // LOGOUT only owns the terminal reply once the regional end succeeds. Keep
    // accepted writes in order until then, including when the current write finishes.
    synchronized void suspend() {
      if (!failed) finishing = true;
    }

    synchronized void finish() {
      pending.clear();
      whenAvailable = null;
    }

    synchronized void resume() {
      if (!finishing) return;
      finishing = false;
      // An in-flight write may have failed while LOGOUT held the stream.
      if (failed) Thread.startVirtualThread(disconnect);
      else startWriter();
    }

    // If a writer owns the stream it also owns failure and disconnect. Never bypass a full queue.
    synchronized boolean follow(BooleanSupplier write) {
      if (finishing) return false;
      if (failed) return true;
      if (writer == null) return false;
      offer(write);
      return true;
    }

    synchronized boolean offer(BooleanSupplier write) {
      if (finishing || failed) return false;
      if (pending.size() >= 32) {
        fail();
        return false;
      }
      pending.addLast(write);
      startWriter();
      return true;
    }

    private void startWriter() {
      if (writer == null && !pending.isEmpty()) writer = Thread.startVirtualThread(this::drain);
    }

    private void drain() {
      while (true) {
        BooleanSupplier write;
        Runnable available = null;
        synchronized (this) {
          write = finishing ? null : pending.pollFirst();
          if (!finishing && pending.size() < 16) {
            available = whenAvailable;
            whenAvailable = null;
          }
          if (write == null) {
            writer = null;
            return;
          }
        }
        // The player may enqueue a gap warning. Never acquire its delivery lock under ours.
        if (available != null) available.run();
        var send = new FutureTask<Boolean>(write::getAsBoolean);
        Thread.startVirtualThread(send);
        try {
          if (send.get(OUTPUT_LIMIT.toMillis(), TimeUnit.MILLISECONDS)) continue;
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException
            | java.util.concurrent.TimeoutException unavailable) {
          // This transport can no longer guarantee delivery of an accepted answer.
        }
        send.cancel(true);
        fail();
        return;
      }
    }

    private synchronized void fail() {
      writer = null;
      if (failed) return;
      failed = true;
      pending.clear();
      whenAvailable = null;
      if (!finishing) Thread.startVirtualThread(disconnect);
    }
  }

  public final class Connection implements DirectTextAuthenticatedLobbyCustody {
    private final WebSocketSession socket;
    private final SocketOutput output;
    private final AuthenticatedDirectTextIngress ingress;
    private volatile Connection predecessor;
    private final ReentrantReadWriteLock lifetime = new ReentrantReadWriteLock(true);
    private final ReentrantLock command = new ReentrantLock();
    private final AtomicBoolean live = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CountDownLatch drained = new CountDownLatch(1);
    private volatile Thread closingThread;
    private final Map<Thread, CanonicalGameplayLoginResult> borrowed = new ConcurrentHashMap<>();
    private final AtomicReference<InstalledFixtureOriginalNewCandidate.Attempt> fixtureAttempt =
        new AtomicReference<>();
    // Guarded by the command monitor during borrowed LOGIN; lifecycle resets under write lock.
    // Volatile also makes publication across those distinct locking paths explicit.
    private volatile boolean fixtureAttemptMayHaveEffects;
    private volatile InitialGameplayLoginCredentialPresentation credentials;
    private volatile InitialGameplayLoginOwner.Outcome outcome;
    DirectTextWorldSelectionService.SelectionSnapshot menu;
    DirectTextAuthenticatedLobbyScope selectedScope;
    JoinedFixture joinedFixture;
    volatile InstalledFixtureFinalAdmission.Admitted admittedFixture;
    PendingBrowserJoin pendingBrowserJoin;
    JoinedOrdinary joinedOrdinary;
    volatile OrdinaryGameplayAdmissionOwner.Attempt ordinaryAttempt;
    volatile OrdinaryGameplayAdmissionOwner.Admitted admittedOrdinary;
    private final Object registration = new Object();
    private AdmittedSessions.Session served;
    private OrdinaryGameplayAdmissionOwner.Admitted servedAdmission;
    // The exact regional session of the served admission. Its end callback keeps this reference
    // after the connection has let go of it.
    private AtomicReference<Address> servedRegion = new AtomicReference<>();
    private volatile RegionPlayerCommands player;
    // Pinned before dispatch. An open can commit without ever returning a player.
    private volatile Address opening;
    private volatile EndReason endReason = EndReason.DISCONNECTED;
    // Output has stopped, but the end is not confirmed. Changed only while a command is held.
    private volatile boolean logoutUnfinished;
    String ordinaryPlaySelector;
    private volatile long signedOutSinceNanos = nanos.getAsLong();
    // Decides between a new command and an idle close.
    private final Object activity = new Object();
    // Guarded by activity.
    private long lastCommandNanos = signedOutSinceNanos;
    // When the whole allowance is back. Guarded by activity.
    private long allowanceFullNanos = signedOutSinceNanos;
    // LOGINs since the last one that succeeded.
    private final AtomicInteger refusedLogins = new AtomicInteger();

    private Connection(
        WebSocketSession socket, AuthenticatedDirectTextIngress ingress, Connection predecessor) {
      this.socket = socket;
      this.output =
          new SocketOutput(() ->
              AuthenticatedDirectTextSessions.this.close(
                  socket, new CloseStatus(1013, "output_unavailable")));
      this.ingress = ingress;
      this.predecessor = predecessor;
    }

    /** Each original outcome is installed only on the exact still-live receiving connection. */
    public void login(InitialGameplayLoginOwner owner, String email, char[] ownedSecret) {
      login(owner, null, email, ownedSecret);
    }

    void login(
        InitialGameplayLoginOwner owner,
        OrdinaryGameplayAdmissionOwner ordinary,
        String email,
        char[] ownedSecret) {
      try {
        login(
            owner,
            ordinary,
            true,
            () ->
                InitialGameplayLoginCredentialPresentation.fromAuthenticatedIngress(
                    ingress, email, ownedSecret));
      } finally {
        java.util.Arrays.fill(ownedSecret, '\0');
      }
    }

    /** The bare LOGIN of a browser socket, with the connect token it was admitted with. */
    void loginWithConnectToken(
        InitialGameplayLoginOwner owner, OrdinaryGameplayAdmissionOwner ordinary) {
      login(
          owner,
          ordinary,
          false,
          () -> InitialGameplayLoginCredentialPresentation.fromConnectToken(ingress));
    }

    private void login(
        InitialGameplayLoginOwner owner,
        OrdinaryGameplayAdmissionOwner ordinary,
        boolean mayReplaceInstalledLogin,
        Supplier<InitialGameplayLoginCredentialPresentation> presentation) {
      if (!lifetime.writeLock().tryLock()) throw unavailable();
      try {
        requireLive();
        // Reauthentication cannot discard a pending browser JOIN or an admitted fixture binding.
        if (pendingBrowserJoin != null || admittedFixture != null)
          throw new GameplayReloginUnavailableException();
        requireNoUnresolvedFixtureAttempt();
        if (player != null || opening != null) throw new GameplayReloginUnavailableException();
        // A connect token is exchanged once. A repeated bare browser LOGIN cannot replace
        // a valid installed result, so refuse before destroying custody or selection.
        if (!mayReplaceInstalledLogin && outcome != null) {
          throw new GameplayReloginUnavailableException("Already logged in on this connection");
        }
        if (ordinaryAttempt != null || admittedOrdinary != null) {
          if (!command.isHeldByCurrentThread()
              || ordinary == null
              || ordinaryAttempt == null
              || !ordinary.mayReplaceExpiredLocalAttempt(ordinaryAttempt)) {
            throw unavailable();
          }
          // This is only local expiry: the fresh login is non-admitting and the fresh
          // gameplay owner must reconcile any older durable operation before admission.
        }
        stopServing();
        if (outcome != null) {
          outcome.close();
          signedOutSinceNanos = nanos.getAsLong();
          outcome = null;
        }
        menu = null;
        selectedScope = null;
        joinedFixture = null;
        admittedFixture = null;
        joinedOrdinary = null;
        admittedOrdinary = null;
        ordinaryAttempt = null;
        ordinaryPlaySelector = null;
        logoutUnfinished = false;
        fixtureAttempt.set(null);
        fixtureAttemptMayHaveEffects = false;
        credentials = presentation.get();
        requireLive();
        refusedLogins.incrementAndGet();
        InitialGameplayLoginOwner.Outcome received =
            Objects.requireNonNull(owner).receive(credentials);
        credentials = null;
        if (received.status() != InitialGameplayLoginOwner.Status.INSTALLED_NON_ADMITTING) {
          String failureCode = received.failureCode().orElse("UNAVAILABLE");
          received.close();
          throw new LoginRejectedException(failureCode);
        }
        outcome = received;
        refusedLogins.set(0);
        requireLive();
      } finally {
        if (credentials != null) {
          credentials.close();
          credentials = null;
        }
        if (!live.get() && outcome != null) outcome.close();
        lifetime.writeLock().unlock();
      }
    }

    /** Revokes this live connection's LOGIN custody, not a durable gameplay binding. */
    public void logout() {
      requireExternalLifecycle();
      requireNoOrdinaryAttempt();
      if (!lifetime.writeLock().tryLock()) throw unavailable();
      try {
        requireLive();
        // An admitted binding needs the actual durable termination owner. Closing the
        // private LOGIN result is not proof of gameplay logout or replay revocation.
        if (admittedFixture != null) throw new GameplayLogoutUnavailableException();
        requireNoUnresolvedFixtureAttempt();
        var owned = outcome;
        if (owned != null) signedOutSinceNanos = nanos.getAsLong();
        outcome = null;
        menu = null;
        selectedScope = null;
        pendingBrowserJoin = null;
        joinedFixture = null;
        admittedFixture = null;
        fixtureAttempt.set(null);
        fixtureAttemptMayHaveEffects = false;
        joinedOrdinary = null;
        ordinaryPlaySelector = null;
        if (owned != null) owned.close();
        requireLive();
      } finally {
        lifetime.writeLock().unlock();
      }
    }

    /** Whether LOGIN has succeeded here. It proves nothing to an owner; use {@link #withLogin}. */
    boolean isLoggedIn() {
      lifetime.readLock().lock();
      try {
        requireLive();
        return outcome != null;
      } finally {
        lifetime.readLock().unlock();
      }
    }

    /** Borrows the genuine installed result and pins this exact transport for the entire action. */
    public <T> T withLogin(
        BiFunction<InitialGameplayLoginAttemptCoordinates, CanonicalGameplayLoginResult, T>
            action) {
      lifetime.readLock().lock();
      try {
        requireLive();
        InitialGameplayLoginOwner.Outcome owned = outcome;
        if (owned == null) throw new LoginRequiredException();
        return owned.withOwnedPrivateResult(result -> {
          if (borrowed.putIfAbsent(Thread.currentThread(), result) != null) throw unavailable();
          try {
            requireLive();
            T answer = action.apply(owned.coordinates(), result);
            requireLive();
            return answer;
          } finally {
            borrowed.remove(Thread.currentThread(), result);
          }
        });
      } finally {
        lifetime.readLock().unlock();
      }
    }

    @Override
    public <T> T withCurrent(
        InitialGameplayLoginAttemptCoordinates original,
        CanonicalGameplayLoginResult borrowedResult,
        Function<ObservedDirectTextTransport, T> action) {
      requireLive();
      if (borrowed.get(Thread.currentThread()) != borrowedResult
          || outcome == null
          || !outcome.coordinates().equals(original)) throw unavailable();
      T answer = Objects.requireNonNull(action).apply(ingress.transport());
      requireLive();
      return answer;
    }

    public boolean isCurrent() {
      return live.get()
          && !closing.get()
          && socket.isOpen()
          && current.get(ingress.transport().transportSessionId()) == this;
    }

    boolean hasFixtureAttempt() {
      return fixtureAttempt.get() != null;
    }

    InstalledFixtureOriginalNewCandidate.Attempt fixtureAttempt(JoinedFixture joined) {
      requireLive();
      var attempt =
          fixtureAttempt.updateAndGet(existing ->
              existing == null ? InstalledFixtureOriginalNewCandidate.Attempt.create() : existing);
      attempt.requireOriginalScope(joined.scope().publicTarget(), joined.placement());
      return attempt;
    }

    boolean isOrdinaryTransport() {
      return ingress.loginTransport()
              == GameplayLoginTransportClass.GAMEPLAY_LOGIN_TRANSPORT_CLASS_TRUSTED_TCP_PROXY
          || connectContext().isPresent();
    }

    /** A browser socket reaches only the realm its connect token was issued for. */
    @Override
    public boolean permits(CanonicalPlayableTarget target) {
      return connectContext()
          .map(context -> FirstPartyConnectContextService.matches(context, target))
          .orElse(true);
    }

    /** What a browser socket's connect token was issued for; empty on every other transport. */
    Optional<ContextClaims> connectContext() {
      return ingress.connectContext();
    }

    /**
     * Called for every command, whatever becomes of it. False when this connection sends commands
     * faster than its own allowance, which no other connection shares.
     */
    boolean touch() {
      synchronized (activity) {
        long now = nanos.getAsLong();
        lastCommandNanos = now;
        long used = Math.max(0, allowanceFullNanos - now);
        if (used > (COMMAND_BURST - 1) * COMMAND_NANOS) return false;
        allowanceFullNanos = now + used + COMMAND_NANOS;
        return true;
      }
    }

    /**
     * Takes the close of a connection that is quiet and runs no command. A command that came first
     * keeps the connection, and one that comes later finds it closing.
     */
    private boolean beginIdleClose() {
      if (!command.tryLock()) return false;
      try {
        synchronized (activity) {
          return isCurrent() && isQuiet() && closing.compareAndSet(false, true);
        }
      } finally {
        command.unlock();
      }
    }

    private boolean isQuiet() {
      long now = nanos.getAsLong();
      long quiet = now - lastCommandNanos;
      if (outcome != null) return quiet >= SIGNED_IN_QUIET.toNanos();
      return quiet >= SIGNED_OUT_QUIET.toNanos()
          || now - signedOutSinceNanos >= SIGNED_OUT_LIMIT.toNanos();
    }

    boolean beginCommand() {
      if (!command.tryLock()) return false;
      if (!isCurrent()) {
        command.unlock();
        throw unavailable();
      }
      return true;
    }

    void endCommand() {
      command.unlock();
    }

    void cancelExpiredUnstartedOrdinary(OrdinaryGameplayAdmissionOwner owner) {
      if (ordinaryAttempt == null
          || admittedOrdinary != null
          || opening != null
          || joinedOrdinary == null
          || selectedScope != joinedOrdinary.scope()) return;
      if (!command.isHeldByCurrentThread() || !lifetime.writeLock().tryLock()) throw unavailable();
      try {
        requireLive();
        if (owner.cancelExpiredUnstartedAttempt(
            ordinaryAttempt, joinedOrdinary.scope(), joinedOrdinary.joinRequestId())) {
          ordinaryAttempt = null;
          ordinaryPlaySelector = null;
          joinedOrdinary = null;
          selectedScope = null;
        }
      } finally {
        lifetime.writeLock().unlock();
      }
    }

    /**
     * Plays under this admission from now on. When Account ends it, the connection closes and its
     * durable admission is torn down, whether or not the player types anything.
     */
    void serve(OrdinaryGameplayAdmissionOwner.Admitted admitted) {
      var owner = admissions == null ? null : admissions.getIfAvailable();
      if (regional != null && owner == null) throw unavailable();
      synchronized (registration) {
        if (owner != null && served == null) {
          var region = new AtomicReference<Address>();
          served = owner.serve(admitted, reason -> closeEndedAdmission(admitted, region, reason));
          servedAdmission = admitted;
          servedRegion = region;
        }
      }
      if (regional != null && player == null) {
        player = regional.open(admitted, this::isCurrent, this::pinOpening);
        opening = null;
      }
      admittedOrdinary = admitted;
    }

    private void pinOpening(Address address) {
      if (opening != null && !opening.equals(address)) throw unavailable();
      opening = address;
      synchronized (registration) {
        servedRegion.set(address);
      }
    }

    String walkingPace() {
      var currentPlayer = player;
      return currentPlayer == null ? "" : ". " + currentPlayer.pace();
    }

    // The writer discards obsolete output. Only this registration's callback can supply the
    // reason and close the admission. An ordinary lookup miss still fails the write.
    private boolean cancelledByAdmissionEnd(RegionPlayerCommands expected) {
      synchronized (registration) {
        return player == expected && served != null && served.endingByCallback();
      }
    }

    private void closeEndedAdmission(
        OrdinaryGameplayAdmissionOwner.Admitted ended,
        AtomicReference<Address> region,
        AdmittedSessions.EndReason reason) {
      var endedFor =
          switch (reason) {
            case ENDED_BY_ACCOUNT -> EndReason.ENDED_BY_ACCOUNT;
            case UNCONFIRMED -> EndReason.UNCONFIRMED;
            case NOT_SERVED -> throw unavailable();
          };
      // An end can race an unfinished PLAY or a later LOGIN. Check the exact registration
      // without waiting on either the command lock or the borrower's lifetime lock.
      boolean closes;
      Address closedElsewhere;
      synchronized (registration) {
        boolean serving = served != null && servedAdmission == ended;
        // A close that has not retired the player yet reports this reason, also for a PLAY that
        // has not pinned its region.
        if (serving) endReason = endedFor;
        closes = serving && isCurrent() && closing.compareAndSet(false, true);
        closedElsewhere = region.get();
      }
      if (closes) {
        finishClose(ADMISSION_ENDED);
      } else if (closedElsewhere != null) {
        // A disconnect won, and on its own it keeps saved moves. Record this independent end for
        // the original session only. The store never downgrades it.
        regional.end(closedElsewhere, endedFor);
      }
    }

    private void stopServing() {
      AdmittedSessions.Session previous;
      synchronized (registration) {
        previous = served;
        served = null;
        servedAdmission = null;
      }
      if (previous != null) previous.close();
    }

    /**
     * Transfers logout custody to the durable admission owner before releasing local state. An
     * unknown or absent admission retains local custody; CLOSING is not proof of character release.
     */
    AdmittedGameplayTeardown.Outcome endOrdinaryAdmission() {
      if (!command.isHeldByCurrentThread()) throw unavailable();
      // A throw below leaves this set. Only a LOGOUT that finishes clears it.
      logoutUnfinished = true;
      var result = endAdmission();
      logoutUnfinished = false;
      return result;
    }

    /** PLAY cannot resume an admission whose LOGOUT stopped partway. */
    boolean isLogoutUnfinished() {
      return logoutUnfinished;
    }

    private AdmittedGameplayTeardown.Outcome endAdmission() {
      AdmittedGameplayTeardown.Outcome result;
      if (player != null) {
        output.suspend();
        try {
          regional.end(player.address(), EndReason.LOGOUT);
        } catch (RuntimeException | Error failure) {
          output.resume();
          throw failure;
        }
        output.finish();
        player = null;
        // The scheduler tears down the admission after the session drains.
        result = AdmittedGameplayTeardown.Outcome.CLOSING;
      } else {
        // No player took input. The open may also have rolled back, so the admission still
        // needs its own end even if there is no regional session to drain.
        if (opening != null) regional.end(opening, EndReason.LOGOUT);
        var owner = teardown();
        var transition = possiblyAdmittedTransition();
        if (owner == null || transition.isEmpty())
          return AdmittedGameplayTeardown.Outcome.NOT_ADMITTED;
        result = Objects.requireNonNull(owner.end(transition.orElseThrow()));
        if (result == AdmittedGameplayTeardown.Outcome.NOT_ADMITTED) return result;
      }
      opening = null;
      stopServing();
      ordinaryAttempt = null;
      admittedOrdinary = null;
      ordinaryPlaySelector = null;
      return result;
    }

    private Optional<UUID> possiblyAdmittedTransition() {
      var attempt = ordinaryAttempt;
      return attempt == null ? Optional.empty() : attempt.possiblyAdmittedTransition();
    }

    void requireNoOrdinaryAttempt() {
      if (ordinaryAttempt != null || admittedOrdinary != null) throw unavailable();
    }

    /** The next canonical command owner must borrow a fresh verified admission, never a field. */
    OrdinaryGameplayAdmissionOwner.VerifiedAdmission requireOrdinaryAdmission(
        OrdinaryGameplayAdmissionOwner owner) {
      if (!command.isHeldByCurrentThread()) throw unavailable();
      return withLogin((original, login) -> {
        var joined = joinedOrdinary;
        var admitted = admittedOrdinary;
        if (joined == null || admitted == null || selectedScope != joined.scope()) {
          throw unavailable();
        }
        return owner.requireAdmitted(
            admitted,
            joined.scope(),
            joined.joinRequestId(),
            login,
            () ->
                isCurrent()
                    && joinedOrdinary == joined
                    && selectedScope == joined.scope()
                    && admittedOrdinary == admitted);
      });
    }

    // Mark before invoking INITIAL, even if its response fails or refuses: absence of a
    // successful response does not prove that the original owner made no effects.
    void markFixtureAttemptMayHaveEffects(
        JoinedFixture joined, InstalledFixtureOriginalNewCandidate.Attempt attempt) {
      requireFixtureAttemptCustody(joined, attempt);
      fixtureAttemptMayHaveEffects = true;
    }

    /** Release only after definitive pre-admission denial with no possible earlier effects. */
    void releasePreDispatchDeniedFixtureAttempt(
        JoinedFixture joined, InstalledFixtureOriginalNewCandidate.Attempt attempt) {
      requireFixtureAttemptCustody(joined, attempt);
      if (!fixtureAttemptMayHaveEffects && !fixtureAttempt.compareAndSet(attempt, null))
        throw unavailable();
    }

    private void requireFixtureAttemptCustody(
        JoinedFixture joined, InstalledFixtureOriginalNewCandidate.Attempt attempt) {
      requireLive();
      if (!Thread.holdsLock(this)
          || lifetime.getReadHoldCount() == 0
          || joinedFixture != joined
          || selectedScope != joined.scope()
          || admittedFixture != null
          || attempt == null
          || fixtureAttempt.get() != attempt) throw unavailable();
    }

    private void requireNoUnresolvedFixtureAttempt() {
      // Absence of a local admitted result is not proof that the original owner made no effects.
      if (hasFixtureAttempt()) throw new FixtureAdmissionRecoveryRequiredException();
    }

    private void requireLive() {
      if (!isCurrent()) throw unavailable();
    }

    private void close(CloseStatus status) {
      requireExternalLifecycle();
      if (!closing.compareAndSet(false, true)) {
        while (closingThread == null) Thread.onSpinWait();
        if (closingThread == Thread.currentThread()) return;
        boolean interrupted = false;
        while (true) {
          try {
            drained.await();
            break;
          } catch (InterruptedException interruption) {
            interrupted = true;
          }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return;
      }
      finishClose(status);
    }

    private void finishClose(CloseStatus status) {
      closingThread = Thread.currentThread();
      live.set(false);
      var presentation = credentials;
      if (presentation != null) presentation.close();
      var canClose = new CompletableFuture<Void>();
      try {
        var cleanup =
            CompletableFuture.runAsync(
                () -> drainAndRetire(status == ADMISSION_ENDED, canClose),
                Thread::startVirtualThread);
        try {
          if (status == ADMISSION_ENDED) {
            closeRevokedTransport(socket);
          } else {
            canClose.join();
            if (socket.isOpen()) socket.close(status);
          }
        } catch (IOException ignored) {
          // Transport close is best effort. The connection is already revoked.
        } finally {
          cleanup.join();
        }
      } finally {
        // A synchronous transport callback must leave this connection visible to stop().
        current.remove(ingress.transport().transportSessionId(), this);
        drained.countDown();
      }
    }

    private void drainAndRetire(boolean ended, CompletableFuture<Void> canClose) {
      try {
        drainPredecessor();
        // Revoking the socket alone cannot stop the scheduler picking a waiting step.
        // An unfinished PLAY still needs the pinned-address cleanup after the command drains.
        var endedPlayer = ended ? player : null;
        try {
          if (endedPlayer != null) {
            canClose.complete(null);
            regional.end(endedPlayer.address(), endReason);
          }
        } finally {
          // A preliminary end failure still propagates, after releasing local custody.
          retireLocal(ended, endedPlayer, canClose);
        }
      } finally {
        // Also unblock a normal close if draining the predecessor failed.
        canClose.complete(null);
      }
    }

    private void retireLocal(
        boolean ended, RegionPlayerCommands endedPlayer, CompletableFuture<Void> canClose) {
      Optional<UUID> admitted = Optional.empty();
      Address endingRegion = null;
      InitialGameplayLoginOwner.Outcome owned = null;
      try {
        // Revocation already made beginCommand reject new work. Wait for the current
        // command to finish, then release its lock before draining LOGIN borrowers.
        if (ended) {
          if (!command.tryLock()) {
            canClose.complete(null);
            command.lock();
          }
          command.unlock();
        }
        if (!lifetime.writeLock().tryLock()) {
          if (ended) canClose.complete(null);
          lifetime.writeLock().lock();
        }
        try {
          owned = outcome;
          outcome = null;
          menu = null;
          selectedScope = null;
          pendingBrowserJoin = null;
          joinedFixture = null;
          admittedFixture = null;
          // Closing revokes this connection's authority at once. The durable owner then ends the
          // committed admission; an unresolved attempt stays with its own recovery.
          if (player == null) endingRegion = opening;
          else if (player != endedPlayer) endingRegion = player.address();
          if (player == null) admitted = possiblyAdmittedTransition();
          opening = null;
          player = null;
          stopServing();
          joinedOrdinary = null;
          admittedOrdinary = null;
          ordinaryAttempt = null;
          ordinaryPlaySelector = null;
          fixtureAttempt.set(null);
          fixtureAttemptMayHaveEffects = false;
        } finally {
          lifetime.writeLock().unlock();
        }
      } finally {
        try {
          try {
            if (endingRegion != null) regional.end(endingRegion, endReason);
          } finally {
            admitted.ifPresent(AuthenticatedDirectTextSessions.this::endClosedAdmission);
          }
        } finally {
          canClose.complete(null);
          if (owned != null) owned.close();
        }
      }
    }

    private void requireExternalLifecycle() {
      for (Connection retained = this; retained != null; retained = retained.predecessor) {
        if (retained.lifetime.getReadHoldCount() > 0
            || retained.lifetime.isWriteLockedByCurrentThread()) throw unavailable();
      }
    }

    private void drainPredecessor() {
      var previous = predecessor;
      if (previous != null) {
        previous.close(GENERATION_CLOSED);
        predecessor = null;
      }
    }
  }

  /**
   * A closing transport never waits for Redis or Account. If this attempt is lost, the teardown
   * owner's own sweep ends the admission when its session continuity is over.
   */
  private void endClosedAdmission(UUID transitionId) {
    var owner = teardown();
    if (owner == null) return;
    var teardown =
        Thread.ofVirtual()
            .name("admitted-teardown")
            .unstarted(() -> {
              try {
                owner.end(transitionId);
              } catch (RuntimeException unresolved) {
                LOG.warn("Closed gameplay connection left its teardown to be resumed", unresolved);
              } finally {
                ending.remove(Thread.currentThread());
              }
            });
    ending.add(teardown);
    teardown.start();
  }

  /** A live connection has not installed a LOGIN result; this grants no custody or authority. */
  static final class LoginRequiredException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private LoginRequiredException() {
      super("LOGIN is required on this live connection");
    }
  }

  static final class FixtureAdmissionRecoveryRequiredException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private FixtureAdmissionRecoveryRequiredException() {
      super("Original fixture PLAY remains unresolved; retry it or its owner must recover it");
    }
  }

  static final class GameplayReloginUnavailableException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private GameplayReloginUnavailableException() {
      this("Canonical gameplay reauthentication requires its actual termination owner");
    }

    private GameplayReloginUnavailableException(String message) {
      super(message);
    }
  }

  static final class GameplayLogoutUnavailableException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private GameplayLogoutUnavailableException() {
      super("Canonical gameplay logout requires its actual owner");
    }
  }

  static final class LoginRejectedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final String code;

    private LoginRejectedException(String code) {
      super("Authenticated gameplay LOGIN was rejected");
      this.code = code;
    }

    String code() {
      return code;
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Current authenticated TCP LOGIN custody is unavailable");
  }
}
