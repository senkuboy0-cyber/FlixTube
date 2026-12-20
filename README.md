# FlixTube

CloudStream extension repository that adds a YouTube provider.

## What it does

- Home page rows built from curated video searches: live streams, trailers, full
  movies, music, clips, anime and web series - every row paginated.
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
