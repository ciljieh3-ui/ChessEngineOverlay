# Build

## Option A: Build on GitHub (no PC needed)

1. Create a new GitHub repository and upload the whole `ChessEngineOverlay` folder.
2. Open the repo on github.com, go to Actions, select "Build APK", click "Run workflow".
3. Wait for the job to finish. Download the artifact `app-debug-apk`.
4. Copy the APK to your phone and install (enable Install unknown apps).

## Option B: Build locally (needs JDK 17 + Android SDK + NDK)

Three commands:

  ./scripts/fetch_stockfish.sh
  ./gradlew assembleDebug
  adb install -r app/build/outputs/apk/debug/app-debug.apk

Manual install:
  copy app-debug.apk to phone, enable Install unknown apps for the file
  manager, tap APK, install.

Troubleshooting:
  "libstockfish.so not extracted" -> verify packaging.jniLibs.useLegacyPackaging=true in app/build.gradle; verify file exists at app/src/main/jniLibs/arm64-v8a/libstockfish.so
  "board not calibrated" -> run Calibrate, tap 4 corners, confirm
  "Permission denied" overlay -> Settings -> Special app access -> Display over other apps -> allow ChessEngine
  "FEN wrong" -> piece templates not matching chess.com set; re-download from neo/64 URL above, ensure 12 files present
  "Engine exits immediately" -> run `adb shell run-as com.phantom.chessengine ls -l` then inspect applicationInfo.nativeLibraryDir; confirm .so is executable
  "Permission denied" writing files -> not a concern; this app writes only to its own SharedPreferences
