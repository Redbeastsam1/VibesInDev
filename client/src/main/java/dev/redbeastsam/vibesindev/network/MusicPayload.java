package dev.redbeastsam.vibesindev.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

@SuppressWarnings("null")
public record MusicPayload(byte[] data) implements CustomPacketPayload {
  public static final int MAX_PAYLOAD_BYTES = 2 * 1024 * 1024;
  public static final Identifier ID = Identifier.fromNamespaceAndPath("vibesindev", "music");
  public static final Type<MusicPayload> TYPE = new Type<>(ID);

  public static final StreamCodec<RegistryFriendlyByteBuf, MusicPayload> CODEC =
      new StreamCodec<>() {
        @Override
        public MusicPayload decode(RegistryFriendlyByteBuf buf) {
          int readable = buf.readableBytes();
          if (readable <= 0 || readable > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                "Invalid MusicPayload size: " + readable + " bytes");
          }

          byte[] data = new byte[readable];
          buf.readBytes(data);

          return new MusicPayload(data);
        }

        @Override
        public void encode(RegistryFriendlyByteBuf buf, MusicPayload payload) {
          byte[] data = payload.data();
          if (data == null || data.length == 0 || data.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                "Invalid MusicPayload size for encode: " + (data == null ? -1 : data.length));
          }

          buf.writeBytes(data);
        }
      };

  @Override
  public Type<? extends CustomPacketPayload> type() {
    return TYPE;
  }
}
