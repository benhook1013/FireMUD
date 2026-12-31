package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.EOFException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.firedevops.firemud.worldmanagement.tenant.OrdinaryFirstWalkCluster.Connection;

/**
 * Someone who plays beside others, so lines arrive unasked. It keeps every line until the walk has
 * asked for it: a line that nobody expected fails the next {@link #nothingMore}.
 */
final class OrdinaryFirstWalkPlayer implements AutoCloseable {
  private static final Pattern LABEL = Pattern.compile("^OK [A-Z]+\\s+");
  private static final Pattern SPEECH = Pattern.compile("(SAY|WHISPER|TELL) .+");
  private static final Pattern PEOPLE = Pattern.compile(".+ (is|are) here\\.");
  private static final long SPEECH_INTERVAL = TimeUnit.MILLISECONDS.toNanos(1_100);

  final String name;
  private final String world;
  private final Callable<Connection> door;
  private final List<String> unread = new ArrayList<>();
  private final List<String> transcript = new ArrayList<>();
  private Connection connection;
  private long speechFull = System.nanoTime();

  /**
   * @param door opens a connection that is signed in, has joined and may {@code PLAY}
   */
  OrdinaryFirstWalkPlayer(String name, String world, Callable<Connection> door) {
    this.name = name;
    this.world = world;
    this.door = door;
  }

  /** Plays, again until the region has passed from a stopped process to the new one. */
  OrdinaryFirstWalkPlayer enter() throws Exception {
    long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
    while (true) {
      var next = door.call();
      String answer;
      try {
        answer = next.type("PLAY " + world);
      } catch (Throwable failure) {
        next.close();
        throw failure;
      }
      if (answer.startsWith("OK")) {
        transcript.add("> PLAY");
        connection = next;
        unread.clear();
        return this;
      }
      next.close();
      assertThat(System.nanoTime()).as("PLAY stayed refused: %s", answer).isLessThan(end);
      TimeUnit.SECONDS.sleep(5);
    }
  }

  /** A PLAY that is not let in, on a connection of its own. */
  String refused() throws Exception {
    try (var next = door.call()) {
      var answer = next.type("PLAY " + world);
      assertThat(answer).startsWith("ERROR ");
      return answer;
    }
  }

  /** Types without waiting for the answer, but never talks faster than a player may. */
  void type(String... lines) throws Exception {
    for (var line : lines) {
      if (SPEECH.matcher(line).matches()) {
        long now = System.nanoTime();
        speechFull = Math.max(now, speechFull) + SPEECH_INTERVAL;
        TimeUnit.NANOSECONDS.sleep(speechFull - now - 4 * SPEECH_INTERVAL);
      }
      transcript.add("> " + line);
      connection.send(line);
    }
  }

  /** Waits for exactly these lines, in this order; others may come between them. */
  void reads(String... lines) throws Exception {
    int from = 0;
    for (var line : lines) from = find(line::equals, line, from, 10);
  }

  /** Waits for one line that fits. */
  String read(Predicate<String> fits, String wanted, int seconds) throws Exception {
    find(fits, wanted, 0, seconds);
    return found;
  }

  String readsPart(String part) throws Exception {
    return read(line -> line.contains(part), part, 10);
  }

  String look() throws Exception {
    type("LOOK");
    return readsPart("Room: ");
  }

  String inventory() throws Exception {
    type("INVENTORY");
    return readsPart("You are carrying ");
  }

  private String found;

  private int find(Predicate<String> fits, String wanted, int from, int seconds) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (true) {
      for (int i = from; i < unread.size(); i++) {
        if (fits.test(unread.get(i))) {
          found = unread.remove(i);
          return i;
        }
      }
      long left = end - System.nanoTime();
      assertThat(left)
          .as("%s waits for <%s>; unread %s; %s", name, wanted, unread, recently())
          .isPositive();
      var frame = connection.next(Math.min(left, TimeUnit.MILLISECONDS.toNanos(250)));
      if (frame == null && connection.isClosed()) {
        // Drain any last complete frame queued between the poll and the close.
        frame = connection.next(0);
        if (frame == null) throw new EOFException(name + " disconnected waiting for " + wanted);
      }
      receive(frame);
    }
  }

  /** Fails on a line that the walk did not expect. */
  void nothingMore() throws Exception {
    receiveAll();
    assertThat(unread).as("%s: %s", name, recently()).isEmpty();
  }

  /** A bystander's notices can be left over, but each command gets just one answer. */
  void noMoreAnswers() throws Exception {
    receiveAll();
    assertThat(unread).as("%s: %s", name, recently()).noneMatch(OrdinaryFirstWalkPlayer::answer);
  }

  static boolean answer(String line) {
    return line.startsWith("You ") || line.startsWith("ERROR ");
  }

  void forget() throws Exception {
    receiveAll();
    unread.clear();
  }

  boolean isDisconnected() {
    return connection.isClosed();
  }

  private void receiveAll() throws Exception {
    for (var frame = connection.next(0); frame != null; frame = connection.next(0)) receive(frame);
  }

  private void receive(String frame) {
    if (frame == null) return;
    transcript.add("< " + frame.strip().replace("\n", "\n  "));
    var text = LABEL.matcher(frame.strip()).replaceFirst("");
    if (frame.startsWith("OK LOOK") || frame.startsWith("OK INVENTORY")) unread.add(text);
    else {
      var lines = text.lines().filter(line -> !line.isBlank()).toList();
      for (int i = 0; i < lines.size(); i++) {
        String line = lines.get(i);
        unread.add(line);
        // Consume just the brief destination in this frame. Keep later speech and notices
        // for their own assertions, and never count a refresh as the answer to LOOK.
        if (line.startsWith("You move ")
            && i + 1 < lines.size()
            && lines.get(i + 1).startsWith("Room: ")) {
          assertThat(lines.get(++i))
              .startsWith(
                  line.equals("You move east.")
                      ? "Room: Selected destination"
                      : "Room: Selected start");
          assertThat(lines.get(++i)).startsWith("Short:");
          // Things and other players show only where there are some; the things all lie in the start.
          if (line.equals("You move west.") && lines.get(i + 1).startsWith("On the ground: ")) i++;
          if (PEOPLE.matcher(lines.get(i + 1)).matches()) i++;
          assertThat(lines.get(++i)).startsWith("Exits:");
          assertThat(lines.get(++i)).isEqualTo("Entities:");
          while (i + 1 < lines.size() && lines.get(i + 1).startsWith("- ")) i++;
        }
      }
    }
  }

  private String recently() {
    return String.join(
        "\n", transcript.subList(Math.max(0, transcript.size() - 20), transcript.size()));
  }

  void save(Path directory) throws Exception {
    Files.createDirectories(directory);
    Files.write(directory.resolve(name + ".txt"), transcript);
  }

  @Override
  public void close() {
    if (connection != null) connection.close();
  }
}
