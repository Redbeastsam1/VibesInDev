package dev.redbeastsam.vibesindev.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class ProcessRunner {
  public static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024; // 4 MiB per stream

  private ProcessRunner() {}

  public record Result(int exitCode, String stdout, String stderr) {}

  public record ActiveProcess(long pid, String command, long startTime) {}

  private static final java.util.Map<Long, ActiveProcess> activeProcesses =
      new java.util.concurrent.ConcurrentHashMap<>();

  public static java.util.List<ActiveProcess> getActiveProcesses() {
    return List.copyOf(activeProcesses.values());
  }

  public static Result run(List<String> command, Duration timeout)
      throws IOException, InterruptedException {
    return run(command, timeout, null);
  }

  /** Same timeout, cancellation and output limit as text commands. Never decode PCM as UTF-8. */
  public static byte[] runBinary(List<String> command, Duration timeout)
      throws IOException, InterruptedException {
    var bytes = new ByteArrayOutputStream(8192);
    Result result = run(command, timeout, bytes);
    if (result.exitCode() != 0) throw new IOException(cleanError(result));
    return bytes.toByteArray();
  }

  private static Result run(List<String> command, Duration timeout, ByteArrayOutputStream binary)
      throws IOException, InterruptedException {
    Process process = new ProcessBuilder(command).redirectErrorStream(false).start();

    long pid = process.pid();
    ActiveProcess active =
        new ActiveProcess(pid, String.join(" ", command), System.currentTimeMillis());
    activeProcesses.put(pid, active);

    ByteArrayOutputStream stdout = binary != null ? binary : new ByteArrayOutputStream(2048);
    ByteArrayOutputStream stderr = new ByteArrayOutputStream(512);

    Thread stdoutThread =
        Thread.ofVirtual()
            .name("vibesindev-process-stdout")
            .start(() -> copy(process.getInputStream(), stdout));

    Thread stderrThread =
        Thread.ofVirtual()
            .name("vibesindev-process-stderr")
            .start(() -> copy(process.getErrorStream(), stderr));

    boolean finished = false;
    try {
      finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      destroyProcessTree(process);
      joinQuietly(stdoutThread, 1000);
      joinQuietly(stderrThread, 1000);
      Thread.currentThread().interrupt();
      throw e;
    } finally {
      activeProcesses.remove(process.pid());
    }

    if (!finished) {
      destroyProcessTree(process);
      stdoutThread.join(1000);
      stderrThread.join(1000);

      throw new IOException("Process timed out after " + timeout.toSeconds() + " seconds");
    }

    stdoutThread.join();
    stderrThread.join();

    return new Result(
        process.exitValue(),
        binary == null ? stdout.toString(StandardCharsets.UTF_8) : "",
        stderr.toString(StandardCharsets.UTF_8));
  }

  private static void copy(InputStream input, ByteArrayOutputStream output) {
    byte[] buffer = new byte[8192];
    int totalWritten = 0;
    try (input) {
      int read;
      while ((read = input.read(buffer)) != -1) {
        int remaining = MAX_OUTPUT_BYTES - totalWritten;
        if (remaining > 0) {
          int toWrite = Math.min(read, remaining);
          output.write(buffer, 0, toWrite);
          totalWritten += toWrite;
        }
        // Keep draining so the child process cannot block on a full OS pipe
      }
    } catch (IOException ignored) {
    }
  }

  private static void destroyProcessTree(Process process) {
    destroyHandleTree(process.toHandle());
    try {
      process.destroyForcibly();
    } catch (Exception ignored) {
    }
  }

  private static void destroyHandleTree(ProcessHandle handle) {
    try {
      handle.descendants().forEach(ProcessHandle::destroyForcibly);
    } catch (Exception ignored) {
    }
    try {
      handle.destroyForcibly();
    } catch (Exception ignored) {
    }
  }

  private static void joinQuietly(Thread thread, long millis) {
    try {
      thread.join(millis);
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    }
  }

  public static String cleanError(Result result) {
    String error = result.stderr();
    if (error == null || error.isBlank()) {
      error = result.stdout();
    }
    return (error == null || error.isBlank()) ? "unknown error" : error.strip();
  }

  public static <T> CompletableFuture<T> supplyCancellable(
      ExecutorService executor, Callable<T> action, String ioErrorMessage) {
    CompletableFuture<T> future = new CompletableFuture<>();
    Future<?> task =
        executor.submit(
            () -> {
              try {
                future.complete(action.call());
              } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                  Thread.currentThread().interrupt();
                }
                future.completeExceptionally(new RuntimeException(ioErrorMessage, e));
              } catch (Throwable t) {
                future.completeExceptionally(t);
              }
            });

    future.whenComplete(
        (res, ex) -> {
          if (ex instanceof CancellationException || future.isCancelled()) {
            task.cancel(true);
          }
        });
    return future;
  }

  public static void cancelProcessesContaining(String term) {
    if (term == null || term.isBlank()) return;
    for (ActiveProcess p : activeProcesses.values()) {
      if (p.command().contains(term)) {
        try {
          ProcessHandle.of(p.pid()).ifPresent(ProcessRunner::destroyHandleTree);
        } catch (Exception ignored) {
        }
      }
    }
  }
}
