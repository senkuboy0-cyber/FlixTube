# FlixTube

CloudStream extension repository that adds a YouTube provider.

## What it does

- Home page rows built from curated video searches: live streams, trailers, full
  movies, music, clips, anime and web series - every row paginated.
- A **Muse India** category that lists the videos tab of the channel
  (@museindiachannel). The channel is geo-locked to India: with an India proxy
  configured the listing and its playback flow through it, without one the
  category falls back to the channel RSS feed (latest 15 videos, which is never
  geo-blocked).
- Full paginated video search.
- Video details with description, channel thumbnail, duration and related videos.
- Playback through the YouTube InnerTube API using device client profiles:
  - progressive MP4 streams issued for the Android VR client
  - adaptive HLS streams (144p up to 4K) issued for the iOS client
- A small localhost server inside the plugin (see `HlsProxy.kt`) that serves the
  HLS playback: every fixed quality is offered as a "mini master" with its audio
  rendition attached, because the raw variant playlists YouTube issues are
  video-only and play without sound. Segments stream through unchanged, so the
  server only ever touches playlists.
- Closed captions of the video served as WebVTT subtitles.

## India proxy (Muse India category)

Set the address of an HTTP proxy with an Indian exit IP in `HlsProxy.kt`:

```kotlin
@Volatile
var indiaProxyUrl: String? = null   // e.g. "http://user:pass@india-host:8080"
```

When it is set, the Muse India category (listing, continuation pages, player
requests, HLS playlists and media segments) is fetched through that proxy.

**Free proxy pool (default).** Without an explicit proxy the plugin scrapes the
freshest India proxies from [free-proxy-list.net](https://free-proxy-list.net/)
every ~90 seconds on a background thread, verifies each candidate against
YouTube and rotates. Verified candidates whose exit IP YouTube itself
classifies as `IN` unlock the category; cloud ranges that verify but end up
classified non-India are only used as a relay fallback, and the category falls
back to the RSS list (latest 15 videos) when nothing unlocks the geo wall.

## Install in CloudStream

1. Open CloudStream -> Settings -> Extensions -> Add repository.
2. Paste this repository URL:

   ```
   https://raw.githubusercontent.com/senkuboy0-cyber/FlixTube/builds/repo.json
   ```

3. Install the **YouTube** extension.

## Build

The GitHub workflow builds the plugin on every push and publishes the `.cs3`
file and `plugins.json` to the `builds` branch.

```bash
./gradlew YouTube:make
```

## Notes

- Some videos are protected by YouTube's bot detection. When every playback
  client of the extension is blocked for a video, no links can be resolved for
  it; this depends on the network the request comes from and is not fixable
  client-side.
- All code in this repository is written from scratch; no third-party client
  library is bundled.
