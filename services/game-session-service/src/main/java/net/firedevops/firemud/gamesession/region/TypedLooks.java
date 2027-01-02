package net.firedevops.firemud.gamesession.region;

import io.grpc.Deadline;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamesession.client.RegionLookClient;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.LookWorkSpan;

/** Share the downstream round trip when typed LOOKs overlap. Never wait to fill a batch. */
final class TypedLooks {
  private record Scope(CommandRegion region, long epoch, LookWorkSpan world, LookWorkSpan entity) {}

  private record Read(
      ResolveRegionLookRequest request,
      Deadline deadline,
      CompletableFuture<ResolveRegionLookResponse> result) {}

  // An entry exists only while a call is running. The existing world and server slots
  // bound the number of live readers, including those waiting for the next call.
  private final Map<Scope, List<Read>> waiting = new HashMap<>();
  private final RegionLookClient logic;

  TypedLooks(RegionLookClient logic) {
    this.logic = logic;
  }

  ResolveRegionLookResponse look(ResolveRegionLookRequest request, Deadline deadline) {
    var result = submit(request, deadline);
    try {
      return result.get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw Status.CANCELLED.asRuntimeException();
    } catch (TimeoutException timeout) {
      throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof RuntimeException failure) throw failure;
      throw Status.UNAVAILABLE.withCause(failed.getCause()).asRuntimeException();
    } finally {
      result.cancel(false);
    }
  }

  // Each player waits on their own answer. Disconnecting must not interrupt a shared read.
  CompletableFuture<ResolveRegionLookResponse> submit(
      ResolveRegionLookRequest request, Deadline deadline) {
    RegionGrpcCalls.check();
    var floor = request.getFloor();
    var scope =
        new Scope(
            floor.getRegion(), floor.getRegionEpoch(), request.getWorld(), request.getEntity());
    var read = new Read(request, deadline, new CompletableFuture<>());
    synchronized (waiting) {
      var group = waiting.get(scope);
      if (group == null) {
        waiting.put(scope, new ArrayList<>());
        Thread.startVirtualThread(() -> dispatch(scope, List.of(read)));
      } else {
        group.removeIf(previous -> previous.result().isDone());
        group.add(read);
      }
    }
    return read.result();
  }

  private void dispatch(Scope scope, List<Read> group) {
    while (true) {
      try {
        var live =
            group.stream()
                .filter(read -> {
                  if (read.deadline().isExpired())
                    read.result()
                        .completeExceptionally(Status.DEADLINE_EXCEEDED.asRuntimeException());
                  return !read.result().isDone();
                })
                .toList();
        if (!live.isEmpty()) answer(live);
      } catch (RuntimeException failed) {
        for (var read : group) read.result().completeExceptionally(failed);
      }
      synchronized (waiting) {
        group = waiting.get(scope);
        if (group.isEmpty()) {
          waiting.remove(scope);
          return;
        }
        waiting.put(scope, new ArrayList<>());
      }
    }
  }

  private void answer(List<Read> group) {
    var first = group.getFirst();
    if (group.size() == 1) {
      first.result().complete(logic.look(first.request(), first.deadline()));
      return;
    }
    var batch = ResolveRegionLooksRequest.newBuilder();
    var deadline = first.deadline();
    for (var read : group) {
      deadline = deadline.minimum(read.deadline());
      batch.addLooks(read.request());
    }
    var response = logic.looks(batch.build(), deadline);
    if (!response.getUnknownFields().asMap().isEmpty()
        || response.getAnswersCount() != group.size())
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    for (int i = 0; i < group.size(); i++) group.get(i).result().complete(response.getAnswers(i));
  }
}
