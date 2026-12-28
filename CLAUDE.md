# Kixtra

An Android client for Kick, like Xtra is for Twitch. There's no login and no accounts: follows, positions and settings stay on the device. Written in Kotlin with Jetpack Compose and Media3 (ExoPlayer), using OkHttp, kotlinx-serialization (the `JsonElement` API only, no plugin) and Coil 3.

## Build and release
- CI (`.github/workflows/build.yml`) builds a signed release on every push to `main` and publishes it to the `latest` GitHub release. The build number is the CI run number.
- Signing uses the repo secrets `KIXTRA_KEYSTORE_B64` and `KIXTRA_KEYSTORE_PASSWORD`. Without them a local build falls back to the debug key.
- Release builds run through R8 (`isMinifyEnabled` and `isShrinkResources`). The WebView JS bridge is kept in `app/proguard-rules.pro`.
- Local builds: the kixtra cloud environment allows `dl.google.com`, so the Android SDK can be installed (cmdline-tools, `platforms;android-37.0`) and `./gradlew assembleDebug` run (the environment's setup script does this). There is no KVM, so no emulator.
- To find build errors in CI logs: `gh run view <id> --log-failed | grep -E " e: |What went wrong" -A3`.
- The user tests on a real phone. A build passing CI isn't proof that something works, so say what hasn't been tested on a device.

## Layout (`app/src/main/java/com/drzenith/kixtra`)
- `net/KickApi.kt`: every Kick endpoint, parsed leniently with the helpers in `JsonExt.kt`.
- `net/Http.kt`: OkHttp, with `WebFetcher` (a hidden WebView) as a fallback when Cloudflare blocks a host.
- `player/PlayerController.kt`: owns the single ExoPlayer. It also handles live VODs, the live point and LIVE state, the end of a stream and raids, quality, seeks from the seek bar and resume positions.
- `player/KickHls.kt`: which quality is downloaded (`QualityPicker`: Auto, a picked quality, sound only, the floating window, what the phone can decode at high speed) and the playlist parser for Kick's recordings.
- `player/KickRenderers.kt`: the decoders. Skips frames nothing depends on when they wouldn't be seen (above 2x, late, or on the way to a seek), before they're decoded.
- `player/ScrubThumbs.kt`: the preview pictures on the seek bar.
- `player/PlayerScreen.kt`, `PlayerSheet.kt`: the player UI, plus the expanded and mini player overlay and its drag/collapse animation.
- `chat/`: `PusherSocket` (one ref-counted socket per channel; live chat subscribes to `chatrooms.{id}.v2`, `StreamEvents` to `channel.{id}`), `LiveChat`, `ReplayChat` (history API), `StreamEvents` (stream stopped and raid events), and `ChatPanel`/`ChatView`.
- `data/Store.kt`: SharedPreferences. Resume positions have their own `positions` file, keyed by video id and pruned after 60 days.
- `ui/`: the screens, `Nav.kt` (`Paged`/`Loadable` state and the back stack) and `Actions.kt`.

## How Kick works (as of Dec 2026, undocumented, changes often)
- **One id per stream.** `web.kick.com/api/v1` uses a single UUID for a livestream and its video, both while live and after it ends. Resume positions are keyed by that id.
- **Videos:** `web.kick.com/api/v1/channels/{channelId}/videos` lists about 30 days of videos, including the live one, with `is_live`. It has no pagination. `.../videos/{id}` gives the video's `recording_url`.
- **Recording link:** `recording_url` is a plain `stream.kick.com/.../media/hls/master.m3u8` playlist. It grows while the stream is live and becomes the finished VOD when it ends, so no switch is needed. Its media playlists are `PLAYLIST-TYPE:EVENT` and end in `#EXT-X-ENDLIST` even while live (verified Dec 2026), so a live and a finished one look the same; only the API's `is_live` tells them apart. While live, the app strips `ENDLIST` (see `KickPlaylistParserFactory`), which is required, and stops stripping once the stream ends.
- **Live point:** a live recording grows in batches of 2-4 segments every ~20-50 s, so its newest video trails real time by ~1 s just after a batch and up to ~46 s just before the next (16 streams, Dec 2026). The app's live point is a fixed delay behind real time (from the playlist's `PROGRAM-DATE-TIME`, via ExoPlayer's `currentLiveOffset`): 50 s, or deeper if a stream lags more. Measuring from the end of the playlist instead stutters, because the end jumps in batches.
- **Segments:** ~10 s (up to 12.5 s, ~10.5 MB at 1080p60), with a keyframe every 2 s. Every one starts with a keyframe (450 checked, 18 streams, all qualities), but the playlists lack `EXT-X-INDEPENDENT-SEGMENTS`, so the app's parser adds it: without it, each quality change downloads a segment twice and seeks can't snap to segment starts.
- **Frames:** 1080p60 is the streamer's own encode. In 5 of 7 streams (Dec 2026) no other frame depends on ~65% of its frames (`nal_ref_idc` 0), so they can be dropped without decoding them; that halves the cost, with no errors in a strict decoder. 720p60 and 480p30 and below are Kick's encodes and have none.
- **Sound:** it's muxed into every quality, so there's no sound-only stream. 480p and up carry the same AAC; 360p and 160p have it re-encoded at ~50-65 kbps. With the picture off (Audio only, background) the app downloads 480p.
- **Scrub thumbnails:** recordings get one full 1080p JPEG per minute, live or finished: `.../media/thumbnails/thumb<n>.jpg` (~175 KB, *n* = minute). Finished VODs up to ~Dec 14, 2026 also have sprite sheets, `thumbnail-sheet-<n>.webp` (5×50 tiles of 180×101, 250 per sheet, ~800 KB); the ones checked from Dec 15 on don't (403). Videos without either (signed playlists) show only the time while scrubbing; there is deliberately no video-frame fallback.
- **Signed playlist (fallback):** `POST web.kick.com/api/v1/stream/{id}/playback` returns a signed playlist that expires.
- **Live status:** `web.kick.com/api/v1/channels/{slug}/livestream` returns `{"data":{}}` when offline.
- **Channel info:** `kick.com/api/v2/channels/{slug}` is still used for profile, chatroom, viewers and `playback_url`, which is the plain low-latency live stream. Its old video list fields (`vod_id`, `source`) are gone.
- **Live streams list:** `web.kick.com/api/v1/livestreams` uses UUID `id`s.
- **Chat:**
  - Live chat comes from Pusher `chatrooms.{chatroomId}.v2`, with the app key from `.../realtime/channels/{id}/chat/connection`.
  - Replay uses `web.kick.com/api/v1/chat/{channelId}/history?start_time=`.
- **Stream events (Pusher):** `App\Events\StopStreamBroadcast` on `channel.{id}` when a stream ends (verified). A raid is `App\Events\ChatMoveToSupportedChannelEvent` on the raider's `channel.{id}`, with the target in `hosted.slug` (and top-level `slug`); the target's chatroom gets `StreamHostEvent` (`host_username`, `number_viewers`). All verified Dec 2026.

## Conventions and preferences
- The user sometimes watches in picture-in-picture over other apps, at 2x-4x. There the app downloads 720p at most, and 480p from 2x on (even if a higher quality is picked), and drops chat after 10 s.
- The user wants a polished Xtra-like UX. Keep UI text short and plain (for example "Stream ended" and nothing more).
- No login or account features.
- Keep the code lean: remove workarounds once Kick no longer needs them, and keep comments explaining why.
- Commit and push to `main`, wait for CI, then tell the user the build number and what to test.
