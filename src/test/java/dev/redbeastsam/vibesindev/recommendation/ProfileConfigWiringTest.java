package dev.redbeastsam.vibesindev.recommendation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.network.MusicNetworkManager;
import dev.redbeastsam.vibesindev.spotify.SpotifyClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@SuppressWarnings("null")
public class ProfileConfigWiringTest {
  static class MutableClock extends Clock {
    private Instant currentInstant;
    private final ZoneId zoneId = ZoneId.of("UTC");

    MutableClock(Instant start) {
      this.currentInstant = start;
    }

    void advance(Duration duration) {
      this.currentInstant = this.currentInstant.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return zoneId;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return currentInstant;
    }
  }

  private Track makeTrack(String id, String title, String artist) {
    return new Track(id, title, artist, 180L, "http://example.com/audio.mp3");
  }

  @Test
  @DisplayName("RecommendationManager loads recommendations.artist-name-protect into ArtistNames")
  void testArtistNameProtectLoadedFromConfig() {
    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    YamlConfiguration config = new YamlConfiguration();
    config.set(
        "recommendations.artist-name-protect",
        List.of("Protected, Comma & Ampersand", "Protected, Comma & Ampersand"));
    when(plugin.getConfig()).thenReturn(config);

    RecommendationManager manager = new RecommendationManager(plugin);
    assertNotNull(manager);

    // Must preserve the full protected artist name without splitting on ',' or '&'
    assertFalse(
        ArtistNames.sameArtist("Protected, Comma & Ampersand", "Protected"),
        "Protected artist name from config must not split on separator");
    assertTrue(
        ArtistNames.sameArtist("Protected, Comma & Ampersand", "protected, comma & ampersand"));

    Set<String> tokens = ArtistNames.tokens("Protected, Comma & Ampersand feat. Guest Star");
    assertTrue(tokens.contains("protected, comma & ampersand"));
    assertTrue(tokens.contains("guest star"));

    // Repeated calls / reloadConfig must not introduce duplicates
    manager.reloadConfig();
    long count =
        ArtistNames.getProtectedNames().stream()
            .filter(n -> n.equals("protected, comma & ampersand"))
            .count();
    assertEquals(1L, count, "Protected names set must remain deduplicated");
  }

  @Test
  @DisplayName(
      "PlayerTasteProfile applies custom signals.* gains and monopoly.window from config")
  void testSignalsAndMonopolyWindowConfigWiring() {
    YamlConfiguration config = new YamlConfiguration();
    config.set("recommendations.signals.completion-gain", 0.15);
    config.set("recommendations.signals.playlist-add-gain", 0.50);
    config.set("recommendations.signals.like-gain", 0.60);
    config.set("recommendations.signals.artist-skip-penalty", 0.30);
    config.set("recommendations.signals.dislike-artist-factor", 0.40);
    config.set("recommendations.monopoly.window", 2);

    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    when(plugin.getConfig()).thenReturn(config);

    RecommendationManager manager = new RecommendationManager(plugin);
    PlayerTasteProfile profile = manager.getOrCreateProfile(UUID.randomUUID());

    // 1. Custom playlist-add-gain = 0.50 (from baseline 0.20 -> 0.20 + 0.50 * 0.80 = 0.60)
    Track tPlay = makeTrack("tp1", "Playlist Song", "Playlist Artist");
    profile.recordPlaylistAdd(tPlay);
    assertEquals(0.60, profile.getArtistAffinity("Playlist Artist"), 0.001);

    // 2. Custom like-gain = 0.60 (from baseline 0.20 -> 0.20 + 0.60 * 0.80 = 0.68)
    Track tLike = makeTrack("tl1", "Liked Song", "Liked Artist");
    profile.recordLike(tLike);
    assertEquals(0.68, profile.getArtistAffinity("Liked Artist"), 0.001);

    // 3. Custom dislike-artist-factor = 0.40 (0.68 * (1 - 0.40) = 0.408)
    profile.recordDislike(tLike);
    assertEquals(0.408, profile.getArtistAffinity("Liked Artist"), 0.001);

    // 4. Custom monopoly.window = 2: 3rd track evicts 1st track's artist
    profile.recordStart(makeTrack("m1", "S1", "Artist One"));
    profile.recordStart(makeTrack("m2", "S2", "Artist Two"));
    assertEquals(1, profile.getRecentArtistCount("Artist One"));
    profile.recordStart(makeTrack("m3", "S3", "Artist Three"));
    assertEquals(0, profile.getRecentArtistCount("Artist One"));
    assertEquals(1, profile.getRecentArtistCount("Artist Two"));
    assertEquals(1, profile.getRecentArtistCount("Artist Three"));
  }

  @Test
  @DisplayName("isFatigued and isDisliked honor the injected Clock")
  void testIsFatiguedAndIsDislikedHonorInjectedClock() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    PlayerTasteProfile profile = new PlayerTasteProfile(UUID.randomUUID(), clock);

    // 1. Dislike expires after 7 days on the injected clock
    Track disliked = makeTrack("d1", "Disliked Song", "Disliked Artist");
    profile.recordDislike(disliked);
    assertTrue(profile.isDisliked("d1"));
    assertTrue(profile.isFatigued(disliked, 20, 45 * 60_000L));

