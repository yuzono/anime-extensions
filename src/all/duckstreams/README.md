# DuckStreams module

Phase 1 bridge between AnymeX and a Stremio-protocol stream addon configured for Duck Streams / AIOStreams + TorBox.

## Settings

- `Duck Streams manifest URL`: the first line supplies streams; any additional lines are checked for subtitle resources. Each line must be an `https://.../manifest.json` URL (`stremio://` is also accepted and normalized). Invalid lines are rejected before saving.
- `Metadata manifest URL`: optional; defaults to the selected AIOMetadata Stremio add-on. Catalog search, title details, season/episode data, and IMDb ratings come from this metadata provider. If the default provider is unreachable or its manifest fails to load, the extension falls back to the built-in Cinemeta manifest and endpoints for up to 60 seconds, then retries AIOMetadata; an explicit custom URL never falls back silently.
- `Preferred language`: defaults to `en`; matching stream metadata is marked preferred and matching subtitle tracks are listed first. Leave blank to disable prioritization.
- `Preferred subtitle language`: optional separate language priority list for subtitle ordering (for example `en, ja, pt-BR`). Earlier languages are ordered first. Leave blank to reuse `Preferred language`.
- `Stream title style`: defaults to `Minimal (iOS-style)` - a quiet two-line label with monochrome glyph icons and light separators instead of colour emoji. Choose `Emoji` for the badge-style icons. Labels keep only what helps pick a source (resolution, size, compact language codes, HTTP/torrent, format, group, indexer), so they stay readable when the host app uppercases or wraps them. The host app draws the source list itself, so glass/icon rendering is controlled there.
- `Show stream diagnostics`: off by default. When enabled, logs canonical media resolution, episode mapping (`media-resolve`, `episode-map`, `stream-map`), stream filtering, subtitle add-on/fallback decisions, and appends episode id info to source labels for troubleshooting.
- `Show unverified torrents`: off by default. Includes torrents whose filename does not confirm the selected episode or are season packs; such entries get an `Unverified` marker.
- `OpenSubtitles v3 fallback`: on by default. Disable it to query only your configured add-ons and the metadata manifest for subtitles.
- `Release-specific subtitle requests`: on by default. Sends release filename, video hash, and size extras (`filename`, `videoHash`, `videoSize`) to subtitle add-ons for closer matches while keeping a shared fallback request for every source. Season-pack/batch filenames are not sent as single-video filenames.
- `Show HTTP streams`: on by default. Disable to show only torrent/P2P sources.
- `Minimum stream resolution`: `Any resolution` by default; can hide streams below 720p, 1080p, or require 2160p. Streams without a recognizable resolution are kept so search results stay usable.
- `Show anime specials`: off by default. When enabled, season-0 OVAs/specials are appended after regular anime episodes with their own season-0 playback coordinates instead of interrupting continuous episode numbering.
- `Test manifests`: fetches every configured stream manifest, the metadata manifest, and OpenSubtitles v3 when enabled, then reports which loaded, their addon names, and supported resources (`streams`, `subtitles`, `meta`, `catalogs`) or the error for failures.
- Changing any setting clears the session caches (manifests, metadata, catalogs, streams, subtitles) so the new value applies immediately without restarting the app.

## Catalogs, search, and network

- Search (`getSearchAnime`) queries every catalog that advertises the Stremio `search` extra in parallel (bounded concurrency), ranks strict title matches first, then fuzzy/provider-resolved matches, and supports pagination through Stremio `skip` extras. Search and title-resolution fallbacks share one ranking/dedupe path: series wins same-title movie ties unless the host Type filter asks for movies, and catalog entries whose declared movie/series type conflicts with the catalog are rejected.
- Canonical media identity is normalized media type plus provider id. Titles and aliases are discovery hints; metadata whose id or movie/series type does not match the requested identity is rejected rather than mapped onto another title.
- Popular and Latest pages aggregate media catalogs with per-catalog `skip` cursors and stable round-robin interleaving, so page boundaries stay consistent when catalogs return different page sizes or grow at different rates. Catalog fetches are deduplicated and paged until the requested page is filled or catalogs are exhausted. Latest prefers catalogs that advertise `lastVideos` (recently updated entries), falling back to all media catalogs when none do.
- Catalog filters are exposed through the host filter screen: `Type` (Any/Series/Movie), `Genre` (comma-separated, matches any), `Year` (`2024` or a range such as `2020-2024`), and `Catalog` (matches catalog id or name).
- Metadata, catalog, stream, and subtitle responses use short-lived in-memory TTL caches keyed by manifest/addon URL, normalized media type, metadata namespace, canonical id, and season/episode/absolute coordinates (15 min manifests, 10 min metadata/subtitles, 5 min catalogs, 2 min streams) on top of OkHttp caching. Requests retry once with a short backoff only for transient IO/timeout and 5xx failures (4xx responses fail immediately), are rate-limited (30 requests/second), and cap parallel addon/catalog/subtitle requests.
- Addon manifests are cached per preference value with a 15-minute TTL; failed/empty manifest loads are not cached, so the next attempt can recover. The default metadata provider's Cinemeta fallback is cached for only 60 seconds so a brief outage does not pin the fallback for the full TTL. Manual preference changes invalidate everything.

