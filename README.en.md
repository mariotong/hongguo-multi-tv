# Hongguo Multi-TV (Android TV Client)

<p align="center">
  <b>7-in-1 Unified Streaming Client for Android TV & Tablets</b><br/>
  Hongguo Short Dramas · Douyin · Bilibili · YouTube · TikTok · Renren · MyTV (TVBox / Live / WebDAV)
</p>

<p align="center">
  <a href="README.md">简体中文文档</a> ·
  <a href="https://github.com/mariotong/hongguo-multi-tv-openapi">Companion OpenAPI Backend →</a> ·
  <a href="LICENSE">Apache-2.0 License</a>
</p>

---

## Overview

**Hongguo Multi-TV** is a native **Kotlin + Jetpack Compose for TV + AndroidX Media3 (ExoPlayer)** client (`minSdk 23`, Android 6.0+) that unifies **7 streaming platforms** into a single remote-friendly TV interface.

Paired with **[hongguo-multi-tv-openapi](https://github.com/mariotong/hongguo-multi-tv-openapi)**, the TV app requires **no bundled NDK `.so` binary**—simply point it at your self-hosted OpenAPI endpoint and Bearer key to share persistent server-side logins, stream 1080P/4K progressive/HLS/DASH video, and switch episodes in ~90 ms.

![Mode Picker](docs/screenshots/01-mode-picker.png)

| Overseas dramas: All | Overseas dramas: bilingual subtitles |
| :---: | :---: |
| ![Overseas All](docs/screenshots/11-overseas-all.png) | ![Bilingual subtitles](docs/screenshots/15-overseas-player.png) |

## Key Highlights

- **7 Platforms in One App**: Hongguo Short Dramas & Comics (`Grid` + `Immersive Feed` modes), Douyin, Bilibili, YouTube, TikTok, Renren Video, and MyTV (TVBox subscriptions, live TV channels, WebDAV / OpenList cloud drives).
- **Overseas Short Dramas**: 17 APIShort platforms (PineDrama, DramaBox, ReelShort, NetShort, DramaWave, GoodShort, StardustTV, …) behind the Hongguo OpenAPI short-drama gateway. Tabs:
  - **All**: an endless feed per platform.
  - **Gay**: a cross-platform list of about 2,600 BL dramas, one entry per drama.
  - **Watch history**: kept on the server, no login needed.
  - Each platform's own feeds.

  Search covers every platform at once, and Chinese keywords are translated first. Subtitles are bilingual: English on top in larger type, Chinese below. Episodes without subtitle tracks are transcribed on the server with Groq Whisper, one sentence per cue.
- **Sub-100ms Transitions**: Dual-track prefetching (next episode + next drama in feed) with leading media segment preloading and a bounded 12 MB buffer budget tailored for low-RAM TV boxes.
- **Exact Episode & Second Resume**: Saves playback position every 5 seconds and on pause/switch/exit; resumes unfinished episodes to the exact second or advances automatically to the next episode.
- **Minimalist 5-Key Remote + Touch Adaptive**: Full episode grid, live per-episode comments, series info sheet, playback speed (`0.75×–2×`), quality, danmaku, aspect ratio, and sleep timer—all reachable with D-Pad + OK + Back (no physical `MENU` button required), plus full touch gestures on tablets.

## Quick Build

```bash
git clone https://github.com/mariotong/hongguo-multi-tv.git
cd hongguo-multi-tv
./scripts/build-tv.sh debug
```

Configure your server URL and Bearer API Key in **Settings → OpenAPI Service & Key** inside the app (or pass `MULTI_TV_OPENAPI_URL` and `MULTI_TV_API_KEY` at build time). See [README.md](README.md) for full documentation and screenshots.

## License

Licensed under the [Apache License 2.0](LICENSE). Derivative work based on [MyDouyin](https://github.com/margbug01/MyDouyin).
