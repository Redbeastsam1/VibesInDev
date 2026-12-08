package dev.redbeastsam.vibesindev.network;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import org.junit.jupiter.api.Test;

class MusicPayloadTest {

  private static RegistryFriendlyByteBuf newBuffer() {
    return new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
  }

  @Test
  void typeMatchesChannelIdentifier() {
    byte[] bytes = new byte[] {1, 2, 3};
    MusicPayload payload = new MusicPayload(bytes);

    assertEquals(MusicPayload.TYPE, payload.type());
    assertEquals("vibesindev", MusicPayload.ID.getNamespace());
    assertEquals("music", MusicPayload.ID.getPath());
  }

  @Test
  void codecRoundTripsPayload() {
    byte[] expected = new byte[] {4, 0, 127, (byte) 0x80, (byte) 0xFF};
    RegistryFriendlyByteBuf buf = newBuffer();
    try {
      MusicPayload.CODEC.encode(buf, new MusicPayload(expected));
      MusicPayload decoded = MusicPayload.CODEC.decode(buf);

      assertArrayEquals(expected, decoded.data());
      assertEquals(0, buf.readableBytes());
    } finally {
      buf.release();
    }
  }

  @Test
  void codecAcceptsMaxPayloadBoundary() {
    byte[] maxBytes = new byte[MusicPayload.MAX_PAYLOAD_BYTES];
    maxBytes[0] = 0x1A;
    maxBytes[maxBytes.length - 1] = 0x7F;

    RegistryFriendlyByteBuf buf = newBuffer();
    try {
      MusicPayload.CODEC.encode(buf, new MusicPayload(maxBytes));
      MusicPayload decoded = MusicPayload.CODEC.decode(buf);

      assertEquals(MusicPayload.MAX_PAYLOAD_BYTES, decoded.data().length);
      assertEquals(0x1A, decoded.data()[0]);
      assertEquals(0x7F, decoded.data()[decoded.data().length - 1]);
    } finally {
      buf.release();
    }
  }

  @Test
  void encodeRejectsNullEmptyAndOversizedPayloads() {
    RegistryFriendlyByteBuf buf = newBuffer();
    try {
      assertThrows(
          IllegalArgumentException.class,
          () -> MusicPayload.CODEC.encode(buf, new MusicPayload(null)));
      assertThrows(
          IllegalArgumentException.class,
          () -> MusicPayload.CODEC.encode(buf, new MusicPayload(new byte[0])));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              MusicPayload.CODEC.encode(
                  buf, new MusicPayload(new byte[MusicPayload.MAX_PAYLOAD_BYTES + 1])));
    } finally {
      buf.release();
    }
  }

  @Test
  void decodeRejectsEmptyAndOversizedBuffers() {
    RegistryFriendlyByteBuf emptyBuf = newBuffer();
    try {
      assertThrows(IllegalArgumentException.class, () -> MusicPayload.CODEC.decode(emptyBuf));
    } finally {
      emptyBuf.release();
    }

    RegistryFriendlyByteBuf oversizedBuf = newBuffer();
    try {
      oversizedBuf.writeBytes(new byte[MusicPayload.MAX_PAYLOAD_BYTES + 1]);
      assertThrows(IllegalArgumentException.class, () -> MusicPayload.CODEC.decode(oversizedBuf));
    } finally {
      oversizedBuf.release();
    }
  }
}
