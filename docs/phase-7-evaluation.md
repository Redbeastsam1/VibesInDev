# Phase 7 evaluation of energy estimates and artist discovery

## Main finding

Across 4,800 long-session choices per version, large transitions into songs without measurements fell from **414 of 3,149 (13.15%) to 379 of 3,217 (11.78%)**. First appearances of artist credits rose slightly from 4,422 to 4,429. Neither run repeated a track ID within a long session. Average distance from the initial song was effectively unchanged. The comparison supports a reduction in abrupt level changes on this sample. It cannot establish how the recommendations feel to listeners.

## How the comparison works

The [Phase 6 evaluation](phase-6-evaluation.md) describes the saved metadata, catalog matching and baseline. The [engine guide](recommendation-engine.md) describes the new formulas. The tests used the Java ranker with simulated provider responses and completions. No live streams, updated playlist fetches or human ratings were used. Playlist links and track-level histories are omitted.

Each version ran four sets of 40 sessions, each starting with a manual song followed by 30 recommendations. Each set included 16 starts from the original Spotify sample, 12 from YouTube Music and 12 from a second Spotify sample. The first two sets reused starts with different shuffles and informed tuning. The last two tested other starts on the same catalogs. Both versions started each paired run with the same inputs. As choices diverged, subsequent histories and measurement availability could differ.

The original 63 tracks used saved preview measurements. The other samples used matched catalog loudness for 171 of 350 YouTube Music tracks and 34 of 100 tracks from Spotify B. Catalog level is `0.1 + 0.85 × clip01((loudness + 36)/30)`. It can saturate and differs from RMS analysis. Approximately one third of the tracks started with measurements visible to the ranker. Others were revealed after completion. The evaluator retained the hidden values for scoring. The simulation treated a measured track as cached, fed shuffled alternatives from the same catalog and omitted live provider lookups, skips and gameplay.

A gap is the absolute difference in normalized level. A large jump exceeds 0.15. An unmeasured pick lacks a visible measurement when selected. A first artist credit is an exact credit string unseen since that session's start. A collaboration can count as a fresh credit even if one participant appeared earlier. This measures variety within the session, not novelty to an individual listener.

## Long sessions

All pairs read from Phase 6 to Phase 7. The mean gap and jump count in the middle columns cover only unmeasured picks.

| Sample | Steps | Unmeasured picks | Mean gap | Large jumps | First credits | Mean distance from start, all picks |
|---|---:|---:|---:|---:|---:|---:|
| Original Spotify | 1,920 | 1,260 → 1,298 | 0.08593 → 0.08363 | 273 → 252 | 1,733 → 1,739 | 0.08115 → 0.08189 |
| YouTube Music | 1,440 | 935 → 963 | 0.05585 → 0.05132 | 84 → 70 | 1,249 → 1,250 | 0.05384 → 0.05263 |
| Spotify B | 1,440 | 954 → 956 | 0.02466 → 0.02407 | 57 → 57 | 1,440 → 1,440 | 0.02038 → 0.02068 |
| Total | 4,800 | 3,149 → 3,217 | 0.05844 → 0.05626 | 414 → 379 | 4,422 → 4,429 | 0.05472 → 0.05475 |

Across all picks, mean adjacent gap changed from 0.05220 to 0.05178 and large jumps from 493 to 471. Measured picks accounted for 79 → 92 jumps. Spotify B had only 34 tracks for 31 positions. Its all-pick jumps rose from 71 to 78. The simulated clock also kept repeat cooldowns active longer than a real listening session might.

| Set | Unmeasured jumps | Mean unmeasured gap | All jumps |
|---|---:|---:|---:|
| A | 101 → 111 | 0.05682 → 0.05824 | 120 → 135 |
| B | 104 → 80 | 0.06069 → 0.05261 | 121 → 105 |
| C | 112 → 93 | 0.05943 → 0.05596 | 131 → 115 |
| D | 97 → 95 | 0.05682 → 0.05817 | 121 → 116 |

Set A regressed and set D had a higher average gap for unmeasured picks. A small number of shuffles and the dependence between steps limit confidence in generalizing the pooled result.

## Shorter sessions and first picks

The original sample used 63 starts of 12 choices each. The other rows each used five starts, two shuffles and 16 choices per session.

| Sample | Steps | Mean adjacent gap, all | All jumps | Unmeasured jumps |
|---|---:|---:|---:|---:|
| Original Spotify | 756 | 0.07190 → 0.07268 | 102 → 110 | 89 → 95 |
| Country | 160 | 0.07046 → 0.07711 | 23 → 29 | 18 → 25 |
| Reggae | 160 | 0.03742 → 0.02777 | 12 → 6 | 10 → 6 |
| Salsa | 160 | 0.03932 → 0.03832 | 0 → 0 | 0 → 0 |
| K-pop | 160 | 0.01751 → 0.01822 | 0 → 0 | 0 → 0 |
| Classical | 160 | 0.26163 → 0.24839 | 95 → 95 | 81 → 80 |

Country and short original-playlist sessions worsened. Classical recordings show particularly wide level variation. None of the short sessions repeated a track ID.

There were 2,952 paired first draws. All 1,176 fully measured draws agreed. Of 1,176 partially measured draws, 241 changed. Another 89 of 600 catalog draws changed. Changed selections alone do not indicate improved quality. These checks also included rock and metal, EDM, hip-hop, Hindi film and jazz. In a separate two-choice test with 25 seeds and hidden recordings by previously heard artists, average probability-weighted gap moved only from 0.07694 to 0.07676.

## How much should an artist connection count?

In a controlled challenge, ten unseen recordings competed across five broad groups. A prior radio list included different songs by two of their artists. In half of the trials those artists matched the current group. In the other half they came from another group. A second run supplied broad group tags for the prior completion and candidates. These labels were assigned for the test. Each condition had 240 draws per version across 24 starts.

| Prior list | Tags | Mean probability on current group | Draws from current group |
|---|---|---:|---:|
| Aligned | Absent | 36.24% → 22.03% | 84 → 59 |
| Misleading | Absent | 15.94% → 19.49% | 31 → 56 |
| Aligned | Supplied | 66.94% → 66.94% | 153 → 153 |
| Misleading | Supplied | 49.04% → 56.75% | 121 → 135 |

Weakening artist overlap protects against misleading suggestions but gives up useful recommendations when the prior list was right and no style tags are available. With supporting tags the aligned result held steady. The next useful test would measure how often real provider links are reliable and compare skips, completions and discoveries in actual sessions.
