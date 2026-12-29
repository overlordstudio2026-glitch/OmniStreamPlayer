# OmniStreamPlayer 交接與現況（HANDOFF）

> 最後更新：2026-12-29（會議 `播放器app開發_20261229_1120`）
> 長期架構、檔案分工與開發規矩請見 [AGENTS.md](../AGENTS.md)。

---

## 目前版本狀態

- **最新原始碼版本**：`20261229_1140`（`versionCode = 202612290`，待本輪 CI 建置與單元測試驗證）
- **上一版已交付 APK**：`20261211_1725`（`versionCode = 202612110`，Commit `85259b8`）

---

## 最近完成（新的在上面）

### 2026-12-29 — Google 帳號直連選資料夾 + 尾段無聲自動切歌（移除淡入淡出）
- **改了什麼**：
  1. **Google 帳號登入與授權管理（`GoogleDriveAuthManager.kt`）**：導入 `play-services-auth:21.3.0`（現代 Google Identity Services `AuthorizationClient`），申請 `drive.readonly` 唯讀權限，支援前景登入、登出撤銷、App 啟動靜默續期與 HTTP 401 自動 `clearToken` 重試；不寫入任何 Token 至備份檔，且 OkHttp Bearer 注入嚴格限定 `https://www.googleapis.com/drive/v3/...`。
  2. **內建雲端資料夾瀏覽器（`DriveFolderBrowserDialog.kt`、`GoogleDriveService.kt`、`GDriveScreen.kt`、`MainActivity.kt`）**：新增「我的雲端硬碟（逐層瀏覽與麵包屑返回）」、「與我共用」、「搜尋資料夾」三大分頁，一鍵加入並自選目標播放清單（共用 `PlaylistGroupPickerDialog`），免手動開雲端硬碟複製資料夾 ID；舊版「手動貼公開連結／ID」保留並預設收合於下方當備援。
  3. **全鏈路私人雲端串流接通（`OmniStreamApp.kt`、`OmniMediaSessionService.kt`、`ImageCacheManager.kt`、`LyricsManager.kt`、`DriveFolderSyncWorker.kt`、`PlayerScreen.kt`）**：ExoPlayer 改用 `OkHttpDataSource` 搭配共用限域認證 `OkHttpClient`，Coil 縮圖、字幕下載與背景 4 小時同步全部支援 Bearer Token 與 401 靜默續期。
  4. **移除淡入淡出，改為尾段無聲自動切歌（新增 `TrailingSilenceDetector.kt`、`TrailingSilenceAudioProcessor.kt`，移除 `CrossfadeManager.kt`）**：歌曲全程維持 100% 原始音量，透過無損 pass-through `BaseAudioProcessor` 偵測尾段持續無聲（剩餘 <=12 秒滿 1.4 秒、剩餘 12~30 秒滿 2.5 秒；RMS <= -45 dBFS 且 Peak <= -37 dBFS）時立即俐落切接下一首（單曲循環則直接重頭接播），不誤切中段停頓與靜音前奏。
  5. **單元測試與文件同步 SOP 補齊**：新增 `DriveAuthAndSilenceCutTest.kt`，並補齊 `AGENTS.md`、`CLAUDE.md`、`docs/HANDOFF.md`、`scripts/check_docs.py` 與更新 `README.md`。
- **為什麼**：
  - 節省每次加入雲端資料夾都要先開啟 Google Drive 找資料夾、複製 ID、貼回 App 的繁瑣步驟，並支援私人資料夾直接播放。
  - Bryant 實測反映舊版曲目間淡入淡出效果不佳，改為上一首尾段已無聲音時直接切掉接下一首。
- **怎麼驗證**：
  - GitHub Actions `gradle testDebugUnitTest` 與 `gradle assembleDebug`（待本輪推上 `main` 驗證）
  - `python scripts/check_docs.py`（待本輪實測擋下與放行）

### 2026-12-11 — `20261211_1725`（Commit `85259b8`）
- 整合 `NewPipeExtractor v0.27.1` 與統一 `isUrlExpiredOrUnresolved` 修復 YouTube 播放、加入 `onPlayerError` 15 秒防迴圈保護。

---

## 已實測（自動化）與未實測（實機）

- **已自動化驗證（待 CI 完成後回填 Run ID 與結果）**：
  - JVM 單元測試：`LyricsAndDriveSyncTest`、`DriveAuthAndSilenceCutTest`（覆蓋 Drive 瀏覽分頁／搜尋跳脫／401 自動續期／Bearer 限域防外洩、尾段無聲偵測雙段門檻／中段停頓不誤切／前奏不誤切／Float 與 16-bit ByteBuffer 零修改）。
- **未實測（需 Bryant 實機安裝驗證）**：
  1. 於 Google Cloud Console（`Overlord-OS` 專案）建立獨立 Android OAuth 2.0 用戶端（套件 `com.overlord.omnistream.v3`、SHA-1 `F8:53:60:72:9F:D6:66:00:46:12:A1:52:CE:D4:BA:A5:D0:80:F9:C8`、確認啟用 Google Drive API）後，實機點擊「登入 Google 帳號」完成授權。
  2. 於內建瀏覽器實測「我的雲端硬碟」逐層瀏覽、「與我共用」與「搜尋資料夾」，直接加入私人資料夾並確認音訊／歌詞／封面播放正常。
  3. 實機播放多首含尾段空白的歌曲，確認已無淡入淡出、且上一首無聲後俐落切接下一首、歌曲中段停頓不會誤切。
  4. 連同前版待測項：YouTube 播放（NewPipeExtractor v0.27.1）、跨清單斷點續播與雲端同步清舊檔。

---

## 已知限制與待辦

- **Google Cloud OAuth 前置條件**：在 `Overlord-OS` 專案完成建立 Android 用戶端並啟用 Google Drive API 前，實機點擊登入會收到 Google 錯誤 `10`（App 已內建清楚繁中提示）。
- **未驗證 App 警告**：`drive.readonly` 屬受限範圍，未上架 Play 商店驗證前首次授權會顯示 Google「未驗證的應用程式」警告，點「進階 → 前往」即可。
- **公司文件待補登記**：Bryant 建立完成該 Android OAuth 用戶端後，可回填名稱至 `D_SYS/Google-Cloud/ACCOUNTS-AND-AUTH.md` §3（只記名稱與用途，不記機密）。
