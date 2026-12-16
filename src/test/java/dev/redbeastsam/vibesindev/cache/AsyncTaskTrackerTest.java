package dev.redbeastsam.vibesindev.cache;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AsyncTaskTrackerTest {
  @Test
  void serialTasksCompleteInSubmissionOrderEvenAfterFailure() throws Exception {
    AsyncTaskTracker tracker = new AsyncTaskTracker(() -> false);
    List<Integer> completed = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch release = new CountDownLatch(1);
    var first = tracker.submitSerial(() -> {
      try {
        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
      completed.add(1);
      throw new IllegalStateException("expected");
    });
    var second = tracker.submitSerial(() -> completed.add(2));
    release.countDown();
    assertThrows(java.util.concurrent.ExecutionException.class, first::get);
    second.get(5, TimeUnit.SECONDS);
    assertEquals(List.of(1, 2), completed);
  }
}
