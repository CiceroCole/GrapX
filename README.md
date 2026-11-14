# xgrab native refactor

## Direction

Replace the Expo/React Native shell with a native Android app:

- Kotlin + Jetpack Compose
- native SQLite access (compatible with xgrab-local.db)
- Media3 ExoPlayer
- native thumbnails and file scanning
- WorkManager / foreground service for downloads (next stage)

The existing React Native app remains the fallback until feature parity.

## Current milestone

- New project: `xgrab-native/`
- Package: `com.cicerocole.xgrab` (release), `com.cicerocole.xgrab.native` (debug)
- Reads existing `Download/xgrab/xgrab-local.db` without migrating it
- Media grid + native thumbnails
- Vertical playback pager
- Image gallery paging for multi-page works
- Video via Media3 ExoPlayer
- Auto scan of `.auto_include`:
  - EhViewer numeric folders group as one gallery
  - Pixiv-style `_p0/_p1` files group as one gallery
- Cookie import:
  - reads `Download/xgrab/cookies.txt` on first launch
  - AES/GCM encrypted with Android Keystore
  - manual `cookies.txt` picker and clear action

## Verified on emulator

- Emulator proxy `10.0.2.2:7897`
- X GraphQL capture
- Persistent download queue
- Native download to `.auto_include/X`
- Author/post ID parsing
- Multi-page `_pN` grouping
- Favorites and B/G/R/C updates written back to SQLite

## Next stages

1. Media filters, category/gender/style editing, favorites.
2. Auto-import preset UI (Pixiv/EhViewer/Shaft/custom).
3. X GraphQL parsing, batch links, download queue, foreground service.
4. ZIP backup/restore with database merge.
5. Storage mode switching and database relocation.
6. Release build signed with the existing xgrab keystore, installed over the RN app.

## Build

```bash
cd xgrab-native
export HOME=/home/cicerocole/Drug/xgrab/.home
export ANDROID_HOME=/home/cicerocole/Drug/xgrab/.android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export GRADLE_USER_HOME=/home/cicerocole/Drug/xgrab/.gradle
./gradlew :app:assembleDebug
```
