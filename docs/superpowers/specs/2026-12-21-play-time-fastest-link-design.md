# Play-time fastest-link picker — design (2026-12-21)

## Intent and why

The viewer sees buffering on the TV. Measured on the user's own network
(2026-12-21, from the PC, same router):

- One episode's HubCloud page offered two real stream links: a Cloudflare R2
  signed link ("FSL server") and a pixeldrain link.
- R2: 270–360 KB/s (about 2.8 Mbps) on both of its edge IPs.
- pixeldrain: 1.5–1.8 MB/s (about 13 Mbps) on every IP of its pool.
- TTFB was similar for both (0.7–1.1 s), so a quick "ping" does not tell them
  apart. Only actual bytes do.

Today the resolvers return the **first** link that proves alive, in a fixed
priority order (`HubCloudResolver` tries pixeldrain-JS, then FSL/R2, then
pixel redirects, then Buzz; `FileHostResolver` returns the first FILE
candidate found). Which link that is does not depend on speed today. When R2
is the link that plays, the episode buffers even though a 5x faster link was
found on the same page.

Goal: when an episode is about to play, take every alive direct link the
normal resolve pass found, download a small chunk from each in parallel, and
hand the player the fastest working one. Nothing else in the app changes.

## Goals

- At play time only, compare all alive direct stream links found during one
  normal resolve pass and play the fastest.
- Cover every kind of direct link the resolvers can return today:
  - HubCloud: R2 signed link (FSL), pixeldrain API link, pixel-redirect final
    link, Buzz final link.
  - GDFlix (plain HTTP or browser): its minted CDN links, including the
    FastDL-family hosts (`fastdl-one.pages.dev`, `busycdn.instadl`,
    `instadl.rest`, workers.dev / R2 links).
  - Generic crawl: any other URL proved to serve video bytes.
- Keep the rest of the app byte-for-byte in behaviour: home feed, rows,
  search, detail, caches, server menu, server order, sticky server, fallback
  logic, T4A unlock, WebView sniffer, ExoPlayer settings, subtitles, skip
  windows.

## Non-goals

- No DNS changes, no changes to `Network` clients or system DNS.
- No new settings screen, toggle, or version bump.
- No change to which rows the server menu shows (still one row per HubCloud
  quality) or to their order.
- No mid-playback switching between links.
- No probe of HLS (`.m3u8`) links by chunk download (a manifest is not the
  video; HLS candidates keep the old priority order).
- No extra page fetches: candidates come from the same page hops the resolver
  already does.

## Constraints

- TV box: low RAM, few cores, Wi-Fi. The test must be small and bounded.
- Playback start may get slower by at most the test window (2.5 s) and only
  when 2 or more alive links exist. With one link: 0 ms extra.
- If the test fails, is inconclusive, or all links fail it, the old result
  (first alive link in priority order) plays. No new failure path.
- Signed links (R2, workers, CDN) are valid only for the session that minted
  them: the test must use the same OkHttp session/cookies the resolver used,
  and the winner must reach the player with exactly the headers the resolver
  built.
- Test connections must be closed before playback starts.
- No new library. Only OkHttp, coroutines, kotlinx.serialization already in
  the project.

## Approaches considered

1. **Collect all alive candidates in the resolvers + chunk speed test at play
   time (chosen).** The resolvers already build the candidate list; they
   simply return every proven-alive link instead of only the first. A small
   new `StreamSpeedTest` downloads up to 512 KB (max 2.5 s) from each in
   parallel and picks the highest bytes/second. Extra cost: up to ~2 MB of
   test bytes and up to 2.5 s before playback, only when 2+ links exist.
   Directly targets the measured cause (5x speed gap).
2. **Time-to-first-byte (TTFB) only.** No.
   Trade-off: near-zero bytes and time. But measured TTFB was 0.67–1.10 s for
   both R2 and pixeldrain while their throughput differed 5x, so TTFB cannot
   pick the fast link.
3. **Static preference (always prefer pixeldrain / FastDL over R2).** No.
   Trade-off: no measurement at all, but host speeds change by day and
   network, and GDFlix/FastDL links are minted per session with unknown
   quality. A fixed order can pick a dead-slow link.
4. **Start on the first link, switch mid-stream if it stalls.** No.
   Trade-off: touches the player state machine, resume position, subtitle
   reload and error paths; high risk of breaking playback for a modest gain.

## Detailed design

