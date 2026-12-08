package dev.redbeastsam.vibesindev.util;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

public class ProcessRunnerTest {

  @Test
  void timeoutThrowsIoExceptionWithoutSettingInterruptFlag() {
    Thread.interrupted(); // clear prior interrupt state if any
    IOException thrown =
        assertThrows(
            IOException.class,
            () -> ProcessRunner.run(List.of("sh", "-c", "sleep 30"), Duration.ofMillis(200)));

    assertTrue(thrown.getMessage().contains("timed out"));
    assertFalse(Thread.currentThread().isInterrupted());
  }

  @Test
  void interruptionRestoresInterruptStatus() throws InterruptedException {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    AtomicBoolean interruptedAfterCatch = new AtomicBoolean(false);

    Thread worker =
        new Thread(
            () -> {
              try {
                ProcessRunner.run(List.of("sh", "-c", "sleep 30"), Duration.ofSeconds(10));
              } catch (InterruptedException e) {
                interruptedAfterCatch.set(Thread.currentThread().isInterrupted());
                thrown.set(e);
              } catch (Throwable t) {
                thrown.set(t);
              }
            });

    worker.start();
    Thread.sleep(150);
    worker.interrupt();
    worker.join(5000);

    assertFalse(worker.isAlive(), "Worker should finish promptly after interruption");
    assertInstanceOf(InterruptedException.class, thrown.get());
    assertTrue(
        interruptedAfterCatch.get(),
        "Thread interrupt flag must be restored when ProcessRunner throws InterruptedException");
  }

  @Test
  void outputIsCappedPerStreamWithoutDeadlocking() throws IOException, InterruptedException {
    // Emit 5 MiB to stdout and 5 MiB to stderr (exceeds 4 MiB cap per stream)
    int fiveMiB = 5 * 1024 * 1024;
    String script =
        "yes A | head -c " + fiveMiB + "; yes B | head -c " + fiveMiB + " >&2";

    ProcessRunner.Result result =
        ProcessRunner.run(List.of("sh", "-c", script), Duration.ofSeconds(15));

    assertEquals(0, result.exitCode());
    assertEquals(
        ProcessRunner.MAX_OUTPUT_BYTES,
        result.stdout().getBytes(StandardCharsets.UTF_8).length);
    assertEquals(
        ProcessRunner.MAX_OUTPUT_BYTES,
        result.stderr().getBytes(StandardCharsets.UTF_8).length);
  }
}
