# DropDL

Lightweight, **portrait-only** `yt-dlp` downloader for **Windows** (`.exe`) and **Android** (pure **Kotlin** — ultra-small APK).

Both apps share the exact same **3-tab layout**:

1. **Drop Link** — Tap-to-paste drop zone, URL field, quality/format pills (`Best Video`, `1080p MP4`, `720p MP4`, `MP3 Audio`, `M4A Audio`), save folder / engine mode, and Download button.
2. **Downloading** — Live queue with progress bars, download speed, ETA, size, status badges, and cancel controls.
3. **Progress** — Completed/active/failed KPI counters, overall completion bar, persistent history, and Open/Retry/Remove actions.

## Windows App (`windows-app/`)

- Built with Python `tkinter` + `yt-dlp` (auto-detects `ffmpeg` on `PATH` for MP3 extraction and 1080p merging).
- Locked portrait window (`420 × 760`).
- Packaged as a standalone single-file executable: `DropDL.exe`.
- History stored in `%APPDATA%\DropDL\history.json`.

### Build from source
```bash
cd windows-app
pip install yt-dlp pillow pyinstaller
python make_icon.py
python -m PyInstaller --noconfirm --clean --onefile --noconsole --name DropDL --icon dropdl.ico --hidden-import yt_dlp --collect-submodules yt_dlp dropdl.py
```

## Android App (`android-app/`)

- **Pure Kotlin + Android SDK only** (no Jetpack Compose, no AndroidX bloat, R8 minification + resource shrinking enabled) for an ultra-small APK.
- Locked to **portrait orientation** (`android:screenOrientation="portrait"`).
- Receives shared links directly from YouTube, Chrome, TikTok, etc. (`ACTION_SEND`).
- Supports three engine modes to keep the APK tiny without bundling a 100 MB Python runtime:
  - **Direct** — built-in native HTTP/HTTPS downloader saving to `Downloads/DropDL`.
  - **Termux `yt-dlp`** — hands off URLs + selected format directly to Termux `yt-dlp` via `RUN_COMMAND` intent.
  - **Bridge API** — connects to a self-hosted `yt-dlp` HTTP bridge endpoint.

### Build from source
```bash
cd android-app
gradle assembleRelease
```
Output APK: `android-app/app/build/outputs/apk/release/app-release.apk`.