### 1. Candidate model

New small data class (in `me.desidubanime.tv.data.model`, next to
`Playable.Stream`):

```kotlin
data class StreamCandidate(
    val url: String,
    val headers: Map<String, String>,
    val isHls: Boolean,
    val label: String,   // "R2", "PixelDrain", "GDFlix", "FastDL", or host name
)
```

`toStream()` returns `Playable.Stream(url, headers, isHls)` with no subtitles
(hub links have no sidecar subtitles today; the WebView sniffer path, which
does collect subtitles, is unchanged).

`label` comes from the host/pattern: `cloudflarestorage`/`r2.dev` → "R2",
`pixeldrain` → "PixelDrain", `fastdl`/`busycdn`/`instadl` → "FastDL",
`gdflix` → "GDFlix", else the host name. Used only for the log line.

### 2. Resolvers return all alive candidates

- `HubCloudResolver.resolveCandidates(driveUrl): List<StreamCandidate>`
  - Same two hops as `resolve()`, same candidate list, same `servesVideo`
    liveness check and ZIP rejection.
  - Instead of returning the first alive one, keep every alive candidate (in
    the existing priority order), cap at 6.
  - Each candidate keeps the headers `resolve()` builds today (User-Agent,
    Referer = candidate origin).
  - `resolve()` becomes `resolveCandidates().firstOrNull()?.toStream()`.
- `FileHostResolver.resolveCandidates(pageUrl, hoster, budgetMs, browser):
  List<StreamCandidate>` — same flow as `resolve()`, changes only in what is
  returned:
  - HubCloud branch: returns `HubCloudResolver.resolveCandidates(...)`; only
    when that is empty does the generic crawl run (same as today).
  - GDFlix plain HTTP: return every candidate in `finalCandidates` that proves
    `Verdict.FILE` (today the loop returns the first). Cap 6.
  - GDFlix browser capture, FilePress API, T4A/tw unlock: single URL → list
    of 1.
  - Generic crawl / `probeAll`: do not cancel the rest of a batch on the
    first FILE; collect every FILE of the batch (cap 6) and stop there (do
    not descend further once a file is found). Pages still descend as today
    when no FILE is found.
  - `resolve()` becomes `resolveCandidates().firstOrNull()?.toStream()`.
    Its behaviour and signature stay the same for all existing callers
    (`TwUnlockScreen`, etc.).

### 3. New `StreamSpeedTest`

Location: `app/src/main/java/me/desidubanime/tv/player/StreamSpeedTest.kt`.
Pure Kotlin + OkHttp, no Android classes, so a debug JVM check can run it.

```kotlin
object StreamSpeedTest {
    data class Sample(val candidate: StreamCandidate, val ok: Boolean,
                      val bytes: Long, val ms: Long, val kbps: Long)
    suspend fun sample(candidates: List<StreamCandidate>,
                       windowMs: Long = 2_500,
                       chunkBytes: Int = 512 * 1024): List<Sample>
    fun best(samples: List<Sample>): StreamCandidate?   // pure, testable
}
```

Rules:
- Each candidate: HTTP GET with `Range: bytes=0-<chunkBytes-1>`, the
  candidate's headers plus User-Agent, connect timeout 2 s, read timeout =
  window. Client: `FileHostResolver`'s session client (same `SessionJar`
  cookies) or a shared candidate client with the same cookie jar.
- All candidates start at once (cap 4 candidates are collected and tested
  in parallel).
- **Early exit (speed tweak approved by the user's "as fast as possible"
  request):** the first candidate to receive the whole 256 KB chunk is the
  fastest and wins immediately; the other downloads are cancelled at once.
  On a typical episode the test therefore takes about the fast link's chunk
  time (well under a second), not the full 2.5 s window. A 256 KB chunk is
  used (was 512 KB in the first draft) for the same reason.
- Read in 16 KB blocks until `chunkBytes` or the window ends. A 2xx response
  whose body starts like an HTML page (and lacks a large `Content-Range`
  total) is not a stream → `ok = false` (same rule as `verdictOf`).
- `kbps = bytes * 1000 / elapsedMs` over the actual sampling time.
- `best()`: highest `kbps` among `ok` samples; equal scores keep the earlier
  candidate (original priority order, stable). Returns null when no sample is
  ok.
- `isHls` candidates are not sampled and do not win by measurement; if every
  candidate is HLS, return the first one.