## Subtitles

- Subtitles come from the release itself when the stream response includes them, then from configured addons that advertise the Stremio `subtitles` resource, then from the metadata manifest when it provides subtitles, and finally from OpenSubtitles v3 when enabled.
- Requests include the release filename, video hash, and size when available; up to three distinct release extras are queried concurrently alongside the shared fallback. OpenSubtitles v3 is skipped for release-specific extras because it ignores them, and the shared request still queries it.
- `Track.lang` labels include forced/SDH flags when the addon provides them and append the provider name, e.g. `English [Forced, Addon Name]`. Language detection and preferred-language ordering still recognize the base language.
- When the same subtitle URL appears with different regional/case language tags (`en`, `eng`, `en-US`, `English`), only the first track is kept; preferred-language tracks are listed first in priority-list order. Stream labels show a compact subtitle availability hint such as `◌ 3 subs · EN/JA`.
- **Host-side limits (not fixable in an extension):** sidecar `.srt`/`.ass` files packed inside a torrent are not surfaced because AnymeX/TorrServer filters the file list to video; embedded MKV subtitles come from the player's Embedded tab, not the extension; the host Source-tab subtitle-provider display and lazy per-video subtitle loading are controlled by the app. Torrent releases expose subtitles that AnymeX/TorrServer provide with the stream.

## Episodes and stream labels

- Episode lists merge duplicate season/episode entries, keep scheduled/unaired episodes that have a real release/overview, and skip unavailable placeholder entries (for example an announced next season listed only as an unreleased `Episode 1`). Placeholder entries without availability, air date, or overview are skipped while real and scheduled episodes are kept.
- Release timestamps from metadata are stored as `SEpisode.date_upload`, so the host can show air dates, and anime season lists remain one continuous numbered list without a season selector while TV/movies keep season grouping.
- Per-season metadata entries whose title names a season (for example `Show Season 2`) use that season for episode matching, labels, and subtitles, and continue anime episode numbering from earlier seasons when the metadata provider returns the full series. Release names may use `S02E01`, `S02 - 01`, `2x01`, `Season 2 Episode 1`, or absolute episode numbers. Series-absolute anime coordinates come only from provider video ids (`kitsu:…:N` stored as an explicit `a:` URL coordinate); TVDB season/episode coordinates and arithmetic offsets never become absolute numbers. A TVDB entry may upgrade to a same-IMDb anime entry only when the anime entry supplies absolute ids and at least as many regular episodes. Torrents inside a season-pack folder still match when the selected file (`fileIdx` or direct URL) explicitly names a single episode.
- Streams whose filename explicitly names another episode are rejected even when `Show unverified torrents` is enabled; that setting only allows unlabelled/pack candidates. When no verified stream remains, playback fails explicitly with the requested identity and mapping instead of playing a different episode.
- Stream titles use extracted, testable helpers for duration, resolution (highest detected label wins), size (TB/GiB/GB/MiB/MB/KiB/KB), bitrate (Mbps/kbps, or derived from size and duration), and format. Deduplication groups by URL/info hash/file index/resolution/language and keeps the candidate with the best bitrate, size, attached subtitles, and release extras.
- Ratings supplied by metadata are included in the extension description. The host's separate rating badge is not extension-controlled by the available `SAnime` API.

## Commands

```bash
./gradlew :src:all:duckstreams:compileDebugKotlin
./gradlew :src:all:duckstreams:assembleRelease
./gradlew :src:all:duckstreams:testDebugUnitTest
```

See the repository [README](../../../README.md) for setup and [DEBUG.md](../../../DEBUG.md) for diagnostics.
