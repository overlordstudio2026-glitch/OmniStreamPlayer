# OmniStreamPlayer AI 開發指南（長期知識）

> 本檔案存放長期不變的架構、開發規矩、測試與踩坑知識。
> 目前版本狀態、已實測／未實測清單與待辦事項請見 [docs/HANDOFF.md](docs/HANDOFF.md)。
> 適用公司文件規範：[軟體文件同步、災難還原與本地交付保留 SOP](../軟體文件同步SOP_20261228_1630.md) 與 [App 開發 SOP](../AppDevelopmentSOP_20261229_1215.md)。

## 專案定位

- **名稱**：OmniStream Player（霸王色跨來源背景音訊播放器）
- **套件名稱**：`com.overlord.omnistream.v3`
- **APK 簽章公鑰指紋**（用於 Google Cloud Console Android OAuth 2.0 用戶端設定）：
  - SHA-1：`F8:53:60:72:9F:D6:66:00:46:12:A1:52:CE:D4:BA:A5:D0:80:F9:C8`
  - SHA-256：`A4:97:34:EF:E5:96:2D:8C:7A:2B:9E:A3:5B:24:95:92:2E:99:8F:AF:C8:A2:00:97:74:2C:14:07:26:56:DE:7C`
- **技術棧**：Kotlin 1.9.23、Jetpack Compose（Material 3 + Tactical HUD 暗黑主題）、Media3 ExoPlayer 1.3.1（OkHttpDataSource + SimpleCache 512MB）、Room 2.6.1、WorkManager 2.9.0、Coil 2.6.0、NewPipeExtractor v0.27.1、Google Identity Services `play-services-auth:21.5.0`。
- **遠端 Repo**：`overlordstudio2026-glitch/OmniStreamPlayer`（`main` 為原始碼、`apk-export` 為 CI 產出分支）。

## 目錄與檔案分工

- `app/src/main/java/com/overlord/omnistream/OmniStreamApp.kt`：全域入口，組裝 `GoogleDriveAuthManager`、共用 `authenticatedDriveOkHttpClient`（僅限 Google Drive v3 API 附帶 Bearer Token）、`PlayerRepository`、`LyricsManager`、`ImageCacheManager`。
- `app/src/main/java/com/overlord/omnistream/data/gdrive/`：
  - `GoogleDriveAuthManager.kt`：現代 Google Identity Services `AuthorizationClient` 登入／登出／靜默續期／HTTP 401 `clearToken` 重試，並提供嚴格限域的 OkHttp Interceptor 與 Authenticator。
  - `GoogleDriveService.kt`：Google Drive v3 帳號資料夾瀏覽器（我的雲端硬碟 / 與我共用 / 搜尋）、BFS 遞迴子資料夾掃描、字幕與封面智慧配對、免登入公開資料夾 HTML 備援。
  - `DriveFolderSyncWorker.kt`：每 4 小時背景自動同步（登入狀態下先靜默續期 Token）。
- `app/src/main/java/com/overlord/omnistream/data/youtube/`：
  - `YouTubeAudioExtractor.kt`：`NewPipeExtractor v0.27.1` 主引擎 + Innertube 備援 + 全 App 統一 `isUrlExpiredOrUnresolved`。
  - `YouTubeRssParser.kt`、`YouTubePlaylistParser.kt`：頻道 RSS 與公開播放清單解析。
- `app/src/main/java/com/overlord/omnistream/data/lyrics/`：`LyricsManager.kt`（本機打軸 > 雲端字幕三軌下載含 OAuth 401 重試 > LRCLIB；支援 LRC/SRT/VTT/ASS/純文字、UTF-8/16/Big5 自適應解碼）。
- `app/src/main/java/com/overlord/omnistream/data/repository/PlayerRepository.kt`：單一權威入口，集中處理 `reconcileFolderSync`（權威快照清除舊檔與快取）、`resolvePlaybackRestorePlan`（跨清單斷點續播）、`resolveTargetPlaylistGroup`（全 App 唯一清單目標解析）。
- `app/src/main/java/com/overlord/omnistream/playback/`：
  - `OmniMediaSessionService.kt`：Media3 前台背景播放服務（OkHttpDataSource、藍芽/耳機三重防禦暫停、WakeLock/WifiLock、SponsorBlock、YouTube 預解析）。
  - `TrailingSilenceDetector.kt` + `TrailingSilenceAudioProcessor.kt`：無損 PCM 尾段無聲自動切歌引擎（維持 100% 原始音量，尾段已無聲時直接俐落切接下一首；已取代舊版淡入淡出 Crossfade）。
  - `BetterShuffleOrder.kt`、`PlaybackController.kt`。