- The test client uses its own OkHttp connection pool and closes every
  response body at the end of the window (`use` / `close`), so ExoPlayer
  opens a fresh connection to the winner.

### 4. Player integration (play time only)

Only `PlayerViewModel.resolveOption` changes. It keeps returning
`Playable.Stream?`, so `autoResolve`, `raceForStream`, `selectOption`
fallthrough, sticky label, error messages and `fetchSkipWindows` need no
edit.

Hub path (inside the existing `withTimeoutOrNull(timeoutMs)`):

1. `val list = FileHostResolver.resolveCandidates(option.embedUrl,
   option.hoster, timeoutMs, browser)`.
2. `list.isEmpty()` → null (same as today).
3. `list.size == 1` or single candidate is HLS → play `list[0]` (0 ms extra).
4. Else `val samples = StreamSpeedTest.sample(list)`; `val pick =
   StreamSpeedTest.best(samples) ?: list.first()`.
5. Log one line per sample: `speed: <label> <kbps> KB/s (<bytes> b in
   <ms> ms)` and a final `speed: chose <label> over <n-1> other(s)` in the
   existing "resolve" log category (visible in Settings → Server log).
6. Return `pick.toStream()`.

The total time added to a play start is at most the 2.5 s window; link
resolution budget is unchanged (the speed test runs after the budgeted
resolve, before returning to the UI).

Untouched paths: T4A unlock reuse, WebView embed fallback (sniffer), live
TV rows, `PlayerScreen` / ExoPlayer construction.

### 5. What does not change

- `AnimeRepository`, `HomeRows`, `FeedCacheStore`, caches and cache versions.
- `PlayOption`, server menu rows, `OPTION_ORDER`, `orderByPreference`,
  `isDown` memo, retired hosts, `PARALLEL_RESOLVES`, browser unlock limits.
- `StreamResolver` (WebView sniffer), `FileHostBrowser`, `TwUnlockScreen`.
- `PlayerScreen` (buffers, timeouts, subtitles), `MkvChapters`.
- `Network` clients and DNS.
- Version stays 1.4.2 / versionCode 25 until a separate publish request.

## Verification plan

1. **New debug check `:app:streamPickCheck`** (debug source set, like the
   other checks, added in `tools/search_check/check.init.gradle`):
   - Starts a loopback `com.sun.net.httpserver.HttpServer` with three
     endpoints: fast (no throttle), slow (sleeps per chunk), HTML page, dead
     (closes connection).
   - Runs `StreamSpeedTest.sample` + `best` against them:
     - fast wins over slow;
     - tie keeps the earlier candidate;
     - HTML page and dead endpoint are never chosen;
     - all-bad returns null (player falls back to first);
     - one candidate is not sampled.
   - No internet needed; deterministic enough with wide speed gaps
     (fast = unthrottled loopback, slow = 200 ms sleep per 16 KB block).
2. **Existing checks stay green**: `:app:searchCheck`,
   `:app:homeRowsCheck`, `:app:adhParseCheck`, `:app:rowsLiveCheck`.
3. **Build**: `:app:assembleDebug` with the same 1 GB Gradle settings; check
   `aapt2 dump badging` (1.4.2 / 25) and sha256.
4. **Live sanity probe** (Python, same router): rerun the chunk measurement on
   a fresh HubCloud page to confirm the link speed gap still exists; record
   numbers.
5. **TV-side check (user)**: Settings → Server log shows the `speed:` lines
   with each link's measured KB/s and the chosen one. On-screen playback
   cannot be tested here (no adb device, emulator cannot boot).

## Builder review notes (self-check)

- Answered by the project: the resolvers already build candidate lists and
  prove liveness; the player is the only caller that should use the fastest
  pick; other callers keep the single first result.
- Calls made by the builder (sizing, tunable in code):
  - Window 2.5 s, chunk 512 KB, parallel cap 4, candidates cap 6: bounded
    cost (≤ 2 MB, ≤ 2.5 s) and large enough to separate 2.8 Mbps from
    13 Mbps.
  - Score is bytes/second, not TTFB: measured TTFB does not separate the
    links.
  - Ties and all-failed tests fall back to the existing priority order.
  - HLS links are not chunk-tested.
  - Logging goes to the existing DebugLog "resolve" category rather than a
    new UI element.
- Left to the user: whether to publish a new version after implementation,
  and whether the 2.5 s test window before playback is acceptable on the TV.
