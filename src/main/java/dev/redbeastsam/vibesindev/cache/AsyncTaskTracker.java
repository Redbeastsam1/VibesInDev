package dev.redbeastsam.vibesindev.cache;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** Tracks in-flight background SQLite tasks so shutdown can bound and drain them cleanly. */
final class AsyncTaskTracker {
  private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
  private final BooleanSupplier stopped;
  private CompletableFuture<Void> serialTail = CompletableFuture.completedFuture(null);

  AsyncTaskTracker(BooleanSupplier stopped) {
    this.stopped = stopped;
  }

  CompletableFuture<Void> submit(Runnable task) {
    if (stopped.getAsBoolean()) {
      return CompletableFuture.completedFuture(null);
    }
    CompletableFuture<Void> future =
        CompletableFuture.runAsync(
            () -> {
              if (!stopped.getAsBoolean()) {
                task.run();
              }
            });
    pending.add(future);
    future.whenComplete((ignored, error) -> pending.remove(future));
    return future;
  }

  synchronized CompletableFuture<Void> submitSerial(Runnable task) {
    if (stopped.getAsBoolean()) {
      return CompletableFuture.completedFuture(null);
    }
    CompletableFuture<Void> future = serialTail.handle((ignored, error) -> null).thenRunAsync(() -> {
      if (!stopped.getAsBoolean()) {
        task.run();
      }
    });
    serialTail = future;
    pending.add(future);
    future.whenComplete((ignored, error) -> pending.remove(future));
    return future;
  }

  void await(long timeoutMs) {
    if (pending.isEmpty() || timeoutMs <= 0) {
      return;
    }
    CompletableFuture<?>[] snapshot = pending.toArray(new CompletableFuture<?>[0]);
    if (snapshot.length == 0) {
      return;
    }
    try {
      CompletableFuture.allOf(snapshot).get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException ignored) {
    }
  }
}
