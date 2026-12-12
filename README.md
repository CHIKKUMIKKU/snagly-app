# Snagly Android (Kotlin + Jetpack Compose + WindowManager Overlay)

Native Android port of **Snagly** featuring a persistent draggable floating bubble overlay, expandable Floating Tab workflow, `BlockedSites` + DRM safety checks, concurrent bulk downloads via `WorkManager`, on-device start/end trimming via **AndroidX Media3 Transformer**, and **Google AdMob Adaptive Banner Ads** (strictly inside the main app screens).

---

## Project Structure

```text
android-snagly/
├── README.md
├── settings.gradle.kts
├── build.gradle.kts
├── gradle/
│   └── libs.versions.toml
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/
        │   ├── drawable/
        │   │   ├── bg_bubble_circle.xml
        │   │   ├── bg_floating_card.xml
        │   │   ├── bg_chip_selector.xml
        │   │   └── ic_snagly_mark.xml
        │   ├── layout/
        │   │   ├── layout_floating_bubble.xml
        │   │   ├── layout_floating_tab.xml
        │   │   └── item_overlay_download.xml
        │   └── values/
        │       ├── colors.xml
        │       ├── strings.xml
        │       └── themes.xml
        └── java/com/snagly/app/
            ├── SnaglyApplication.kt
            ├── domain/
            │   ├── BlockedSites.kt
            │   ├── MediaModels.kt
            │   └── HlsDashParser.kt
            ├── data/
            │   ├── VideoExtractor.kt
            │   ├── DownloadRepository.kt
            │   └── db/
            │       ├── DownloadEntity.kt
            │       ├── DownloadDao.kt
            │       └── SnaglyDatabase.kt
            ├── media/
            │   └── VideoTrimmerManager.kt
            ├── worker/
            │   └── DownloadWorker.kt
            ├── service/
            │   ├── FloatingOverlayService.kt
            │   └── OverlayQueueAdapter.kt
            ├── util/
            │   └── PermissionsHelper.kt
            ├── viewmodel/
            │   ├── MainViewModel.kt
            │   └── TrimmerViewModel.kt
            └── ui/
                ├── MainActivity.kt
                ├── theme/
                │   └── Theme.kt
                ├── components/
                │   └── AdaptiveBannerAd.kt
                └── screens/
                    ├── HomePermissionsScreen.kt
                    ├── DownloadsScreen.kt
                    └── TrimmerScreen.kt
```

---

## Setup Instructions

1. **Open in Android Studio**:
   - Use **Android Studio Ladybug (2024.2.1)** or newer with **JDK 17**.
   - Open the `android-snagly/` directory and let Gradle sync (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`).

2. **Google AdMob Test IDs & Policy Compliance**:
   - The manifest includes Google's official **Test App ID**: `ca-app-pub-3940256099942544~3347511713`.
   - `AdaptiveBannerAd.kt` uses Google's official **Test Adaptive Banner Unit ID**: `ca-app-pub-3940256099942544/9214589741`.
   - **AdMob Policy Safeguard**: Banner ads are rendered exclusively in `MainActivity`'s Jetpack Compose scaffold (`Home`, `Downloads`, and `Trimmer` screens). No AdMob views are placed inside `FloatingOverlayService` (`WindowManager` overlay).
   - Before releasing to Google Play, replace both test IDs in `AndroidManifest.xml` and `AdaptiveBannerAd.kt` with your production AdMob IDs.

3. **Android 13 / 14 / 15+ Runtime Permissions**:
   - `SYSTEM_ALERT_WINDOW`: Handled via `Settings.ACTION_MANAGE_OVERLAY_PERMISSION` on the Home / Permissions screen.
   - `POST_NOTIFICATIONS` (API 33+): Requested at runtime so foreground service and WorkManager download notifications remain visible.
   - `READ_MEDIA_VIDEO` / `READ_MEDIA_AUDIO` (API 33+) or `READ_EXTERNAL_STORAGE` (API 26–32): Requested for picking and trimming saved videos. Saved downloads export cleanly into `Movies/Snagly` via `MediaStore`.

4. **Floating Overlay Keyboard Input**:
   - Collapsed bubble mode uses `FLAG_NOT_FOCUSABLE` so background apps keep focus.
   - When expanded into the **Floating Tab**, tapping the URL or Start/End trim inputs clears `FLAG_NOT_FOCUSABLE` via `WindowManager.updateViewLayout` so the Android soft keyboard opens smoothly, and restores `FLAG_NOT_FOCUSABLE` when minimized back into the circle bubble.
