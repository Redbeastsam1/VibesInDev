# Phase 6 evaluation • Long sessions and artist discovery

[Read the full scoring and implementation guide](recommendation-engine.md)

## Decision in brief

The revised engine held closer to the starting song on average in all three playlist samples. **Average distance from the starting energy fell 4.1% overall and 4.3% during the last ten recommendations.** The average step from one song to the next fell 1.6%. Large jumps went in the opposite direction, from 357 to 372 out of 3,600. The engine still needs better evidence for songs without measurements.

Artist variety was nearly flat. First appearances of an artist credit accounted for 92.25% of recommendations before and 92.17% after. Unmeasured choices fell from 65.69% to 65.42%. Neither version repeated an ID within a long session. These observations do not establish that every listener will discover just as much music. In the fresh shuffle with different origins, the updated version introduced 20 fewer artist credits over 1,200 choices.

The clearest gain is better adherence to the original song's **level**. The results do not establish an improvement in subjective mood, stylistic consistency, or the probability of a listener liking a recommendation. The unfamiliar-artist rule helps when a prior list provides a genuine clue and can hurt when it does not.

## Method and coverage

The comparisons use the Java production ranking path with real song metadata from saved playlist snapshots. Phase 5 is the previous local build, including adaptive artist spacing. Phase 6 adds station energy balancing and the linked artist signal. The tests are offline simulations. There was no live Minecraft session, fresh provider ranking, audio streaming, human listening panel or new training of a learned model.

| Source | Independent starting tracks | Tracks with energy data used for sessions | Evidence |
|---|---:|---:|---|
| Original Spotify playlist | 63 | 63 | Previously computed measurements from preview excerpts, including activity, dynamics and pulse when available |
| YouTube Music | 350 | 171 | Catalog loudness and tempo where matched |
| Spotify B | 100 | 34 | Public embed sample, including 29 exact Spotify ID matches |
| Five additional catalog groups | 150 | 150 | Country, reggae, salsa, K-pop and classical, 30 tracks per group |
| Five additional preview groups | 35 | 35 | Rock and metal, EDM, hip-hop, Hindi film and jazz, seven tracks per group |

