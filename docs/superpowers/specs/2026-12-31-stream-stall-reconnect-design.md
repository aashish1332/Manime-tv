# Stream stall reconnect — design (2026-12-31)

## Intent and why

User report (Rurouni Kenshin S1 episode 12, HubCloud): playback buffered for
long stretches, then the app showed an error on every HubCloud server for that
episode. Only clearing the app from RAM fixed it.

Wanted: when playback stalls, the app reconnects to the same server and fills
the buffer again without stopping the video. After an error, Retry or another
server must work without an app restart.

## What the code did (checked)

- `StreamHttp.client`: connect timeout 6 s, read timeout 15 s.
- ExoPlayer default retry policy retried a failed read 3 times.
- `PlayerScreen` retried `onPlayerError` 3 more times with `seekTo` + `prepare`.
- Then `PlayerViewModel.reportPlaybackFailure` cleared `playable`. The player
  was released (so `exo` became null).
- On the error card, Retry and server pick passed `exo?.currentPosition ?: 0`:
  the position was lost and playback restarted at 0.
- Nothing unpinned the DNS address or cleared pooled connections on failure.
- Not verified: TV runtime logs. The PC network (Cloudflare WARP) cannot test
  the TV's path, so the exact cause of the stall is not measured.

## Approaches

1. **A. Reconnect to the same URL (chosen).** Keep the player and its buffer.
   More read retries with a fresh connection and a fresh DNS check for every
   attempt. Save the failed position for Retry and server pick. Low risk.
2. B. A plus automatic switch to another direct link of the same HubCloud row.
   Higher risk: changes the link under the player, subtitle reload and
   position handling needed. Not chosen.
3. C. Merge two stream links into one source. Most seamless, most complex.
   Not chosen.

## Design (A)

- New `player/StreamRetryPolicy.kt`: `StreamRetryRule` (pure) and
  `StreamRetryPolicy` (Media3 `LoadErrorHandlingPolicy`).
  - Up to 8 retries, wait 1 s, 2 s, ... capped at 5 s.
  - Retry only network errors (`IOException`) and temporary HTTP codes
    (408, 429, 5xx). A 403/404 (expired signed link) or a non-network error
    gives up at once.
- `StreamHttp.onLoadFailed(url, headers, attempt)`:
  - Unpin the host's DNS address in `SmartDns`.
  - Clear idle pooled connections of `StreamHttp.client`.
  - For the first attempts, measure the host's addresses again in the
    background (`SmartDnsProbe.pick`) so the next attempt can use a fresh,
    faster address.
  - Log under the `stream` area.
- `PlayerScreen.rememberStreamPlayer`:
  - Install `StreamRetryPolicy` on the media source factory.
  - `onPlayerError` calls `onLoadFailed`, keeps up to 3 `prepare()` retries
    for network errors, and passes the current position to `onDead`.
  - `onDead(code, positionMs)` saves the position in `resumeAfterErrorMs`.
  - Retry, server list, controls pick and menu pick resume from the live
    position or, when the player is gone, from `resumeAfterErrorMs`.
- `PlayerViewModel.reportPlaybackFailure`: calls
  `StreamHttp.onLoadFailed` for the failed stream too, so the next server
  choice starts with fresh DNS and connections.

## Non-goals

- No automatic switch to a different server or link.
- No change to buffer sizes, server order, or which rows are shown.
- No new library, no settings toggle.