- `app/src/main/java/com/overlord/omnistream/ui/`：
  - `MainActivity.kt`：主框架、3 分頁導覽、Google OAuth `StartIntentSenderForResult` 橋接、SAF 備份還原。
  - `screens/GDriveScreen.kt`：Google 帳號連結、雲端瀏覽入口、免登入公開連結備援與已監控資料夾管理。
  - `components/DriveFolderBrowserDialog.kt`：內建 Google 雲端資料夾瀏覽器（我的雲端硬碟 / 與我共用 / 搜尋資料夾 / 麵包屑導覽）。
  - `components/PlaylistGroupPickerDialog.kt`：全 App 唯一可捲動播放清單選擇對話框。
  - `screens/PlayerScreen.kt`、`screens/PlaylistScreen.kt`、`screens/YouTubeScreen.kt`。
- `app/src/test/java/com/overlord/omnistream/`：`LyricsAndDriveSyncTest.kt`、`DriveAuthAndSilenceCutTest.kt`（JVM 單元測試，由 GitHub Actions 嚴格把關，失敗即擋 APK 建置）。
- `scripts/check_docs.py`：軟體文件同步檢查工具。
- `scripts/deliver_apk.py`：一條龍 Fail-Closed APK 交付工具（提取 `apk-export` → 三檔名落地 → S7 憑證/圖示/SHA-256 檢核 → `G-09` 同步固定位置 → `verify_backup_probe.mjs` 伺服器回讀 → 輸出手機可下載連結）。

## 開發、測試與交付規矩

1. **單一機制原則**：同類邏輯（播放清單建立／目標解析、清單選擇對話框、YouTube 網址過期判定、Google Drive OAuth Token 注入）全 App 只維護單一權威實作，禁止跨分頁複製。
2. **安全與隱私紅線**：
   - 嚴禁將 OAuth Access Token 或任何金鑰寫入程式碼、Log、或 `omnistream_backup.json`。
   - OkHttp Bearer Token 注入必須嚴格限定於 `https://www.googleapis.com/drive/v3/...`，絕不可帶到 YouTube、公開連結或明文 HTTP。
   - 不要直接讀取 `debug.keystore`；查簽章指紋請以已產出 APK 的公開憑證為準。
3. **版本號與 CI 建置**：
   - 每次產出新 APK 必須遞增 `app/build.gradle.kts` 的 `versionCode` 並將 `versionName` 更新為台北時間 `YYYYMMDD_HHMM`。
   - 本機無 Android SDK，推上 GitHub `main` 後由 `.github/workflows/build-apk.yml` 執行 `gradle testDebugUnitTest`（全數通過才建置）與 `gradle assembleDebug`，並匯出至 `apk-export` 分支。
4. **交付命名、雲端同步與伺服器回讀（S8 強制門禁）**：
   - CI 編譯通過後，一律執行 `python scripts/deliver_apk.py`，固定落地於本機與公司 Google 雲端 `00_overlordstudio/D_PRO/OmniStreamPlayer/`（Folder ID `1CJUnQK6aFEvdYL9edac0sx6NH4yNYKdx`），採 `D_PRO_OmniStream_YYYYMMDD_HHMM.apk`、`OmniStream_YYYYMMDD_HHMM.apk`、`app-debug.apk` 三檔名規範。
   - **禁止只看本機 DriveFS `LOCAL_ACCEPTED` 就宣稱上傳完成**：必須等 `deliver_apk.py` 透過 `D_SYS/Google-Cloud/tools/verify_backup_probe.mjs` 完成 Google 伺服器端回讀（`status: verified`）並取得可點擊下載連結後，才可向 Bryant 回報交付完成。
5. **文件同步**：
   - 每次修改程式碼都必須在同一任務更新 `docs/HANDOFF.md`，並執行 `python scripts/check_docs.py` 確認通過（回傳 exit code `0`）。

## 踩過的坑（禁止重犯）

1. **禁止對曲目銜接套用淡入淡出（Crossfade）**：Bryant 於 2026-12-29 實測確認淡入淡出效果不佳（會吃掉新歌開頭與壓低尾聲），已永久改為「維持 100% 原始音量 + 尾段已無聲音時直接俐落切接下一首」（`TrailingSilenceDetector` + `TrailingSilenceAudioProcessor`）。
2. **禁止在 CI 單元測試加 `|| true`**：任何測試失敗必須阻斷 APK 打包。
3. **禁止使用不可捲動 `Column` 顯示播放清單選擇器**：清單數量一多會截斷新建清單，一律使用共用 `PlaylistGroupPickerDialog`（`LazyColumn`）。
4. **Google Drive 網頁 `window['_DRIVE_ivd']` 遇 `null` MIME 不可丟棄**：`.lrc`/`.srt` 常回傳 `null` MIME，需以副檔名輔助判定。
5. **中文版 JDK `keytool -printcert` 標籤會錯位一格**：查詢 APK SHA-1 指紋務必直接對憑證 DER 位元組計算 SHA-1（20 bytes）與 SHA-256（32 bytes），切勿直接複製錯位標籤。
6. **不可在沒有 `isAuthoritative == true` 時清除雲端舊檔**：網路失敗或達子資料夾上限時絕不可誤刪既有播放清單。