    // After 6 days, still disliked and fatigued
    clock.advance(Duration.ofDays(6));
    assertTrue(profile.isDisliked("d1"));
    assertTrue(profile.isFatigued(disliked, 20, 45 * 60_000L));

    // After 7 days + 1 second, dislike expires on the injected clock
    clock.advance(Duration.ofDays(1).plusSeconds(1));
    assertFalse(profile.isDisliked("d1"));
    assertFalse(profile.isFatigued(disliked, 20, 45 * 60_000L));

    // 2. Play fatigue time-based cooldown expires on injected clock once outside track window
    Track played = makeTrack("p1", "Played Song", "Played Artist");
    profile.recordStart(played);
    // Use cooldownTracks = 0 so only the 45-minute window is tested
    assertTrue(profile.isFatigued(played, 0, 45 * 60_000L));

    clock.advance(Duration.ofMinutes(44));
    assertTrue(profile.isFatigued(played, 0, 45 * 60_000L));

    clock.advance(Duration.ofMinutes(2));
    assertFalse(profile.isFatigued(played, 0, 45 * 60_000L));
  }

  @Test
  @DisplayName(
      "RecommendationManager wires spotify-familiar enabled, saved-tracks-limit, and refresh-hours")
  void testSpotifyFamiliarConfigWiring() {
    MutableClock clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
    UUID playerUuid = UUID.randomUUID();

    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    SpotifyClient spotify = mock(SpotifyClient.class);
    YamlConfiguration config = new YamlConfiguration();
    config.set("recommendations.spotify-familiar.enabled", true);
    config.set("recommendations.spotify-familiar.saved-tracks-limit", 42);
    config.set("recommendations.spotify-familiar.refresh-hours", 12);

    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.spotify()).thenReturn(spotify);
    when(spotify.hasUserAuthorization(playerUuid)).thenReturn(true);

    Track savedTrack = makeTrack("sp1", "Saved Track", "Saved Artist");
    when(spotify.fetchUserTopTracks(playerUuid, "short_term", 50))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    when(spotify.fetchUserTopTracks(playerUuid, "medium_term", 50))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    when(spotify.fetchUserSavedTracks(playerUuid, 42))
        .thenReturn(CompletableFuture.completedFuture(List.of(savedTrack)));
    when(spotify.fetchUserRecentlyPlayed(playerUuid, 50))
        .thenReturn(CompletableFuture.completedFuture(List.of()));

    RecommendationManager manager = new RecommendationManager(plugin, null, clock);
    assertTrue(manager.isSpotifyFamiliarEnabled());
    assertEquals(42, manager.getSpotifyFamiliarSavedTracksLimit());
    assertEquals(12, manager.getSpotifyFamiliarRefreshHours());

    // First refresh runs and passes saved-tracks-limit = 42
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(1)).fetchUserSavedTracks(playerUuid, 42);
    verify(cache, times(1)).savePlayerSpotifyTracks(playerUuid, "saved", List.of(savedTrack));

    // Within refresh-hours (6h < 12h), does NOT re-fetch
    clock.advance(Duration.ofHours(6));
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(1)).fetchUserSavedTracks(playerUuid, 42);

    // Past refresh-hours (another 6h -> 12h elapsed), refreshes again
    clock.advance(Duration.ofHours(6));
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(2)).fetchUserSavedTracks(playerUuid, 42);

    // When disabled, does not fetch even after refresh-hours
    config.set("recommendations.spotify-familiar.enabled", false);
    clock.advance(Duration.ofHours(24));
    manager.refreshSpotifyFamiliarIfNeeded(playerUuid).join();
    verify(spotify, times(2)).fetchUserSavedTracks(playerUuid, 42);
  }

  @Test
  @DisplayName("onPlayerQuit saves profile and evicts tasteProfiles and autoplayStates")
  void testOnPlayerQuitEvictsCachesAfterSave() {
    UUID playerUuid = UUID.randomUUID();

    VibesInDevPlugin plugin = mock(VibesInDevPlugin.class);
    TrackCache cache = mock(TrackCache.class);
    MusicNetworkManager network = mock(MusicNetworkManager.class);
    YamlConfiguration config = new YamlConfiguration();

    when(plugin.getConfig()).thenReturn(config);
    when(plugin.cache()).thenReturn(cache);
    when(plugin.network()).thenReturn(network);
    when(network.getAutoplay(playerUuid)).thenReturn(true);

    RecommendationManager manager = new RecommendationManager(plugin);
    PlayerTasteProfile firstProfile = manager.getOrCreateProfile(playerUuid);
    manager.setAutoplay(playerUuid, false);
    assertFalse(manager.isAutoplayEnabled(playerUuid));

    manager.onPlayerQuit(playerUuid);

    verify(cache, times(1))
        .saveTasteProfile(
            eq(playerUuid),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyLong(),
            anyString(),
            anyString(),
            anyDouble());

    // autoplayStates evicted -> falls back to network.getAutoplay(playerUuid) == true
    assertTrue(manager.isAutoplayEnabled(playerUuid));
    // tasteProfiles evicted -> getOrCreateProfile returns a fresh instance
    PlayerTasteProfile secondProfile = manager.getOrCreateProfile(playerUuid);
    assertNotSame(firstProfile, secondProfile);
  }
}
