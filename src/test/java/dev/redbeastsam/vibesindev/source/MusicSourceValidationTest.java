package dev.redbeastsam.vibesindev.source;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import dev.redbeastsam.vibesindev.audio.YtDlpManager;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient;
import org.junit.jupiter.api.Test;

public class MusicSourceValidationTest {

  private final YouTubeSource youTube = new YouTubeSource(mock(YtDlpManager.class));
  private final SoundCloudSource soundCloud = new SoundCloudSource(mock(YtDlpManager.class));
  private final SpotifySource spotify = new SpotifySource(mock(SpotifyClient.class));

  @Test
  void youTubeSourceAcceptsValidUrlsAndRejectsSpoofedOrMalformedInputs() {
    assertTrue(youTube.supports("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
    assertTrue(youTube.supports("https://youtube.com/watch?v=dQw4w9WgXcQ"));
    assertTrue(youTube.supports("https://m.youtube.com/watch?v=dQw4w9WgXcQ"));
    assertTrue(youTube.supports("https://music.youtube.com/watch?v=dQw4w9WgXcQ"));
    assertTrue(youTube.supports("https://youtu.be/dQw4w9WgXcQ"));
    assertTrue(youTube.supports("http://youtu.be/dQw4w9WgXcQ"));
    assertTrue(youTube.supports("  https://www.youtube.com/playlist?list=PL123  "));

    assertFalse(youTube.supports(null));
    assertFalse(youTube.supports(""));
    assertFalse(youTube.supports("   "));
    assertFalse(youTube.supports("not a url"));
    assertFalse(youTube.supports("https://[invalid-host"));
    assertFalse(youTube.supports("ftp://youtube.com/watch?v=dQw4w9WgXcQ"));
    assertFalse(youTube.supports("javascript:youtube.com/watch?v=1"));
    assertFalse(youTube.supports("https://evil.com/?next=youtube.com/watch?v=dQw4w9WgXcQ"));
    assertFalse(youTube.supports("https://notyoutube.com/watch?v=dQw4w9WgXcQ"));
    assertFalse(youTube.supports("https://youtube.com.evil.com/watch?v=dQw4w9WgXcQ"));
    assertFalse(youTube.supports("https://youtu.be.attacker.com/dQw4w9WgXcQ"));
    assertFalse(youTube.supports("https://youtube.com@evil.com/watch?v=dQw4w9WgXcQ"));
  }

  @Test
  void soundCloudSourceAcceptsValidUrlsAndRejectsSpoofedOrMalformedInputs() {
    assertTrue(soundCloud.supports("https://soundcloud.com/artist/track"));
    assertTrue(soundCloud.supports("https://m.soundcloud.com/artist/track"));
    assertTrue(soundCloud.supports("https://on.soundcloud.com/abc123"));
    assertTrue(soundCloud.supports("http://soundcloud.com/artist/sets/album"));

    assertFalse(soundCloud.supports(null));
    assertFalse(soundCloud.supports(""));
    assertFalse(soundCloud.supports("   "));
    assertFalse(soundCloud.supports("not a url"));
    assertFalse(soundCloud.supports("https://[invalid-host"));
    assertFalse(soundCloud.supports("ftp://soundcloud.com/artist/track"));
    assertFalse(soundCloud.supports("https://evil.com/soundcloud.com/artist/track"));
    assertFalse(soundCloud.supports("https://fakesoundcloud.com/artist/track"));
    assertFalse(soundCloud.supports("https://soundcloud.com.evil.com/artist/track"));
    assertFalse(soundCloud.supports("https://soundcloud.com@evil.com/artist/track"));
  }

  @Test
  void spotifySourceAcceptsValidUrlsAndUrisAndRejectsSpoofedInputs() {
    assertTrue(spotify.supports("https://open.spotify.com/track/4iV5W9uYEdYUVa79Axb7Rh"));
    assertTrue(spotify.supports("http://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"));
    assertTrue(spotify.supports("spotify:track:4iV5W9uYEdYUVa79Axb7Rh"));
    assertTrue(spotify.supports("  spotify:album:12345  "));

    assertFalse(spotify.supports(null));
    assertFalse(spotify.supports(""));
    assertFalse(spotify.supports("   "));
    assertFalse(spotify.supports("not a url"));
    assertFalse(spotify.supports("https://[invalid-host"));
    assertFalse(spotify.supports("ftp://open.spotify.com/track/123"));
    assertFalse(spotify.supports("https://evil.com/open.spotify.com/track/123"));
    assertFalse(spotify.supports("https://fakeopen.spotify.com/track/123"));
    assertFalse(spotify.supports("https://open.spotify.com.evil.com/track/123"));
    assertFalse(spotify.supports("https://open.spotify.com@evil.com/track/123"));
    assertFalse(spotify.supports("https://evil.com/?spotify:track:123"));
  }
}
