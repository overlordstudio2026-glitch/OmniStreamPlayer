# OmniStreamPlayer 交接與現況（HANDOFF）

> 最後更新：2026-12-29（會議 `播放器app開發_20261229_1120`）
> 長期架構、檔案分工與開發規矩請見 [AGENTS.md](../AGENTS.md)。

---

## 目前版本狀態

- **最新交付版本**：`20261229_1145`（`versionCode = 202612291`，main Commit `0d010da`，`apk-export` Commit `543bd93`，CI Run `52443407140`）
  - **APK 大小**：`23,354,019 bytes`
  - **APK SHA-256**：`A3AF08661B95AD8C0E7C2A4B3517E8E6B8EEA80EC928DB7CB0AE089E741B7B24`
  - **簽章公鑰指紋**：SHA-1 `F8:53:60:72:9F:D6:66:00:46:12:A1:52:CE:D4:BA:A5:D0:80:F9:C8`（與前版相同，支援免移除原位覆蓋更新）
  - **本機落地**：`D_PRO_OmniStream_20261229_1145.apk`、`OmniStream_20261229_1145.apk`、`app-debug.apk`
  - **Google Drive 雲端交付驗證（S8 完整三證齊備）**：
    - 透過公司 `G-09`（`sync_deliverable_to_drive.py`）同步後，已於 `2026-12-29T03:56:57Z` 執行官方伺服器端回讀工具 `D_SYS/Google-Cloud/tools/verify_backup_probe.mjs` 實測下載比對完成（收據：`D_SYS/Google-Cloud/receipts/omnistream-apk-provider_20261229_1145.json`，`status: verified`、`company_owned: true`、`content_match: true`、`owner: overlordstudio2026@gmail.com`，祖先鏈命中 `11ci9Y2ReX6WMHFyjFkmwbWxYTNJZKYUa`）。
    - `D_PRO_OmniStream_20261229_1145.apk`（File ID `1IIYa7tHrBWmshex6T_BNac0tB_fKBodh`）：`https://drive.google.com/file/d/1IIYa7tHrBWmshex6T_BNac0tB_fKBodh/view`
    - `OmniStream_20261229_1145.apk`（File ID `1IA_y3tEV0gry3fo_cMi8GkFiHTaQ_wB_`）：`https://drive.google.com/file/d/1IA_y3tEV0gry3fo_cMi8GkFiHTaQ_wB_/view`
    - 雲端資料夾（`00_overlordstudio/D_PRO/OmniStreamPlayer`，Folder ID `1CJUnQK6aFEvdYL9edac0sx6NH4yNYKdx`）：`https://drive.google.com/drive/folders/1CJUnQK6aFEvdYL9edac0sx6NH4yNYKdx`
- **上一版已交付 APK**：`20261211_1725`（`versionCode = 202612110`，Commit `85259b8`）

---

## 最近完成（新的在上面）

