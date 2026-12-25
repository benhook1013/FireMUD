package net.firedevops.firemud.common.grpc;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.Watchable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * One watcher's own view of the only native watch service in this process.
 *
 * <p>Linux limits inotify instances per user across a whole node, commonly to 128, and all our Pods
 * run as the same user. A service has dozens of gRPC clients that each watch the same certificate
 * directory, so an instance for each of them uses up the node.
 */
final class SharedWatchService implements WatchService {
  /** The same limit as the JDK's own watch keys. */
  private static final int MAX_PENDING_EVENTS = 512;

  private static final Object LOCK = new Object();
  private static final Set<SharedWatchService> OPEN = new HashSet<>();
  private static final Map<WatchKey, Set<Key>> KEYS = new HashMap<>();
  private static WatchService shared;

  private final LinkedBlockingDeque<Key> signalled = new LinkedBlockingDeque<>();
  private final Key closeSignal = new Key(null, null);
  private volatile boolean closed;

  private SharedWatchService() {}

  static SharedWatchService open() throws IOException {
    synchronized (LOCK) {
      if (shared == null) {
        var created = FileSystems.getDefault().newWatchService();
        shared = created;
        Thread.ofPlatform()
            .daemon(true)
            .name("tls-cert-shared-watch")
            .start(() -> dispatch(created));
      }
      var view = new SharedWatchService();
      OPEN.add(view);
      return view;
    }
  }

  /** Watches one directory for created, changed and deleted entries. */
  WatchKey register(Path directory) throws IOException {
    synchronized (LOCK) {
      if (closed) throw new ClosedWatchServiceException();
      var nativeKey =
          directory.register(
              shared,
              StandardWatchEventKinds.ENTRY_MODIFY,
              StandardWatchEventKinds.ENTRY_CREATE,
              StandardWatchEventKinds.ENTRY_DELETE);
      var key = new Key(nativeKey, directory);
      KEYS.computeIfAbsent(nativeKey, ignored -> new HashSet<>()).add(key);
      return key;
    }
  }

  private static void dispatch(WatchService source) {
    try {
      while (true) {
        var nativeKey = source.take();
        synchronized (LOCK) {
          var events = nativeKey.pollEvents();
          boolean valid = nativeKey.reset();
          var keys = valid ? KEYS.get(nativeKey) : KEYS.remove(nativeKey);
          if (keys != null) keys.forEach(key -> key.deliver(events, valid));
        }
      }
    } catch (ClosedWatchServiceException lastViewClosed) {
      // The next view opens another native service.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public WatchKey poll() {
    return requireOpen(signalled.poll());
  }

  @Override
  public WatchKey poll(long timeout, TimeUnit unit) throws InterruptedException {
    return requireOpen(signalled.poll(timeout, unit));
  }

  @Override
  public WatchKey take() throws InterruptedException {
    return requireOpen(signalled.take());
  }

  private WatchKey requireOpen(Key key) {
    if (!closed) return key;
    // Every other waiter must wake as well.
    signalled.addFirst(closeSignal);
    throw new ClosedWatchServiceException();
  }

  @Override
  public void close() throws IOException {
    synchronized (LOCK) {
      if (closed) return;
      closed = true;
      OPEN.remove(this);
      for (var entry : List.copyOf(KEYS.entrySet())) {
        for (var key : List.copyOf(entry.getValue())) {
          if (key.owner() == this) key.cancel();
        }
      }
      signalled.addFirst(closeSignal);
      if (OPEN.isEmpty()) {
        var last = shared;
        shared = null;
        KEYS.clear();
        last.close();
      }
    }
  }

  /** Tells a slow reader that it missed changes, so it reloads whatever changed. */
  private static final WatchEvent<Object> OVERFLOW =
      new WatchEvent<>() {
        @Override
        public Kind<Object> kind() {
          return StandardWatchEventKinds.OVERFLOW;
        }

        @Override
        public int count() {
          return 1;
        }

        @Override
        public Object context() {
          return null;
        }
      };

  private final class Key implements WatchKey {
    private final WatchKey nativeKey;
    private final Path directory;
    private final List<WatchEvent<?>> events = new ArrayList<>();
    private boolean valid = true;
    private boolean queued;
    private boolean overflowed;

    private Key(WatchKey nativeKey, Path directory) {
      this.nativeKey = nativeKey;
      this.directory = directory;
    }

    private SharedWatchService owner() {
      return SharedWatchService.this;
    }

    private void deliver(List<WatchEvent<?>> changes, boolean stillValid) {
      synchronized (LOCK) {
        for (var change : changes) {
          if (overflowed) break;
          // One pending event per entry is enough.
          if (events.stream()
              .noneMatch(pending ->
                  pending.kind().equals(change.kind())
                      && Objects.equals(pending.context(), change.context()))) {
            if (events.size() < MAX_PENDING_EVENTS) {
              events.add(change);
            } else {
              events.clear();
              events.add(OVERFLOW);
              overflowed = true;
            }
          }
        }
        valid &= stillValid;
        signal();
      }
    }

    private void signal() {
      if (!queued) {
        queued = true;
        signalled.add(this);
      }
    }

    @Override
    public boolean isValid() {
      synchronized (LOCK) {
        return valid;
      }
    }

    @Override
    public List<WatchEvent<?>> pollEvents() {
      synchronized (LOCK) {
        var result = List.copyOf(events);
        events.clear();
        overflowed = false;
        return result;
      }
    }

    @Override
    public boolean reset() {
      synchronized (LOCK) {
        queued = false;
        if (valid && !events.isEmpty()) signal();
        return valid;
      }
    }

    @Override
    public void cancel() {
      synchronized (LOCK) {
        valid = false;
        var keys = KEYS.get(nativeKey);
        if (keys != null && keys.remove(this) && keys.isEmpty()) {
          KEYS.remove(nativeKey);
          nativeKey.cancel();
        }
      }
    }

    @Override
    public Watchable watchable() {
      return directory;
    }
  }
}