The two added playlists and five catalog groups reuse matches from [Spotify Tracks Dataset](https://huggingface.co/datasets/maharshipandya/spotify-tracks-dataset) and [Spotify Tracks](https://huggingface.co/datasets/khushimalviya/spotify-tracks-dataset). Matching used equal Spotify ID or normalized title, shared artist and duration within three seconds. Edition differences and catalog genre errors remain possible. Titles outside the matched subsets still participated in independent first draws. The snapshots do not imply current playlist membership or complete Spotify visibility.

**Energy** uses the plugin's normalized level scale. For catalog rows, map published loudness onto that scale. This proxy can saturate at the high end and differs from the plugin's own RMS measurements. Compare versions within each source. A pooled average weights each transition equally and mixes sources. The catalog's separate energy label was kept out of the scorer.

### What a run does

Each version received 120 long sessions with 30 recommendations each, using 80 distinct playlist origins across three runs. There were 16 original Spotify starts, 12 YouTube Music starts and 12 Spotify B starts in each run. The 30 choices follow one initial song. A and B reused the same origins with different shuffles. C used new starting positions and new shuffles after the settings were frozen. C uses the same song catalogs and therefore tests new histories, not a previously unseen catalog.

For each step, the test supplied 20 shuffled alternatives from the same sample as current-radio candidates. The ranker could recall additional candidates from its station memory. Roughly one third were measured initially. When a simulated song completed its measurements became available for later choices. The cache flag followed measurement availability. In use, a local audio file and a measured file are separate facts. The simulation used fresh profiles, starts and completions, no explicit skips, and no extra tags, likes, gameplay bias or external searches. It used the ranking engine directly. It did not simulate the manager's feedback-driven changes to Explore probability. Because timers advanced at computer speed, a 45-minute cooldown did not expire as it might in real playback. That makes zero repeats easier to achieve.

A and B informed the implementation. An early attempt added the station term directly to the raw candidate score. On run A of the original playlist, large jumps rose from 78 to 99 and unmeasured selections fell from 328 to 317. The final version instead redistributes probability among measured finalists. Tests also compared weaker station weights, a penalty-only rule and narrower artist evidence. Earlier trials are excluded from the totals. Run C was reserved until the selection rules were fixed.

### Reading the tables

All arrows go from **Phase 5 → Phase 6**. Counts are per version. Lower values are preferable for the first three measures. Higher discovery counts must be weighed against whether the songs fit.

- **Origin gap** is mean absolute energy distance between each selected track and the starting track. It measures average displacement, not an upward or downward trend. A session can stay close to the seed yet oscillate.
- **Step gap** is mean absolute energy distance from the immediately preceding song. A sequence can have small steps and still wander.
- **Jumps** count steps strictly above 0.15 on the normalized scale. This threshold is an evaluation convention. It has no guaranteed perceptual meaning.
- **Unmeasured** means the ranker did not have that track's energy at the time. A listener may already know it.
- **New credits** counts first appearances of the complete artist-credit string in the session, including the starting song in the history. Collaborations can count separately. **Repeats** counts a previously selected track ID within the same session, including the origin. Neither quantity is a lifetime listener-history measure.

## Long sessions

| Group | Steps | Origin gap | Step gap | Jumps | Unmeasured | New credits | Repeats |
|---|---:|---:|---:|---:|---:|---:|---:|
| Original Spotify | 1440 | 0.08472 → 0.07993 | 0.07675 → 0.07607 | 230 → 242 | 946 → 939 | 1313 → 1300 | 0 → 0 |
| YouTube Music | 1080 | 0.04824 → 0.04742 | 0.05079 → 0.04978 | 70 → 78 | 706 → 701 | 928 → 938 | 0 → 0 |
| Spotify B | 1080 | 0.02264 → 0.02230 | 0.02335 → 0.02249 | 57 → 52 | 713 → 715 | 1080 → 1080 | 0 → 0 |
| Overall | 3600 | 0.05515 → 0.05289 | 0.05294 → 0.05211 | 357 → 372 | 2365 → 2355 | 3321 → 3318 | 0 → 0 |

The original playlist contributed most of the reduction in origin gap. Spotify B had only 34 matched songs for 31 positions, leaving very little flexibility near the end. Its different-credit count is at the maximum in both versions.

### Final ten choices of each session

| Group | Steps | Origin gap | Step gap | Jumps | Unmeasured | New credits | Repeats |
|---|---:|---:|---:|---:|---:|---:|---:|
| Original Spotify | 480 | 0.08992 → 0.08403 | 0.07635 → 0.07263 | 77 → 72 | 294 → 287 | 387 → 379 | 0 → 0 |
| YouTube Music | 360 | 0.04878 → 0.04867 | 0.05041 → 0.05337 | 28 → 34 | 236 → 239 | 257 → 260 | 0 → 0 |
| Spotify B | 360 | 0.02394 → 0.02365 | 0.02480 → 0.02404 | 27 → 26 | 245 → 255 | 360 → 360 | 0 → 0 |
| Overall | 1200 | 0.05778 → 0.05531 | 0.05310 → 0.05227 | 132 → 132 | 775 → 781 | 1004 → 999 | 0 → 0 |

The last ten recommendations stayed closer to the original Spotify song on average. On YouTube Music, distance from the origin was almost unchanged and step smoothness worsened. The overall final-ten jump count stayed at 132. These rows are subsets of the long sessions.

### Where drift appeared

| Group | Steps | Origin gap | Step gap | Jumps | Unmeasured | New credits | Repeats |
|---|---:|---:|---:|---:|---:|---:|---:|
| 1–10 | 1200 | 0.05567 → 0.05156 | 0.05387 → 0.05234 | 118 → 125 | 789 → 776 | 1199 → 1199 | 0 → 0 |
| 11–20 | 1200 | 0.05200 → 0.05180 | 0.05185 → 0.05171 | 107 → 115 | 801 → 798 | 1118 → 1120 | 0 → 0 |
| 21–30 | 1200 | 0.05778 → 0.05531 | 0.05310 → 0.05227 | 132 → 132 | 775 → 781 | 1004 → 999 | 0 → 0 |

The final ten steps still departed more from the starting energy than the first ten. Phase 6 reduced absolute late displacement. It did not eliminate drift or flatten every within-session trend.

### What happened when measurements were missing

| Selection type | Number of choices | Origin gap | Step gap | Jump count | Jump rate |
|---|---:|---:|---:|---:|---:|
| Measured | 1,235 → 1,245 | 0.05371 → 0.04783 | 0.04421 → 0.03911 | 76 → 55 | 6.15% → 4.42% |
| Unmeasured | 2,365 → 2,355 | 0.05590 → 0.05556 | 0.05750 → 0.05898 | 281 → 317 | 11.88% → 13.46% |

The station correction holds the probability of each unmeasured option constant **within a fixed shortlist**. It can still change which measured song wins. The next step then has a different reference, cache state, artist history, provider pool and candidate order. Artist evidence can also change eligibility earlier in the process. This explains how the distributions can diverge without violating the local probability guarantee. The breakdown is descriptive. It cannot isolate one cause of every extra jump.

The independent catalog energy labels also give a mixed answer. The average adjacent gap in those labels changed from 0.19789 to 0.20030 on YouTube Music and 0.16237 to 0.15698 on Spotify B. This is another reason to distinguish level matching from overall musical fit.

### Results by shuffle

| Group | Steps | Origin gap | Step gap | Jumps | Unmeasured | New credits | Repeats |
|---|---:|---:|---:|---:|---:|---:|---:|
| A · Original Spotify | 480 | 0.09052 → 0.08525 | 0.07592 → 0.07720 | 78 → 87 | 328 → 322 | 434 → 437 | 0 → 0 |
| A · YouTube Music | 360 | 0.04374 → 0.04174 | 0.04425 → 0.04416 | 20 → 19 | 236 → 226 | 315 → 322 | 0 → 0 |
| A · Spotify B | 360 | 0.01601 → 0.01529 | 0.02305 → 0.02110 | 19 → 14 | 238 → 240 | 360 → 360 | 0 → 0 |
| B · Original Spotify | 480 | 0.08683 → 0.08399 | 0.07802 → 0.07539 | 69 → 73 | 315 → 315 | 436 → 429 | 0 → 0 |
| B · YouTube Music | 360 | 0.04970 → 0.05037 | 0.05441 → 0.05275 | 23 → 28 | 232 → 242 | 306 → 320 | 0 → 0 |
| B · Spotify B | 360 | 0.01639 → 0.01648 | 0.02413 → 0.02402 | 19 → 20 | 234 → 233 | 360 → 360 | 0 → 0 |
| C · Original Spotify | 480 | 0.07681 → 0.07056 | 0.07630 → 0.07561 | 83 → 82 | 303 → 302 | 443 → 434 | 0 → 0 |
| C · YouTube Music | 360 | 0.05128 → 0.05014 | 0.05372 → 0.05243 | 27 → 31 | 238 → 233 | 307 → 296 | 0 → 0 |
| C · Spotify B | 360 | 0.03552 → 0.03514 | 0.02287 → 0.02235 | 19 → 18 | 241 → 242 | 360 → 360 | 0 → 0 |
| All · A | 1200 | 0.05413 → 0.05121 | 0.05056 → 0.05046 | 117 → 120 | 802 → 788 | 1109 → 1119 | 0 → 0 |
| All · B | 1200 | 0.05456 → 0.05365 | 0.05477 → 0.05319 | 111 → 121 | 781 → 790 | 1102 → 1109 | 0 → 0 |
| All · C | 1200 | 0.05676 → 0.05381 | 0.05350 → 0.05268 | 129 → 131 | 782 → 777 | 1110 → 1090 | 0 → 0 |

On C, average displacement fell by 5.2% and average step gap fell by 1.5%, with two additional large jumps. Candidate variety was lower on that run. A listener's perceived quality can depend on the first few decisions, so these differences matter even when aggregate counts look close.

### How uncertain are the differences?

A paired bootstrap resampled starting songs with replacement within each playlist and number-of-runs stratum. A and B for the same starting track stayed together. Each draw retained entire sessions, keeping both versions paired. These are descriptive 95% percentile intervals from 2,000 resamples with random seed 13002. They describe variability among the tested starts. They do not capture provider drift, playlist selection bias, repeated use of the same candidate catalog or tuning on A and B.

| Phase 6 minus Phase 5 | 2.5th percentile | 97.5th percentile |
|---|---:|---:|
| Origin gap | -0.00312 | -0.00142 |
| Step gap | -0.00248 | 0.00081 |
| Jumps | -22 | 50 |
| Unmeasured | -38 | 19 |
| New credits | -28 | 20 |

Only the interval for origin gap stays entirely below zero. Similar observed variety does not prove equivalence. There was no predeclared equivalence margin or listener experiment.

## Shorter sessions and other genres

The 63 original tracks each started a separate 12-step session. Each catalog genre used five starts and two shuffles of 16 recommendations. These are 1,556 additional steps per version, separate from the 3,600 long-session steps.

| Group | Steps | Origin gap | Step gap | Jumps | Unmeasured | New credits | Repeats |
|---|---:|---:|---:|---:|---:|---:|---:|
| Original Spotify | 756 | 0.08177 → 0.07713 | 0.07255 → 0.07190 | 103 → 102 | 484 → 494 | 756 → 754 | 0 → 0 |
| Country | 160 | 0.07823 → 0.07157 | 0.07637 → 0.07046 | 30 → 23 | 115 → 112 | 160 → 160 | 0 → 0 |
| Reggae | 160 | 0.02175 → 0.02224 | 0.03819 → 0.03742 | 13 → 12 | 103 → 102 | 160 → 160 | 0 → 0 |
| Salsa | 160 | 0.03053 → 0.02982 | 0.03759 → 0.03932 | 0 → 0 | 96 → 95 | 160 → 160 | 0 → 0 |
| K-pop | 160 | 0.02002 → 0.01881 | 0.01607 → 0.01751 | 0 → 0 | 100 → 97 | 160 → 160 | 0 → 0 |
| Classical | 160 | 0.28207 → 0.26455 | 0.25787 → 0.26163 | 97 → 95 | 120 → 119 | 160 → 160 | 0 → 0 |

Country improved on both gap measures. Classical stayed closer to the origin but the step gap grew, with 95 large jumps in 160 transitions. Classical recordings span wide changes in level and expose the limitations of a loudness-only proxy. Reggae moved slightly farther from the origin, while salsa and K-pop had slightly larger adjacent gaps.

## Unfamiliar-artist challenge

This controlled diagnostic removed audio measurements and genre tags from the ranker. Ten candidate recordings by artists absent from the simulated listener's history were divided into five groups of two. The 24 current songs came from the five preview groups, excluding artists overlapping the ten alternatives. Each seed received 20 shuffled trials. The preceding list included the current song and two different titles by the two artists from a support group. Those prior titles lacked usable durations and were ineligible themselves. All ten candidate recordings were available on the current list. The test therefore separates **artist agreement across titles** from exact recording overlap.

Half the trials supplied the correct group and half deliberately pointed elsewhere. There was only one prior completion in the station, which kept Explore disabled. The comparison tests ranking in Similar mode. The group label is never given to the engine. Each row reports how often the chosen artist came from the current song's group and the probability summed over the two matching songs after normalizing within the realized mode.

| Prior list | Draws per phase | Same group picks | Mean probability (%) |
|---|---:|---:|---:|
| Aligned | 240 | 46 → 84 | 20.00 → 36.24 |
| Misleading | 240 | 50 → 31 | 20.00 → 15.94 |
| Even mixture | 480 | 96 → 115 | 20.00 → 26.09 |

| Group | Aligned draws | Same group picks | Mean probability (%) |
|---|---:|---:|---:|
| Rock and metal | 50 | 13 → 16 | 20.00 → 36.24 |
| EDM | 50 | 5 → 20 | 20.00 → 36.24 |
| Hip-hop | 50 | 7 → 13 | 20.00 → 36.24 |
| Hindi film | 50 | 12 → 19 | 20.00 → 36.24 |
| Jazz | 40 | 9 → 16 | 20.00 → 36.24 |

A uniform candidate has a 20% chance of belonging to the same group. The aligned cases favor the new evidence by design. Misleading cases show the cost of trusting it. Under exactly these symmetric pools, the expected gain breaks even when the clue points to the correct group about 20% of the time. The test says nothing about the frequency of genuine links on live radio. This is a sensitivity check, not a measured uplift in listener approval.

The separate ten-recording test with prior listening to those artists also ran again. Its 25 comparisons use two previously unheard recordings in each group and earlier completed songs by both artists. The mean probability-weighted step gap was 0.07694 → 0.07694. No new benefit is claimed when the input has neither measured alternatives nor linked artist evidence.

## Independent first picks

The original and first five genre groups each received 12 independent draws per seed with partial measurements and another 12 with complete measurements. The playlist supplied 20 alternatives, the seven-track genre groups supplied six. Each of the 450 added playlist entries and 150 catalog genre entries received one independent snapshot draw. The total is 2,952 paired comparisons. These use the original shuffle only.

| Group | Comparisons | Changes | Distinct choices P5 → P6 |
|---|---:|---:|---:|
| Original Spotify | 1512 | 0 | 61 → 61 |
| YouTube Music | 350 | 0 | 228 → 228 |
| Spotify B | 100 | 0 | 62 → 62 |
| Country | 30 | 0 | 19 → 19 |
| Reggae | 30 | 0 | 16 → 16 |
| Salsa | 30 | 0 | 23 → 23 |
| K-pop | 30 | 0 | 19 → 19 |
| Classical | 30 | 0 | 18 → 18 |
| Rock and metal | 168 | 0 | 7 → 7 |
| EDM | 168 | 0 | 6 → 6 |
| Hip-hop | 168 | 0 | 6 → 6 |
| Hindi film | 168 | 0 | 7 → 7 |
| Jazz | 168 | 0 | 7 → 7 |

All 2,952 first choices matched the previous version. The two new rules depend on history that does not exist on a first pick. This is a regression check. It does not show that Phase 6 improved first-song recommendations.

## Follow-up

The [Phase 7 comparison](phase-7-evaluation.md) extends this baseline with another set of starting positions, missing-energy checks and a controlled comparison of artist suggestions with and without style evidence.
