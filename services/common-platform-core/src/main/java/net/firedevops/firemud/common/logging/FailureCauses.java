package net.firedevops.firemud.common.logging;

import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Names a failure's causes, their gRPC or SQL codes, and where our own code raised them. Messages
 * are left out, because they can carry a player's input or an owner's row.
 */
public final class FailureCauses {
  private static final int MAX_CAUSES = 8;
  private static final int MAX_FRAMES = 4;

  private FailureCauses() {}

  public static String of(Throwable failure) {
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
        .limit(MAX_CAUSES)
        .map(cause -> cause.getClass().getSimpleName() + code(cause) + "@" + origin(cause))
        .collect(Collectors.joining(","));
  }

  private static String code(Throwable failure) {
    return switch (failure) {
      case StatusRuntimeException status -> "[" + status.getStatus().getCode() + "]";
      case StatusException status -> "[" + status.getStatus().getCode() + "]";
      case SQLException sql -> "[" + sql.getSQLState() + "]";
      default -> "";
    };
  }

  /** The nearest frames of ours: the first alone is often a shared refusal helper. */
  private static String origin(Throwable failure) {
    var frames =
        Arrays.stream(failure.getStackTrace())
            .filter(frame -> frame.getClassName().startsWith("net.firedevops.firemud."))
            .limit(MAX_FRAMES)
            .map(frame ->
                frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1)
                    + ":"
                    + frame.getLineNumber())
            .collect(Collectors.joining("<"));
    return frames.isEmpty() ? "unavailable" : frames;
  }
}