### 2026-12-29 — Google 帳號直連選資料夾 + 尾段無聲自動切歌（移除淡入淡出）
- **改了什麼**：
  1. **Google 帳號登入與授權管理（`GoogleDriveAuthManager.kt`）**：導入 `play-services-auth:21.5.0`（現代 Google Identity Services `AuthorizationClient`），申請 `drive.readonly` 唯讀權限，支援前景登入、登出撤銷、App 啟動靜默續期與 HTTP 401 自動 `clearToken` 重試；不寫入任何 Token 至備份檔，且 OkHttp Bearer 注入嚴格限定 `https://www.googleapis.com/drive/v3/...`。
  2. **內建雲端資料夾瀏覽器（`DriveFolderBrowserDialog.kt`、`GoogleDriveService.kt`、`GDriveScreen.kt`、`MainActivity.kt`）**：新增「我的雲端硬碟（逐層瀏覽與麵包屑返回）」、「與我共用」、「搜尋資料夾」三大分頁，一鍵加入並自選目標播放清單（共用 `PlaylistGroupPickerDialog`），免手動開雲端硬碟複製資料夾 ID；舊版「手動貼公開連結／ID」保留並預設收合於下方當備援。
  3. **全鏈路私人雲端串流接通（`OmniStreamApp.kt`、`OmniMediaSessionService.kt`、`ImageCacheManager.kt`、`LyricsManager.kt`、`DriveFolderSyncWorker.kt`、`PlayerScreen.kt`）**：ExoPlayer 改用 `OkHttpDataSource` 搭配共用限域認證 `OkHttpClient`，Coil 縮圖、字幕下載與背景 4 小時同步全部支援 Bearer Token 與 401 靜默續期。
  4. **移除淡入淡出，改為尾段無聲自動切歌（新增 `TrailingSilenceDetector.kt`、`TrailingSilenceAudioProcessor.kt`，移除 `CrossfadeManager.kt`）**：歌曲全程維持 100% 原始音量，透過無損 pass-through `BaseAudioProcessor` 偵測尾段持續無聲（剩餘 <=12 秒滿 1.4 秒、剩餘 12~30 秒滿 2.5 秒；RMS <= -45 dBFS 且 Peak <= -37 dBFS）時立即俐落切接下一首（單曲循環則直接重頭接播），不誤切中段停頓與靜音前奏。
  5. **單元測試、文件同步與一條龍交付工具補齊**：新增 `DriveAuthAndSilenceCutTest.kt`，補齊 `AGENTS.md`、`CLAUDE.md`、`docs/HANDOFF.md`、`scripts/check_docs.py`、`.githooks/pre-commit`，並新增 `scripts/deliver_apk.py` 將「提取 `apk-export` → S7 驗證 → `G-09` 固定位置同步 → `verify_backup_probe.mjs` 伺服器端回讀 → 產出手機下載連結」收斂成單一 Fail-Closed 指令。
- **為什麼**：
  - 節省每次加入雲端資料夾都要先開啟 Google Drive 找資料夾、複製 ID、貼回 App 的繁瑣步驟，並支援私人資料夾直接播放。
  - Bryant 實測反映舊版曲目間淡入淡出效果不佳，改為上一首尾段已無聲音時直接切掉接下一首。
- **怎麼驗證**：
  - GitHub Actions Run [`52443407140`](https://github.com/overlordstudio2026-glitch/OmniStreamPlayer/actions/runs/52443407140)：`gradle testDebugUnitTest` **48 / 48 PASS（0 failures, 0 ignored；含新增 `DriveAuthAndSilenceCutTest` 11 / 11 PASS）**，`gradle assembleDebug` 成功並匯出至 `apk-export` (`543bd93`)。
  - S7 APK 靜態二進位驗證：17 個 DEX 確認含 `GoogleDriveAuthManager`、`TrailingSilenceDetector`、`TrailingSilenceAudioProcessor`、`DriveFolderBrowserDialogKt`，且已完全移除 `CrossfadeManager`；17 個自訂品牌 `ic_launcher` 資源齊全；零 keystore/db/env 外洩；公鑰指紋與前版完全一致。
  - `python scripts/check_docs.py` 實測程式碼較新時擋下（exit 1），更新 `docs/HANDOFF.md` 後放行（exit 0），並已啟用 `.githooks/pre-commit`。

### 2026-12-11 — `20261211_1725`（Commit `85259b8`）
- 整合 `NewPipeExtractor v0.27.1` 與統一 `isUrlExpiredOrUnresolved` 修復 YouTube 播放、加入 `onPlayerError` 15 秒防迴圈保護。

---

## 已實測（自動化）與未實測（實機）

- **已自動化驗證（CI Run `52443407140`，2026-12-29）**：
  - 全套 8 個 JVM 測試類別共 **48 項測試全數通過（0 失敗、0 略過）**，其中新增 `DriveAuthAndSilenceCutTest` **11 項全數通過**（覆蓋 Drive 瀏覽分頁／搜尋跳脫／401 自動續期／Bearer 限域防外洩、尾段無聲偵測雙段門檻／中段停頓不誤切／前奏不誤切／Float 與 16-bit ByteBuffer 零修改）。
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
