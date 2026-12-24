# How VibesInDev chooses the next song

**Recommendation Engine v2 • Phase 7 • Engineering and evaluation report**

This describes the scorer in VibesInDev v1.0.8. Defaults refer to [the bundled configuration](../src/main/resources/config.yml). Installed servers may retain earlier settings. The [replay report](phase-7-evaluation.md) contains the before-and-after results, sample sizes, failures and limitations.

## Reading guide

1. [From playback to a recommendation](#1-from-playback-to-a-recommendation)
2. [Where the songs come from](#2-where-the-songs-come-from)
3. [Identity, eligibility and relaxation](#3-identity-eligibility-and-relaxation)
4. [Learning a listener's preferences](#4-learning-a-listeners-preferences)
5. [Station memory and unfamiliar artists](#5-station-memory-and-unfamiliar-artists)
6. [Choosing a mode and scoring a candidate](#6-choosing-a-mode-and-scoring-a-candidate)
7. [Measuring sound and comparing transitions](#7-measuring-sound-and-comparing-transitions)
8. [Diversity, station energy and the final draw](#8-diversity-station-energy-and-the-final-draw)
9. [Party listening and gameplay](#9-party-listening-and-gameplay)
10. [Telemetry and the learned model](#10-telemetry-and-the-learned-model)
11. [Worked example and operational checks](#11-worked-example-and-operational-checks)

## 1. From playback to a recommendation

The system has three different decisions to make. **Retrieval** determines which tracks it can consider. **Ranking** compares their suitability. **Sampling** gives several competitive songs a real chance to play. Excellent ranking cannot rescue a song that no provider returned. Conversely, the highest raw score can lose to a slightly weaker match from a fresh artist.

A **station** is the musical direction established by a manual selection. The **origin** is that selection. The **current track** is the song playing or just finished. In code, many methods call this current track `seed`. After several autoplay songs, these two references serve different purposes. The current track determines whether the transition sounds abrupt. The origin helps prevent a chain of individually reasonable choices from moving to a completely different place.

```text
Manual playback starts ──► station origin and listener history
                                      │
Queue has priority ───► need autoplay? ──► parallel retrieval
                                                │
                             station results + recent radio lists
                                                │
                              eligibility and mode selection
                                                │
                      weighted score, learned blend, local sound
                                                │
                            diversity and station energy balance
                                                │
                           sample one song + up to two backups
                                                │
                        playback outcome ──► profile and session
```

- [MusicPlaybackManager](../src/main/java/dev/redbeastsam/vibesindev/playback/MusicPlaybackManager.java) checks for queued tracks and preloading. With preloading enabled, the default threshold is 15% of the current track remaining. A ranked list may be prepared before the current song completes. Preloading a candidate does not count as hearing it.
- [RecommendationManager](../src/main/java/dev/redbeastsam/vibesindev/recommendation/RecommendationManager.java) resolves individual or party state, samples gameplay context and asks the engine for a ranked list. A manual playback start sets the station. Autoplay keeps the existing origin. Active picks are linked by track ID to outcomes so a later manual track cannot accidentally label a previous recommendation.
- [RecommendationEngine](../src/main/java/dev/redbeastsam/vibesindev/recommendation/RecommendationEngine.java) gathers provider results, adds retained station metadata, scores candidates and samples a winner. It returns up to three distinct IDs. The first is the draw. Backups follow the diversity ranking, skipping the winner. A backup is not another independent random draw.
- The engine can work without a linked Spotify profile. When no seed exists, the standard path tries a popular eligible server track as a starting reference where available. Exhausted retrieval or an empty ranking can fall back to server history. Ordinary seeded ranking does not automatically mix trending songs into each pool.

**Notation.** Throughout this report, `clip(x,a,b) = min(b,max(a,x))` and `clip01(x) = clip(x,0,1)`. An absent feature is distinct from a measured mismatch. Scores are relative ranking signals. Only the final probability calculation describes how often a choice should win under fixed conditions.

## 2. Where the songs come from

| Candidate source | Retrieval and limits | Main risk |
|---|---|---|
| Current radio | Resolve the current YouTube ID directly or by artist and title. Read the related list, keep the originating ID and zero-based rank. Default radio limit 20, configurable from 1 to 40. | The provider can return unrelated uploads or many songs by one artist. |
| Artist catalog | Up to three local tracks from the same artist and two each from up to three related artists with results. Add Spotify artist top tracks when configured, supported and the ID is known. | The catalog favors already cached artists. |
| Related-artist discovery | Draw an artist from the relationship graph or co-listening fallback and issue an artist search for up to five results. | An alias, side project or popular collaborator can span styles. |
| Genre discovery | Sample up to three tags without replacement. Spotify genre search defaults to 12 songs per tag. The alternative YouTube search uses at most six per tag. | A broad artist genre can misdescribe an individual track. |
| Server collaborative | Query up to five co-played artists and up to two locally available tracks per artist. | Small audiences produce noisy overlaps. |
| Familiar | Pool custom playlists, up to 50 liked tracks, up to 50 most-played tracks over 90 days and up to 100 cached Spotify tracks per listener. Preselect up to 15 in total by default. | A playlist addition can reflect a one-time occasion. |
| Trending fallback | Read the ten highest play counts, break ties by recency, apply eligibility and return up to three with scores 0.50, 0.45 and 0.40. | Popularity may depart from the chosen style. |

### Retrieval mathematics

The [recommendation database queries](../src/main/java/dev/redbeastsam/vibesindev/cache/RecommendationDao.java) use distinct listener–artist pairs for collaborative discovery. Non-skipped rows with a completed or legacy null outcome count. If the current artist has audience A and another artist has audience B, the ordering key is

```text
overlapScore(B | A) = |A ∩ B|² / |B|
                    = |A| × cosine(binaryAudienceA, binaryAudienceB)²
```

With A fixed, the extra factor is constant. An artist with four shared listeners out of eight scores 2. An artist with six shared out of 60 scores 0.6. This favors concentrated overlap. Ties favor more shared listeners, then artist name. The query provides a ranking. Its magnitude is not inserted directly into the final score.

A connected artist with relationship strength s and r recent plays has draw weight `min(1,s)/(1+3r)`. Invalid, nonpositive and same-artist links are excluded. Local catalog retrieval tries the strongest connections first. If no connection reaches 0.5, co-play artists can also enter the discovery draw. Co-play fallback uses `s = 1/(rank starting at 1)`. For each genre with positive mass p, the search weight is `p^(1/Tg)`. Normalize the remaining weights after each draw. The default genre temperature Tg is 1. Nonpositive temperature chooses the highest masses deterministically. This temperature controls what is searched, separately from the final song temperature.

The familiar preselection score is `U[0,0.15) + 0.35 I(same artist) + 0.35 affinity + 0.30 positive seed genre cosine`. Random jitter rotates close choices before the familiar cap. This score is discarded when the final ranker evaluates the candidate.

### Runtime limits and missing providers

The default provider pool has four workers, 32 queued tasks and two concurrent permits per gated provider. Retrieval normally allows three seconds per stream and six seconds overall. The combined artist and genre lookup takes a slightly shorter internal budget, `max(50 ms, stream timeout − 100 ms)`, to return partial results. These are retrieval deadlines. They do not bound subsequent playback preparation or every local database operation. Failed streams contribute empty lists. The engine can reuse station suggestions even when fresh streams are empty.

The candidate cap is 120 by default. Oversized lists are interleaved by source, one item per bucket at a time. A cap is also applied after adding historical candidates. Duplicate IDs are evaluated at most once per relaxation pass, so the first retained source can matter. The YouTube discovery search cache is bounded at 200 entries with a 30-minute lifetime.

[GenreResolver](../src/main/java/dev/redbeastsam/vibesindev/recommendation/GenreResolver.java) warms metadata in the background. It uses cached lookups during scoring, a per-request artist map, a memory limit of 5,000 entries and up to eight concurrent warm operations. Positive entries expire after 30 days, unresolved artists after seven days and error entries after one minute. [ArtistLineageEnricher](../src/main/java/dev/redbeastsam/vibesindev/recommendation/ArtistLineageEnricher.java) can add external relationships where configured. The Phase 7 path adds no provider calls.

## 3. Identity, eligibility and relaxation

[ArtistNames](../src/main/java/dev/redbeastsam/vibesindev/recommendation/ArtistNames.java) applies Unicode decomposition, removes combining marks, lowercases, collapses whitespace and strips common channel suffixes. It keeps the full credit and splits collaboration credits while protecting names containing separators. A shared token can count as the same artist. The new link between two different songs on successive radio lists requires the full normalized credit. This stricter rule prevents a featured name alone from creating that link.

[RecordingIdentity](../src/main/java/dev/redbeastsam/vibesindev/recommendation/RecordingIdentity.java) distinguishes uploads and compositions. Equal IDs match immediately. Otherwise the recording test requires matching artists, equal nonempty recording keys and, if both durations are known, a difference of at most 15 seconds. The broader composition test can group alternate versions with compatible credits. Covers by unrelated artists may escape this test. A metadata comparison cannot prove that two audio files contain the same performance.

[CandidateFilter](../src/main/java/dev/redbeastsam/vibesindev/recommendation/CandidateFilter.java) rejects missing titles and patterns such as full albums, tutorials, loops, playlists, karaoke and standalone “mix”. Legitimate songs with those words can be lost. Unknown duration is allowed only for Familiar and artist-top candidates. Known duration normally has to fall between 60 and 600 seconds inclusive. Dislikes, custom cooldowns, current-song duplicates and original-station duplicates stay protected on the normal ranking path.

| Level | Last plays | Elapsed time | Artist multiplier | Duration |
|---|---:|---:|---|---|
| 0 | 20 | 45 min | Active | 60–600 s |
| 1 | 20 | 22.5 min | Active | 60–600 s |
| 2 | 10 | 15 min | Active | 60–600 s |
| 3 | 5 | 5 min | Ignored | 60–600 s |
| 4 | 5 | 5 min | Ignored | 30–900 s |

A matching play inside **either** window blocks the song. The table uses bundled defaults. Later levels cap the configured windows, level 1 halves the time, and level 4 scales duration by 0.5 and 1.5. Each pass starts over. The normal path stops at three eligible tracks or the configured maximum, and only tries level 4 if earlier passes yielded none. Trending has its own loop and can reach level 4 with fewer than three. A skip cooldown or active dislike is checked independently of those windows.

Quality starts at 1. A Topic or VEVO suffix adds 0.1 before clamping. Otherwise a configured case-insensitive channel substring match subtracts 0.3. A version type that differs from the seed halves the result, then quality is clipped to [0.05,1]. The default official-channel bonus alone therefore saturates at 1. Despite the configuration comment about regexes, the implementation checks substrings. Version groups include live sessions, acoustic or stripped, covers, remixes, instrumental, sped-up or nightcore, slowed, and 8D. A studio seed can suppress alternate versions when at least three credible choices have quality ≥ 0.8 and current-radio or sufficient genre support.

## 4. Learning a listener's preferences

[PlayerTasteProfile](../src/main/java/dev/redbeastsam/vibesindev/recommendation/PlayerTasteProfile.java) separates a play start from the final outcome. A start contributes to fatigue, the recent-artist window and play count. A start alone earns no positive artist affinity. The recent history is bounded to 50 starts, the completed list to 50 tracks and the default artist window for the monopoly penalty to four starts.

### Feedback, gain and decay

For positive evidence the stored artist value a follows

```text
a' = clip(a + g(1 − a), 0.01, 1)
a_n = 1 − (1 − a_0)(1 − g)^n   for n repeated equal gains without clipping
```

An unseen artist with no applicable match yields zero at lookup. The first positive update initializes the stored value at 0.20 before applying the gain. These are two different stages. One completion yields 0.264. A subsequent like yields 0.448. As affinity approaches 1, each equally weighted event adds less.

| Event | Default action |
|---|---|
| Completion | Gain 0.08. Add the track to completions and distribute completion mass across its cached genres when available. |
| Repeat or requeue outcome | Twice the completion gain, 0.16. |
| Playlist addition | Gain 0.20. |
| Like | Gain 0.25. Clear the ID dislike and applicable track and composition cooldowns. Ordinary fatigue can still apply. |
| Early skip | Cool down the track and composition for 24 hours. A second early skip of the normalized artist within 24 hours multiplies existing affinity by 0.90. Further early skips inside that moving window can repeat the penalty. |
| Other skip below 50% but at least 10% | Six-hour cooldown. At or above 50% a late skip is neutral in the profile. |
| Explicit dislike | Seven-day ID and composition suppression. Existing artist affinity is multiplied by 0.85. |
| Manual stop, disconnect or unknown attention | Ignored for artist preference updates. |

The playback skip classifier first counts a known fraction of at least 80% as completed. Otherwise less than 30 seconds **or** less than 10% is early. Remaining skips are late. An early skip can therefore occur above 10% on short tracks. A negative artist update has a floor of 0.01 and does not create an affinity for a previously unknown artist.

At lookup, positive stored affinity is discounted using `max(0.02, a × 2^(−ageDays/H))`, with default half-life H = 30 days. Zero remains zero. Age uses the artist update timestamp, with sync time or the current clock as a fallback. This is evaluated on a cache miss. The raw stored value, rather than the displayed decayed value, is the input to a later gain. Treat half-life as a recency adjustment, not an exact continuously updated state.

Artist lookup first tries an exact normalized key, then the best matching credit through an inverted token index. Credit overlap scales a collaborator by 0.8. Failing those, a related artist with strength s contributes `decayedAffinity × min(1.25s, 0.5 + 0.25s)`, taking the strongest link. A configured or learned link is a hint about taste. It does not establish that two recordings sound alike.

Saved profiles retain fractional relationship strengths. A list of names in the old format still loads with weight 1 for each name. A weighted entry maps names to strengths. The original strengths of legacy names cannot be reconstructed. Invalid, nonfinite or nonpositive strengths provide no evidence.

### Spotify and genre arithmetic

When Spotify tastes are available, short-term artists use maximum weight 1 and medium-term artists 0.7. Rank r among n names contributes `maxWeight × [1 − 0.5(r−1)/n]`. The larger value wins when an artist occurs more than once. Spotify genre mass can be cleared and rebuilt independently of local listening. The default familiar import limit is 100 saved tracks with a 24-hour refresh interval.

For a genre update of weight w and k cleaned tags, add w/k per tag. The long-term distribution combines decayed local mass and decayed Spotify mass. Local age uses per-tag timestamps and Spotify age uses sync time. Divide by total positive mass to get a distribution P. Scaling a whole vector by a constant does not change cosine similarity.

For a set of distinct, cleaned candidate tags C and a reference vector v,

```text
cos(C,v) = Σ[g in C] v_g / (sqrt(|C|) × sqrt(Σ v_g²))
```

An empty input yields the missing sentinel −1. Two known, disjoint tag sets yield zero. If the reference is already unit length the second square root is omitted. This is exact cleaned-tag overlap. Acoustic similarity, synonyms and membership of a broader genre are not inferred by this equation.

The session keeps up to eight completed tracks. At index j from newest to oldest, distribute `0.70^j / numberOfTags` to each tag and normalize the accumulated vector to Euclidean length 1. A completion without tags still advances j. Manual playback resets station and transition history boundaries. It does not erase the listener profile or the entire rolling genre centroid.

## 5. Station memory and unfamiliar artists

[SessionContext](../src/main/java/dev/redbeastsam/vibesindev/recommendation/SessionContext.java) retains the original selection separately from rolling history. All station memory concerns metadata. It is session-local and bounded.

1. The first nonempty radio list for the chosen track supplies at most 40 original candidates. The first half, rounded up by list size, is identified by provider position. The rest remain usable.
2. Up to three recent radio lists support a link between consecutive songs. Only the most recent different completed track can supply the previous list. That list must actually contain the current song ID. A skip clears this connection. Skipping the origin early also clears the active station.
3. When a direct neighbor of the origin completes, keep up to 40 of its radio results. Retain at most eight such distinct neighbor lists. An outside candidate receives one vote per list, even if repeated inside it. Three votes qualify it. Exclude the origin and original-list tracks and keep up to 16 discoveries by vote count. A detour cannot recursively establish an unrelated station this way.
4. Fresh provider metadata takes priority for duplicate IDs. Historical results fill missing choices. With a saved station the live radio request stays on the current song. Without that connection the session can use the current seed 70% of the time and one of up to two previous different completions otherwise. Cold-start radio stays on the supplied song.

### What counts as support for the original direction

The station link L uses the first matching case in this order.

| Evidence | L |
|---|---:|
| Primary original track | 1.00 |
| Discovery with enough independent neighbor votes | 0.95 |
| Full artist credit of the origin or a primary result | 0.75 |
| Remaining original track | 0.60 |
| No link | 0 |

When station genre cosine G₀ exists, station match S is `max(G₀, 0.5 L)`. Without that cosine, use L if positive, otherwise mark the match missing. This distinction keeps an explicit genre mismatch from being treated like a lack of metadata.

If S is missing, the same recording ID appearing on both the current and linked prior radio lists can receive 0.60. A different song by the same unfamiliar artist is weaker evidence. The full normalized credit must appear on the prior list, differ from the current artist and have neither a recent occurrence nor affinity of 0.20 or higher. Blank and unknown credits are ignored. The new song must be on the current list.

A known zero current-song genre match blocks this inference. A current-song cosine of at least 0.40 or a session cosine of at least 0.50 confirms the connection and gives S = 0.55. Otherwise, a positive current-song match or the absence of an explicit session mismatch allows only a small score bonus. Existing station evidence takes precedence. No synthetic like, genre, audio measurement or persistent artist relationship is created.

An artist association is weaker than hearing a specific song on both lists. It can be wrong, especially with noisy provider recommendations. The evaluation therefore includes a deliberately misleading prior list. The artist test isolates this one rule. It does not estimate how often providers produce reliable evidence.

### Continuity

The session continuity function uses an available-weight mean, followed by a skip penalty.

| Component | Weight | Value |
|---|---:|---|
| Session genre | 0.50 | Cosine against the eight-completion centroid, omitted when missing |
| Current artist relationship | 0.25 | Same artist 1, linked 0.75 × clip01(strength), otherwise 0 |
| Current song's radio | 0.15 | 1 for a verified originating ID, otherwise 0 |
| Era | 0.10 | `max(0,1 − abs(candidateYear − recentYear)/20)` when both exist |
| Station | 0.35 | S when available |

The era reference is the most recent completion with a usable year. The implementation extracts the last matching year from title text in the 1950–2029 pattern. A remaster year can be misleading. Artist and radio terms contribute their weights even when their values are zero. When the session object is absent the fallback continuity is 0.40, or 0.85 for the same artist, 0.75 for verified radio, or 0.70 for server collaborative in precedence order when there is a seed.

For a new artist with only current-radio support and no usable genres or year, continuity is `0.15 / 0.40 = 0.375`. Artist overlap alone leaves this below the Explore threshold of 0.45. The small score bonus applies only after mode eligibility. Even a confirmed link at 0.55 falls short of the 0.70 required to force a return to the station.

Up to six early skips are remembered. For the first matching artist at skip index j, with h completions since the skip, the penalty is `0.35 × 0.75^(j+h)`. The skipped-genre vector uses weights `0.70^j × 0.75^h` distributed over tags and normalized to unit length. At cosine c ≥ 0.25 its penalty is `0.30 × c × 0.75^hLatest`, where hLatest counts completions since the newest tagged skip. Subtract the sum capped at 0.60 and clip continuity to [0,1].

## 6. Choosing a mode and scoring a candidate

A profile is cold while it has fewer than five plays and no Spotify genre mass. A warm party member can take the blend out of cold start. A cold listener with a supplied seed uses Similar. Explore needs a warm profile and at least three session completions. If there is no session, profile completions are the fallback count.

| Mode | Default draw weight | Genre | Artist | Continuity | Familiarity | Quality | Novelty |
|---|---:|---:|---:|---:|---:|---:|---:|
| Familiar | 0.30 | 0.10 | 0.25 | 0.15 | 0.40 | 0.10 | 0.00 |
| Similar | 0.50 | 0.30 | 0.20 | 0.25 | 0.05 | 0.10 | 0.10 |
| Explore | 0.20 | 0.20 | 0.05 | 0.25 | 0.00 | 0.15 | 0.35 |

Sample in proportion to allowed nonnegative mode weights. If all are zero, use Similar. With adaptive exploration enabled, the profile ratio replaces the Explore weight and the remaining mass is split in the configured Familiar to Similar ratio. After at least ten counted Explore outcomes, completions increment the ratio by 0.01 and early skips decrement it by 0.01. The configured bounds default to 0.05–0.40. Discovery also occurs in Similar mode. An Explore draw does not guarantee a completely new artist.

**Eligibility by mode.** Familiar requires the Familiar source. Similar accepts artist affinity ≥ 0.20, genre cosine ≥ 0.40, or a genre-search, radio, collaborative or discovery source. Explore requires artist affinity < 0.20, continuity ≥ 0.45 and no recent artist occurrence. Empty Familiar or Explore pools fall back to Similar, which can use the full eligible list if needed.

**Returning after a detour.** When the current song is outside the primary station set and the effective mode is not Familiar, the engine looks for S ≥ 0.70 and quality ≥ 0.80. It narrows to these choices only if at least two distinct known artist credits qualify. In Similar, two credible different-artist alternatives can also suppress repeating the current artist. This rule checks source support, quality and available style evidence. Sparse stations retain more flexibility.

### Six inputs and their interactions

1. **Genre.** Blend the current-song cosine with the listener cosine. The current-song weight is 0.85 for a cold profile and 0.55 otherwise. Use the available one alone if needed. When original station genre exists, mix 45% original and 55% of this result, or use the original alone if necessary.
2. **Artist.** Use decayed direct, collaborative-credit or relationship affinity. The no-profile fallback is 0.20.
3. **Continuity.** Use the session calculation above, including skips.
4. **Familiarity.** First applicable value wins. Liked 1.00, previously completed 0.90, cached Spotify match 0.80, affinity ≥ 0.50 gives 0.70, personal genre cosine ≥ 0.20 or Familiar source gives 0.40, otherwise zero. Matching the seed genre alone does not prove familiarity. Keys use ID or composition and artist. A playlist addition affects affinity and retrieval, but the 1.00 lookup here specifically uses the liked-track set.
5. **Quality.** The metadata heuristic in section 3. It cannot hear distortion or compare recording fidelity.
6. **Novelty.** `clip01(1 − max(familiarity, artistAffinity))`. In Explore, a parsed release year changes this to 80% novelty plus 20% recency. The recency values for ages ≤1, 2, 3–4, 5–7, 8–10 and older are respectively 1, 0.85, 0.65, 0.40, 0.20 and 0.05. Years over two years in the future score zero. Missing year leaves novelty unchanged.

### Confidence and score assembly

Let J contain available positive-weight terms. Let W be their total weight and W₀ the total configured weight. With ordinary nonnegative weights,

```text
coverage = W / W₀
base = Σ[j in J] w_j clip01(x_j) / W
confidence = 0.85 + 0.15 × coverage
heuristic = base × confidence × monopoly + cacheBonus
```

Require at least two terms and 0.35 coverage by default. Missing genre leaves 0.70 coverage in Similar, giving confidence 0.955. A measured zero stays in the denominator. Artist, continuity, familiarity, quality and novelty have computed defaults, so coverage is not a measure of how much audio was analyzed.

The default monopoly multipliers for 0, 1, 2 and ≥3 recent artist appearances are 1, 0.80, 0.40 and 0.15. The cache bonus is 0.02 for available local audio. With adaptive variety and at least four active candidates, Similar halves this and Explore removes it. A cached file and an available feature record are distinct facts in production.

The optional learned blend is applied next. The following additions occur afterward.

- On cold start, a verified current-radio result receives `radioWeight × confidence / oneBasedRank`. The default weight is 0.12 and confidence is 0.25 when the candidate has genre evidence and the current tags exist, otherwise 1. For at least four choices, adaptive variety scales the weight by `1 − 0.55 × comparableCount/poolSize`. Comparable means usable enabled energy, pulse or activity information.
- A track present in the linked prior list gains 0.12 if also on the current list, otherwise 0.055. Halve these amounts when original-station evidence exists.
- An available station match adds `0.12 × S × monopoly`. This is separate from its role inside continuity. An unconfirmed artist connection without a station match can instead add `0.04 × quality`.
- Add local sound adjustments, floor at zero, then optionally blend gameplay. Diversity and the station energy correction happen after this score. A raw score can exceed 1. It is not a probability.

## 7. Measuring sound and comparing transitions

The [audio analyzer](../src/main/java/dev/redbeastsam/vibesindev/audio/AudioFeatures.java) works on a local decode. [FFmpegManager](../src/main/java/dev/redbeastsam/vibesindev/audio/FFmpegManager.java) supplies up to 90 seconds of mono 8,000 Hz signed little-endian 16-bit samples. The ranking request reads stored measurements in a batch. It does not decode every prospective song. Unavailable data stays missing.

### Loudness, range and the meaning of energy

Frames contain 80 samples, or 10 ms. Normalize each signed sample by 32,768. Ignore incomplete frames. For N samples with normalized amplitudes x, use

```text
P = Σ x² / N
dBFS = 10 log10(P) = 20 log10(RMS)
energy = 0.10 + 0.85 × clip01((dBFS + 36)/30)
```

Empty decodes and global power below 10⁻⁸ produce no usable record. A signal at −21 dBFS maps to 0.525. Signals at or above −6 dBFS all map to 0.95. At or below −36 dBFS the result is 0.10. The saturation matters for heavily mastered dance music. In the linear region a 0.15 gap corresponds to about 5.29 dB. Outside that region a small normalized gap can hide a much larger loudness difference.

Frame power is floored at 10⁻¹⁰ before conversion to dB. Sort frame levels, drop the low tail below the track mean level minus 35 dB while retaining at least one frame, then subtract the approximate 10th percentile from the 90th. This is a frame-level range in dB. It is sensitive to the sampled passage. The measurement is neither an integrated perceptual loudness standard nor a musical description of how intense the full song feels.

### Activity and pulse

For each sample, update `bass ← bass + 0.13(x − bass)`. The other two signals are `x − bass` and the first difference `x − previousSample`. For each frame calculate the square root of the summed squared amplitudes in each of the three bands. Sum the positive changes in these three amplitudes from one frame to the next. Call that frame's sum an attack.

```text
movement   = min(1, 5 × sum(attacks) / sum(all frame band amplitudes))
brightness = min(1, sqrt(sum(first differences²) / sum(samples²)))
activity   = 0.65 movement + 0.35 brightness
```

Normalizing by total amplitude and power makes this less sensitive to a simple gain change. A loud sustained pad and a quiet percussive passage can differ in activity even when their average levels are similar.

Tempo estimation requires at least eight seconds. Smooth the attack series with three weights [1,2,1]/4, count sufficiently strong local peaks and subtract the mean. Skip estimates with too few peaks (roughly one per two seconds) or negligible power. At 100 frames per second, lag l corresponds to `6000/l` BPM. Compute the overlap dot product at lag l divided by total centered pulse power, called R(l).

```text
beatScore(l) = 0.7 R(l) + 0.3 max(R(2l−1), R(2l), R(2l+1))
```

Search l = 30…100. Require best score ≥ 0.12 and correlation at that lag ≥ 0.10. Test shorter periods obtained by division by three and two when their correlation exceeds 0.55 and is at least 82% of the original. A parabolic correction of at most half a frame refines the period. This estimates a recurring pulse. Tracks with changing tempo, expressive timing or weak percussion may have no usable BPM.

### Comparing the last three tracks

[AudioTransition](../src/main/java/dev/redbeastsam/vibesindev/recommendation/AudioTransition.java) compares each available signal independently. The current song and up to two distinct earlier completions since manual selection have weights 1, 0.4 and 0.2. The current song is counted once whether ranking happens before or after completion.

Define `close(g,t,l) = clip01((l−g)/(l−t))`. This returns 1 throughout the tolerance band up to t, then declines linearly to zero at l.

| Signal | Per-pair comparison |
|---|---|
| Level | `close(abs(Ea−Eb), 0.025, 0.15)` |
| Dynamics | When both ranges are valid in [0,100], mix 85% level match and 15% `max(0,1−abs(Ra−Rb)/12)`. Otherwise use level alone. |
| Activity | `close(abs(Aa−Ab), 0.015, 0.10)` |
| Tempo | For BPM in [40,240], let d = abs(log₂(BPMa/BPMb)). Use `max(0,1−min(d,abs(1−d)+0.055)/0.36)`. |

The octave term allows 85 and 170 BPM to match fairly well, while identical tempos retain an advantage. For any signal with available weights summing to W and weighted mean m, the aggregate is `0.5 + (m−0.5) × min(1,W)`. This shrinks evidence toward neutral if the current measurement is missing. With no observations the term is absent. For example, a single previous match of 1 with weight 0.4 becomes 0.7.

[Mood](../src/main/java/dev/redbeastsam/vibesindev/recommendation/Mood.java) recognizes explicit tags on two axes. One contrasts calm and driving arrangements, the other somber and bright descriptions. Each axis is −1, 0 or +1. Missing and contradictory cues give zero. A small set of explicit title qualifiers such as “(Acoustic)” can override a tag. An ordinary title alone does not establish mood. Multiply corresponding axes, average the nonzero products and map the average a to `0.5 + 0.3a`. When activity and tags both exist, use 60% activity and 40% tag match. Otherwise use whichever exists. Neither tempo nor loudness proves emotional valence.

### Estimating the fit of an unmeasured song

[EnergyEvidence](../src/main/java/dev/redbeastsam/vibesindev/recommendation/EnergyEvidence.java) requires measured current energy and at least one missing candidate measurement. It uses distinct measured tracks in the active pool and up to eight recent prior completions. It averages **level matches** against the current track. Averaging raw energies could make extremely quiet and loud examples look like reliable evidence for a medium-energy song.

For each observation let d be the absolute energy difference to the current song. Jump risk is `clip01((d−0.085)/0.085)`. A difference of 0.085 has risk zero, 0.1275 gives 0.5 and 0.17 or more gives 1. This is a continuous penalty scale. It is separate from the discrete threshold used to count jumps in the evaluation.

For n distinct observations with population variance V of their level matches, set `C(L) = L × n/(n+1) × (1−2V)`. Larger samples increase confidence while inconsistent matches reduce it. The scorer uses the first usable row below.

| Evidence | Match, risk and confidence |
|---|---|
| Same artist or collaborator | Use the credited token with most examples. Average match and risk separately. Confidence C(0.75). |
| Genre | Use the best supported tag with at least two observations. Confidence C(0.50). |
| Connected artists | Require finite strength s ≥ 0.5. Weight each neighbor's mean match and risk by `min(1,s) × C(1)` using its own samples. For total weight W > 0, confidence is `0.45 W/(W+1)`. |
| Current radio | Require a candidate from the current list and at least four measured examples on that list. Confidence C(0.65). |
| Recent completions | Require four measured examples in recent history. Confidence C(0.65). |

The adjustment is `energyWeight × confidence × (meanMatch−0.5 + 0.25−meanRisk)`. Four identical radio matches of 0.8 with zero risk give `0.08 × 0.52 × 0.55 = 0.02288`. A common radio estimate cannot tell two otherwise unknown songs apart. Missing evidence gives zero adjustment. Estimates expire with the request and never become measured inputs.

### Local score adjustment

With defaults, let L, T and M be aggregated level, tempo and mood match. Omit missing centered terms.

```text
local = clip(0.08(L−0.5) + 0.10(T−0.5) + 0.06(M−0.5), −0.09, 0.09)
jumpPenalty = 0.08 × clip01((abs(Ecurrent−Enext)−0.085)/0.085)
adjustment = clip(local + estimate − jumpPenalty, −0.15, 0.09)
```

The jump penalty applies only with valid measurements for both tracks. It is omitted for a fully measured first draw whose entire pool fits in the shortlist. This protects the immediate transition even when an older song has a different level or tempo matches perfectly. Explore scales the resulting adjustment by 0.65. Each configured transition weight can be set independently from zero to 0.15. A zero energy weight disables energy inference and the new station correction.

## 8. Diversity, station energy and the final draw

### The shortlist and maximal marginal relevance

The default sampled shortlist contains up to 12 songs. With adaptive variety, fully measured energy and a non-Familiar mode, it can grow to 15. A configured numeric `softmax-top-k` wins and is limited to [1,15]. When the original station could fill the pool, the engine can make room for up to `floor(K/3)` competitive tracks outside the original list. Their score must reach the score at one-based rank `K−floor(K/3)` minus 0.18. This rule limits how many original-list candidates enter the next stage. It cannot guarantee a discovery wins or survives deduplication.

[CandidateSelector](../src/main/java/dev/redbeastsam/vibesindev/recommendation/CandidateSelector.java) sorts by relevance and builds up to 15 unique recordings. With diversity active it considers one per normalized artist first, then fills spare places from overflow. MMR means maximal marginal relevance. At each iteration it selects the remaining song maximizing

```text
MMR(i) = λ score(i) − (1−λ) max similarity(i, history or earlier selections)
```

Default λ is 0.70. The maximum is updated after each selection. The similarity function tests shared artist first (1), then a matching composition title with an alternate-version flag (0.9), then `0.6 × |tagsA ∩ tagsB| / |tagsA ∪ tagsB|` when both have tags. Otherwise similarity is zero. Genre-only similarity is multiplied by 0.15 against actual recent history and 0.25 against earlier shortlist selections. This avoids treating shared style as equivalent to artist repetition. With adaptive sampling and a sparse pool, a shared artist among unplayed shortlist alternatives can use 0.35 instead of 1. An actual recent play keeps its full artist penalty.

The recent comparison window starts at five plays. Adaptive variety uses `clip(numberOfDistinctCreditsInFirst15 − 3, 5, 12)`. With at least six credits and enough history, the full 12 can apply if three credits remain fresh against the last 12 plays. This window and the four-play monopoly penalty do different jobs.

With at least three tight scores and positive softmax temperature T, set `b = min(0.04,T/2)`. If the third score is within b of the best, add `0.65 × max(0,min(gap,2b−gap))` to each score, with gap measured below the best. This narrows small differences while leaving large differences untouched.


### Phase 6 station energy correction

Why this stage exists matters. Using only current and recent energy allows a random walk. Each of ten small steps of +0.02 seems reasonable. Together they move by 0.20, which exceeds the evaluation threshold for a large single jump. A global demand to match the first song at every step could instead cause a sharp return or exhaust the few tracks with audio measurements.

After at least three distinct preceding completions in the current station, include the original ID in the **same** batch feature lookup if it is not there already. Score eligible measured alternatives against the origin and the current track. This still works when the original is outside both recent windows. A new manual start resets the boundary. If station, current or candidate energy is missing or out of range, that candidate receives no station correction. Inferred values cannot supply any of these three inputs.

Let o, c and x be original, current and candidate energy. Let w be `recommendations.station-energy-weight`, clamped to [0,0.15]. The station weight is inactive when the ordinary energy weight is zero.

```text
gap      = abs(o − x)
step     = abs(c − x)
progress = abs(o − c) − gap
fit      = (0.07 − gap)/0.12 + 0.45 × clip(progress/0.08, −1, 1)
ceiling  = clip01((0.15 − step)/0.065)
delta    = w × [clip(fit, −1, ceiling) − clip01((step − 0.065)/0.085)]
```

Explore multiplies delta by 0.65. The gap term rewards staying within a loose neighborhood of the origin. The progress term distinguishes moving inward from moving outward. A step of 0.15 or more cannot earn positive credit for returning. The separate step term increases the cost of a large jump. Before normalization, the correction is bounded between −2w and +w. This number is stored in candidate features as `stationEnergyAdjustment` when available.

**Protecting unknown songs mathematically.** The correction is applied after the original shortlist and diversity scores are fixed. Let M contain shortlisted songs with valid corrections, sᵢ their scores after spreading, and T the final temperature. When fewer than two qualify, keep all scores unchanged. Otherwise, for positive T, calculate

```text
Zold = Σ[i∈M] exp(sᵢ/T)
Znew = Σ[i∈M] exp((sᵢ+deltaᵢ)/T)
offset = T × ln(Znew/Zold)

balancedᵢ = sᵢ + deltaᵢ − offset     if i ∈ M
balancedᵢ = sᵢ                       otherwise
```

The implementation subtracts each group's maximum before exponentiating and adds the difference of the maxima to the offset. This is the numerically stable log-sum-exp calculation. The proof follows by factoring the common offset out of the sum.

```text
Σ[i∈M] exp(balancedᵢ/T)
    = exp(−offset/T) × Znew
    = (Zold/Znew) × Znew
    = Zold
```

Every unmeasured candidate retains its old numerator and the entire denominator is unchanged. Its probability is preserved up to floating-point rounding. This protects the **fixed shortlist at this step**. It does not promise the same realized song with the same random number, equal artist diversity across a whole run, or an unchanged pool on the next step. The artist evidence rule operates earlier and can change the pool itself. At nonpositive temperature, the offset is the difference between the adjusted and original measured maxima. This keeps the best measured score at its previous level while allowing a different measured winner. Ties follow list order.

### Final softmax

At positive temperature, with maximum balanced score m,

```text
pᵢ = exp((balancedᵢ − m)/T) / Σⱼ exp((balancedⱼ − m)/T)
```

Use a single uniform random draw against cumulative probability. Default T = 0.08. A score advantage of 0.08 corresponds to odds of e to 1, about 2.72 to 1. With just those two options the probabilities are about 73.1% and 26.9%. Lower temperatures concentrate selections. Nonpositive temperature uses the largest score. Diversity and station balancing alter the relative scores supplied to this calculation. The raw score printed on a ranked pick is the earlier candidate score.

## 9. Party listening and gameplay

For multi-member parties the manager uses the party ID for the shared station. The normal blend averages member genre distributions, merges compatible histories and uses the latest expiry for dislikes and custom cooldowns. A repeated composition retains its most recent fatigue entry. Individual listener outcomes update individual profiles. The shared station receives one completion or early skip for the party outcome. A configured rotation can use a single member profile periodically. It is disabled by default, with a default interval of three.

For member affinities a₁…aₙ, use population standard deviation σ, not the sample estimate.

```text
μ = Σ aᵢ/n
σ = sqrt(Σ(aᵢ − μ)²/n)
partyAffinity = clip01(μ − λparty σ)
```

The default λparty is 0.5. For [0.9,0.1], the mean is 0.5 and the result is 0.3. For [0.5,0.5], the result stays at 0.5. This reduces the influence of tracks loved by only one member. The adjustment is specific to affinity and does not guarantee equal listening time.

[MinecraftContextSampler](../src/main/java/dev/redbeastsam/vibesindev/recommendation/MinecraftContextSampler.java) supplies a target in priority order. Nearby boss 0.90, combat 0.85, Nether 0.35, End 0.30, underground 0.30, night 0.45 and ordinary day 0.55. The neutral snapshot uses 0.50. The engine uses measured energy first. If absent, the first matching genre bucket supplies a coarse estimate, for example ambient 0.25, rock 0.85, pop 0.65 or folk 0.45. Nonempty unmatched tags give 0.50. No tags and no measurement leave the context term absent.

```text
contextMatch = max(0,1 − abs(candidateEnergy − target))
score = (1 − wc) × score + wc × contextMatch
```

The bundled setting enables context with wc = 0.08, capped at 0.10. It is applied before MMR. This estimate is separate from the current-song evidence model. The station correction never treats a gameplay estimate as a measurement. Replay tests disable gameplay to isolate the song selector.

## 10. Telemetry and the learned model

### What gets recorded

The bundled configuration enables telemetry with a 30-day retention setting and 20 top-ranked candidates logged by default. The engine also retains the selected candidate for logging when needed. Impression data includes requested and effective mode, relaxation, pool and rejection statistics, timing, model version and chosen track. Candidate rows include raw score, heuristic and learned scores where applicable, features and selection probability. An impression can be generated during prefetch. Only an associated playback outcome supplies a useful training label.

The mode probability sums the draw weights of requested modes that route to the same effective mode, then divides by total enabled mode weight. The logged candidate probability is

```text
P(effective mode | current routing) × P(song | that mode, realized shortlist)
```

For example, with 0.30 Familiar, 0.50 Similar, 0.20 Explore, no Familiar choices and a usable Explore pool, Similar receives 0.80. A Similar-mode song with conditional probability 0.25 gets logged as 0.20. An unshortlisted candidate gets zero. This is a probability for the realized mode path. It does not integrate every possible provider result, alternate pool, backup failure, or the same track appearing through a different effective mode. Treat inverse-probability estimates accordingly.

### Logistic regression and training

[LearnedRanker](../src/main/java/dev/redbeastsam/vibesindev/recommendation/LearnedRanker.java) learns six coefficients plus an intercept. Its features are genre cosine, artist affinity, continuity, familiarity, quality and novelty. Missing feature values use 0.50. The model does not learn raw audio, an artist embedding, tempo or a station energy policy. Those cues remain explicit rules.

```text
z = b + Σ θⱼ xⱼ
prediction p = 1/(1 + exp(−z))
importance u = min(10, 1 / max(0.05, loggedProbability))
```

Positive labels come from completion. Early skips are negative. Late skips count as negative only below half the duration. Other explicit outcomes are ignored. The parser also supports legacy absent outcomes with completion ≥ 0.80 or < 0.50. The normal database training query selects labeled chosen candidates, so most unlabeled impressions do not reach that parser. Missing or nonfinite propensity takes the minimum before capping the inverse. The cap limits the influence of rare impressions but also biases the correction.

Each training run starts coefficients and intercept at zero. Shuffle valid samples for 40 epochs using a seeded random generator (42). For each sample with binary label y,

```text
error = u × (p − y)
b  ← b  − 0.05 × error
θⱼ ← θⱼ − 0.05 × (error × xⱼ + 0.01 × θⱼ)
```

The intercept is unregularized. The reported weighted training loss is `−Σ u[y ln p + (1−y) ln(1−p)] / Σu`, with p clipped away from zero and one by 10⁻¹². This training statistic does not measure future listener satisfaction. The model file is saved atomically. Manual and automatic training share an in-flight guard.

Automatic training is enabled in the bundled file. The manager throttles attempts to once per six hours, uses up to 5,000 recent labeled examples and normally requires 500 samples. A forced training run can lower the requirement to ten valid samples. Live blending separately checks the loaded model, shadow setting and configured outcome count. That gate reads total outcome statistics, which need not equal the usable training count. The bundled file sets shadow false, minimum 500 and blend α = 0.5. Missing config keys can lead to stricter code defaults, including shadow true and a 2,000-outcome blend gate.

```text
blendedScore = (1−α) × heuristic + α × prediction
```

When inactive, the heuristic continues unchanged. Shadow mode can log model predictions without applying them. A model trained on choices made by an earlier policy can inherit its blind spots. Neither inverse weighting nor additional telemetry creates counterfactual outcomes for songs never played.


## 11. Worked example and operational checks

### One song from start to finish

Take an illustrative Similar-mode choice from an artist with no direct affinity. Assume a blended genre score of 0.80, continuity 0.65, familiarity 0.40 from the listener's genre history, quality 1, no monopoly penalty and no local file. Novelty is 0.60. All six terms are present. This example uses hypothetical inputs to isolate the arithmetic.

| Step | Calculation | Result |
|---|---|---:|
| Weighted terms | 0.30×0.80 + 0.20×0 + 0.25×0.65 + 0.05×0.40 + 0.10×1 + 0.10×0.60 | 0.5825 |
| Coverage, confidence, monopoly | All 1, no cache bonus, learned model inactive | 0.5825 |
| Station | Add 0.12×0.75, no cold-start or prior-list addition | 0.6725 |
| Local match | L = 0.90, T = 0.70, M = 0.60. Add 0.032 + 0.020 + 0.006, no jump penalty | 0.7305 |
| Gameplay | Context match 0.90. Mix 92% previous result with 8% context | 0.74406 |
| MMR | Maximum adjusted similarity 0.09. Compute 0.70×0.74406 − 0.30×0.09 | 0.493842 |

Now suppose three songs have MMR scores 0.493842, 0.433842 and 0.413842. The third is outside the close-score band. Imagine their station corrections are +0.04, −0.04 and missing. At T = 0.08 the original unnormalized weights after subtracting the maximum are 1, exp(−0.75) and exp(−1). The unmeasured song receives about 19.99% of the total. The first two divide the remaining mass in a ratio of exp(0.75) to 1. After correction their ratio becomes exp(1.75) to 1. The third song keeps its probability. A user can therefore get a discovery even when a measured track fits the station extremely well.

### Controls that change behavior

All paths below are relative to `recommendations` in the server configuration. Existing files can override bundled values. Keep a copy of the settings used in any benchmark.

| Setting | Bundled behavior | What changing it affects |
|---|---|---|
| `station-energy-weight` | 0.12 | Adjusts the relative odds of measured alternatives after station history builds up. Zero disables only this correction. |
| `energy-transition-weight` | 0.08 | Changes the immediate level term, estimate scale and jump penalty. Zero also disables station energy. |
| `estimate-unmeasured-energy` | true | Enables weak first-available evidence. Turning it off retains measured comparisons. |
| `tempo-transition-weight`, `mood-transition-weight` | 0.10 and 0.06 | Controls pulse and activity or explicit tag evidence independently. |
| `softmax-temperature` | 0.08 | Controls variability within a shortlist. Zero is useful for deterministic scoring tests. |
| `softmax-top-k` | Automatic 12 or 15 | A fixed numeric override stops automatic widening. |
| `adaptive-variety` | true | Affects recent-artist windows, close scores, cache and provider bias and sparse-pool MMR. |
| `mmr-lambda` | 0.70 | Larger values favor the raw relevance score. |
| `explore-min-continuity` | 0.45 | Raising it can exclude artist links with no genre information. |
| `exploration.adaptive` | true | Allows outcomes to adjust the requested Explore share. |
| `context.enabled` | true | Lets gameplay target energy influence the earlier candidate score. |
| `ranker.shadow` | false | In shadow mode, inspect model outputs without influencing the ranking. |
| `telemetry.enabled` | true | Controls impression recording. Existing profiles and audio measurements are separate. |

### How to investigate an odd pick

1. Record the original selection, current track, candidate ID, mode and source. Use `/music why` for the last autoplay choice. The displayed reason selects the two largest positive-weight base contributions. It does not reproduce every adjustment or the random draw.
2. Check whether a desired alternative was retrieved, eliminated by metadata filters, excluded by fatigue, narrowed out by mode or station restrictions, or omitted from the final shortlist. A missing row in top-N telemetry alone cannot identify which happened.
3. Check actual measurement availability, including the origin, and verify the current track was not counted twice. Review `stationMatch`, `relatedRadioArtist`, `artistBridgeConfirmed`, `estimatedJumpRisk`, `energyEstimateSource`, `energyEstimateConfidence`, `energyJumpPenalty`, `audioTransitionAdjustment` and `stationEnergyAdjustment`. The last value is the raw delta before subtracting the shared offset. It can be present even if too few qualified tracks survived to redistribute any mass.
4. Separate candidate score, MMR score and selection probability. A high raw score can lose because of recent artist overlap. A low-probability pick can win fairly. For aggregate behavior use `/music rec stats` with an appropriate observation window. Include sample sizes and whether a model was active.
5. Compare several matched replays or listener sessions. Watch both the current-to-next gap and distance from the origin, then break down early skips, full listens, distinct artists and unmeasured picks. Optimizing only average loudness can hide more large jumps.

### Cost and remaining limits

Feature fetching is batched. The station correction adds at most one extra ID to that batch. Computing the previous radio artist set is linear in the previous list size. Candidate evaluation can repeat up to five passes over the bounded pool. Each evaluation can inspect recent history, tags and credited artists. The initial score sort costs O(n log n). Diversity ranking keeps at most 15 recordings and updates their maximum similarities incrementally. With shortlist limit k and history length h this comparison stage costs O(kh + k²), excluding normalization costs. The station balancing pass adds O(k) time and O(k) temporary shortlist space. The earlier adjustment map is O(n). These are algorithmic bounds, not measured wall-clock latency.

The engine has no direct estimate of listener intent, key compatibility, lyrics, language preference or the ending and opening of a specific pair of songs. A single averaged audio excerpt can miss a quiet intro or a loud chorus. A manual seed might represent a temporary mood, a requested exception or the desired direction of the whole party. Fixed station memory is most helpful in the last case. If a listener intentionally changes direction, selecting another song establishes a new origin.

The most useful next evidence would be a prospective comparison on unseen sessions with actual provider lists, stable model settings and consented feedback. Measure successful listening by new artists, skips in the first 30 seconds, station abandonment, repeats and preparation latency together. Report per-listener results as well as totals, since a few long sessions can otherwise dominate the averages.
