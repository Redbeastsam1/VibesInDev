package dev.redbeastsam.vibesindev.mixin;

import dev.redbeastsam.vibesindev.audio.MusicAudioPlayer;
import net.minecraft.client.sounds.MusicManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MusicManager.class)
public class MusicManagerMixin {
  @Inject(method = "tick", at = @At("HEAD"))
  private void vibesindev$preventVanillaMusic(CallbackInfo ci) {
    if (MusicAudioPlayer.isPlaying() && !MusicAudioPlayer.isPaused()) {
      MusicManager musicManager = (MusicManager) (Object) this;

      musicManager.stopPlaying();
    }
  }
}
