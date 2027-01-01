# MKV sync

Fixes direct MKV files whose dub plays out of sync because the file lost the offset between that audio track and
the video. It needs the same video as HLS with the right offset to compare with, and works for streaming, seeking and
downloads.

## When to use it

Use it when all of these are true:

- A site offers the same episode as HLS and as a direct MKV.
- The dub is in sync in the HLS version, but early or late by a constant amount in the MKV, in every player.
- `ffprobe -show_entries stream=index,start_time:stream_tags=language` shows that audio track starting at another time
  than in the HLS version. A site that joins separate video and audio streams into an MKV can lose this offset.

It doesn't help when the HLS version is out of sync too, when the delay grows during the episode, or for MP4 files.
If only the HLS version is out of sync, check that its audio stays in the master playlist instead of `audioTracks`:
players start separate tracks at 0:00.

Re:ANIME uses it for FlixCloud's download entries.

## Usage

```kotlin
private val mkvSync = MkvSyncInterceptor()

override val streamInterceptors = listOf(mkvSync)

// In resolveVideo, once the MKV url is known:
mkvSync.sync(mkvUrl, headers) { HlsOffsets.probe(client, masterPlaylistUrl, headers) }
```

`sync` compares when each audio track starts in both, matching tracks by language, with a few small requests. Files that
are fine, and any failure or timeout, leave the MKV playing directly. Otherwise `MkvSyncInterceptor` shifts the
timestamps of the affected tracks as the file is read, without changing its size.

## Limits

- The HLS stream needs separate audio playlists with MPEG-TS segments (plain or AES-128), each in its own file.
- Differences between the two under 150 ms or over 10 seconds are left alone.
- The MKV is fetched without the app's cookies and Cloudflare handling. Give the `Video` the `headers` it needs.
- The 64 most recently used files are remembered until the app process ends. Resolve the video again after that.

Run the tests with `./gradlew :lib:mkvsync:testDebugUnitTest`.
