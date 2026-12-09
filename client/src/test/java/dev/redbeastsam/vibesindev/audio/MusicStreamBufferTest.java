package dev.redbeastsam.vibesindev.audio;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MusicStreamBufferTest {

  @AfterEach
  void tearDown() {
    MusicStreamBuffer.stopCurrent();
  }

  @Test
  void beginInitializesSessionAndReplacesPreviousSession() {
    UUID firstId = UUID.randomUUID();
    MusicStreamBuffer.begin(firstId, 100L, "First Track", "Artist A");

    MusicStreamBuffer.StreamSession first = MusicStreamBuffer.current();
    assertNotNull(first);
    assertEquals(firstId, first.streamId());
    assertEquals(100L, first.totalBytes());
    assertEquals("First Track", first.title());
    assertEquals("Artist A", first.artist());

    UUID secondId = UUID.randomUUID();
    MusicStreamBuffer.begin(secondId, 200L, "Second Track", "Artist B");

    MusicStreamBuffer.StreamSession second = MusicStreamBuffer.current();
    assertNotNull(second);
    assertEquals(secondId, second.streamId());
    assertEquals(0L, second.receivedBytes());
    assertFalse(MusicStreamBuffer.append(firstId, 0, new byte[] {1}, 0, 1));
  }

  @Test
  void appendValidSequenceAndReadFullStreamToEof() throws IOException {
    UUID streamId = UUID.randomUUID();
    byte[] part0 = "hello ".getBytes(StandardCharsets.UTF_8);
    byte[] paddedPart1 = "xxworld!!yy".getBytes(StandardCharsets.UTF_8);
    byte[] expected = "hello world!!".getBytes(StandardCharsets.UTF_8);

    MusicStreamBuffer.begin(streamId, expected.length, "Test Song", "Tester");
    assertTrue(MusicStreamBuffer.append(streamId, 0, part0, 0, part0.length));
    assertTrue(MusicStreamBuffer.append(streamId, 1, paddedPart1, 2, 7));

    assertEquals(expected.length, MusicStreamBuffer.receivedBytes());
    assertTrue(MusicStreamBuffer.hasBufferedAtLeast(expected.length));
    assertFalse(MusicStreamBuffer.hasBufferedAtLeast(expected.length + 1));
    assertFalse(MusicStreamBuffer.isFinished());

    MusicStreamBuffer.end(streamId);
    assertTrue(MusicStreamBuffer.isFinished());

    try (MusicStreamBuffer.StreamInputStream in = MusicStreamBuffer.openInputStream()) {
      assertNotNull(in);
      assertFalse(in.isEof());

      byte[] actual = in.readAllBytes();
      assertArrayEquals(expected, actual);
      assertTrue(in.isEof());
      assertEquals(-1, in.read());
    }
  }

  @Test
  void appendRejectsInvalidBoundsAndUnknownStreamWithoutClosingActiveStream() {
    UUID streamId = UUID.randomUUID();
    UUID otherId = UUID.randomUUID();
    byte[] chunk = new byte[] {10, 20, 30, 40};

    assertFalse(MusicStreamBuffer.append(streamId, 0, chunk, 0, chunk.length));

    MusicStreamBuffer.begin(streamId, 4L, "Bounds", "Tester");

    assertFalse(MusicStreamBuffer.append(otherId, 0, chunk, 0, chunk.length));
    assertFalse(MusicStreamBuffer.append(streamId, 0, null, 0, 1));
    assertFalse(MusicStreamBuffer.append(streamId, 0, chunk, -1, 1));
    assertFalse(MusicStreamBuffer.append(streamId, 0, chunk, 0, 0));
    assertFalse(MusicStreamBuffer.append(streamId, 0, chunk, 0, -2));
    assertFalse(MusicStreamBuffer.append(streamId, 0, chunk, 2, 3));

    assertTrue(MusicStreamBuffer.append(streamId, 0, chunk, 0, chunk.length));
    assertEquals(4L, MusicStreamBuffer.receivedBytes());
  }

  @Test
  void appendOutOfOrderClosesStreamAndRejectsFurtherAppends() throws IOException {
    UUID streamId = UUID.randomUUID();
    byte[] chunk = new byte[] {1, 2, 3};

    MusicStreamBuffer.begin(streamId, 9L, "Order", "Tester");
    assertTrue(MusicStreamBuffer.append(streamId, 0, chunk, 0, chunk.length));

    try (MusicStreamBuffer.StreamInputStream in = MusicStreamBuffer.openInputStream()) {
      assertNotNull(in);

      assertFalse(MusicStreamBuffer.append(streamId, 2, chunk, 0, chunk.length));
      assertTrue(MusicStreamBuffer.isFinished());
      assertNull(MusicStreamBuffer.openInputStream());
      assertFalse(MusicStreamBuffer.append(streamId, 1, chunk, 0, chunk.length));
      assertEquals(-1, in.read());
    }
  }

  @Test
  void appendAfterEndIsRejected() {
    UUID streamId = UUID.randomUUID();
    byte[] chunk = new byte[] {4, 5, 6};

    MusicStreamBuffer.begin(streamId, 3L, "Ended", "Tester");
    assertTrue(MusicStreamBuffer.append(streamId, 0, chunk, 0, chunk.length));
    MusicStreamBuffer.end(streamId);

    assertFalse(MusicStreamBuffer.append(streamId, 1, chunk, 0, chunk.length));
    assertEquals(3L, MusicStreamBuffer.receivedBytes());
  }

  @Test
  void stopClosesSessionAndWakesStreamToEof() throws IOException {
    UUID streamId = UUID.randomUUID();
    byte[] chunk = new byte[] {7, 8};

    MusicStreamBuffer.begin(streamId, 10L, "Stop Test", "Tester");
    assertTrue(MusicStreamBuffer.append(streamId, 0, chunk, 0, chunk.length));

    try (MusicStreamBuffer.StreamInputStream in = MusicStreamBuffer.openInputStream()) {
      assertNotNull(in);

      // Mismatched streamId should not stop the active stream.
      MusicStreamBuffer.stop(UUID.randomUUID());
      assertNotNull(MusicStreamBuffer.current());

      MusicStreamBuffer.stop(streamId);
      assertNull(MusicStreamBuffer.current());
      assertNull(MusicStreamBuffer.openInputStream());
      assertTrue(MusicStreamBuffer.isFinished());
      assertFalse(MusicStreamBuffer.hasReadyAudio(1L));
      assertFalse(in.isEof());
      assertEquals(-1, in.read());
    }
  }

  @Test
  void hasReadyAudioReturnsTrueForShortStreamOnceEnded() {
    UUID streamId = UUID.randomUUID();
    byte[] shortChunk = new byte[128];

    MusicStreamBuffer.begin(streamId, shortChunk.length, "Short Track", "Tester");
    assertFalse(MusicStreamBuffer.hasReadyAudio(256L * 1024L));

    assertTrue(MusicStreamBuffer.append(streamId, 0, shortChunk, 0, shortChunk.length));
    assertFalse(MusicStreamBuffer.hasReadyAudio(256L * 1024L));

    MusicStreamBuffer.end(streamId);
    assertTrue(MusicStreamBuffer.hasReadyAudio(256L * 1024L));
  }

  @Test
  void sequenceErrorCloseLeavesIsEofFalseUnlikeNaturalEnd() throws IOException {
    UUID errorStreamId = UUID.randomUUID();
    byte[] chunk = new byte[] {1, 2, 3};

    MusicStreamBuffer.begin(errorStreamId, 9L, "Sequence Error", "Tester");
    assertTrue(MusicStreamBuffer.append(errorStreamId, 0, chunk, 0, chunk.length));

    try (MusicStreamBuffer.StreamInputStream in = MusicStreamBuffer.openInputStream()) {
      assertNotNull(in);
      assertEquals(3, in.read(new byte[3], 0, 3));

      // Out-of-order sequence triggers abort/close, NOT natural end.
      assertFalse(MusicStreamBuffer.append(errorStreamId, 2, chunk, 0, chunk.length));
      assertEquals(-1, in.read());
      assertFalse(in.isEof());
    }

    UUID naturalStreamId = UUID.randomUUID();
    MusicStreamBuffer.begin(naturalStreamId, chunk.length, "Natural End", "Tester");
    assertTrue(MusicStreamBuffer.append(naturalStreamId, 0, chunk, 0, chunk.length));
    MusicStreamBuffer.end(naturalStreamId);

    try (MusicStreamBuffer.StreamInputStream in = MusicStreamBuffer.openInputStream()) {
      assertNotNull(in);
      assertArrayEquals(chunk, in.readAllBytes());
      assertTrue(in.isEof());
    }
  }
}
