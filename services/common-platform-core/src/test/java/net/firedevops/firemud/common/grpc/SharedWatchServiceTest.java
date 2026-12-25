package net.firedevops.firemud.common.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class SharedWatchServiceTest {
  @Test
  @Timeout(60)
  void aReaderThatFallsBehindGetsOneOverflowInsteadOfAnEndlessBacklog(@TempDir Path directory)
      throws Exception {
    try (var slow = SharedWatchService.open();
        var prompt = SharedWatchService.open()) {
      var behind = slow.register(directory);
      prompt.register(directory);
      for (int batch = 0; batch < 6; batch++) {
        for (int file = 0; file < 99; file++) {
          Files.createFile(directory.resolve(batch + "-" + file));
        }
        // Both views get each change together, so the slow one has this batch as well.
        awaitCreated(prompt, Files.createFile(directory.resolve(batch + "-last")).getFileName());
      }

      var pending = behind.pollEvents();
      assertEquals(1, pending.size());
      assertEquals(StandardWatchEventKinds.OVERFLOW, pending.get(0).kind());

      behind.reset();
      awaitCreated(slow, Files.createFile(directory.resolve("later")).getFileName());
    }
  }

  private static void awaitCreated(SharedWatchService view, Path name) throws Exception {
    while (true) {
      var key = view.poll(20, TimeUnit.SECONDS);
      assertNotNull(key, () -> "no change for " + name);
      var events = key.pollEvents();
      key.reset();
      if (events.stream().anyMatch(event -> name.equals(event.context()))) return;
    }
  }
}
