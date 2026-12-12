# Snagly Android (v2.6.3)

Native Android port of **Snagly** built with Kotlin, Jetpack Compose, WindowManager Floating Bubble, WorkManager, native `MediaExtractor`/`MediaMuxer` remuxing, and AndroidX Media3 Transformer.

## What Was Fixed & Added

1. **Background Detection & Resolution Extraction (`VideoExtractor`, `BackgroundWebSniffer`, `Mp4BoxProbe`, `HlsDashParser`)**
   - Added a headless background `WebView` sniffer (`shouldInterceptRequest` + `fetch`/`XHR`/DOM hooks + `CookieManager`) alongside static HTML/script unescaping, `<iframe>` inspection, KVS deobfuscation, and Vimeo config resolution.
   - Probes MP4 `moov/trak/tkhd` headers (head & tail 256 KB ranges) and sibling resolution tiers (`_1080p`, `_720p`, `_480p`, `_360p`), plus sibling `master.m3u8` lookup and DASH `<MPD>` resolution parsing.
   - Captures and preserves `Referer`, `Origin`, `User-Agent`, and `Cookie` headers through Room & `WorkManager`.

2. **Working Downloads & Muxing (`DownloadWorker`, `StreamMuxer`)**
   - Sends captured CDN headers with automatic cookie-less fallback on `401`/`403` and rejects HTML/JSON error pages before saving.
   - Downloads concurrent HLS segments with `#EXT-X-MAP`, `#EXT-X-KEY` (`AES-128`), `#EXT-X-BYTERANGE`, and paired `#EXT-X-MEDIA:TYPE=AUDIO` tracks, then remuxes `.ts` -> `.mp4` natively via `StreamMuxer`.
   - Downloads DASH `<SegmentTemplate>` / `<SegmentTimeline>` / `<BaseURL>` video + audio tracks and extracts real `.m4a` files for Audio-only chips.

3. **Play-Store-Compliant URL Capture & Permission Popups**
   - Added an **In-App Browser** tab (`BrowserScreen`) with automatic live background detection and a one-tap Download sheet.
   - Added **Share Sheet (`ACTION_SEND`)** receiver so sharing a page from Chrome/browsers auto-fills Snagly and triggers detection.
   - Auto-fills valid clipboard URLs when expanding the floating bubble.
   - Prompts standard OS runtime permission popups automatically on launch (`POST_NOTIFICATIONS` on Android 13+), removes unnecessary Android 10+ storage blockers (`MediaStore`), and shows an explanation dialog before opening Snagly's single overlay toggle (`SYSTEM_ALERT_WINDOW`).

## Building the APK

- Push the contents of `android-snagly/` to GitHub to trigger `.github/workflows/build-apk.yml`, or open `android-snagly/` directly in **Android Studio Ladybug (2024.2.1+)** with JDK 17.
