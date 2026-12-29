# OmniStream Player (Android 跨來源智慧背景播放器)

專為 Android 打造的跨來源音訊播放器，整合 **手機本機檔案**、**Google 雲端硬碟（支援帳號登入直選資料夾與私人檔案播放）** 與 **YouTube 頻道／播放清單**，支援 **關閉螢幕背景播放**、**動態同步歌詞**、**尾段無聲自動切歌** 與 **跨清單斷點續播**。

> 開發架構與長期維護規範請見 [AGENTS.md](AGENTS.md)；最新版本狀態與驗收清單請見 [docs/HANDOFF.md](docs/HANDOFF.md)。

---

## 🌟 核心特色

1. **Google 雲端硬碟帳號登入與內建資料夾瀏覽器（免手動複製 ID）**
   - 採用現代 **Google Identity Services `AuthorizationClient`** 申請 `drive.readonly` 唯讀授權。
   - 登入後可直接於 App 內瀏覽 **「我的雲端硬碟」（逐層進入與麵包屑返回）**、**「與我共用」** 與 **「搜尋資料夾」**，一鍵加入並自動建立專屬播放清單。
   - 完整支援 **私人資料夾音訊、字幕與封面串流**（透過嚴格限域的 OkHttp Bearer Token 注入與 HTTP 401 自動靜默續期），並結合 ExoPlayer `SimpleCache` (512MB LRU) 邊播邊快取。
   - 保留 **免登入公開連結／ID 手動輸入** 作為折疊備援，並支援母資料夾 BFS 遞迴掃描、權威快照自動清除雲端已刪舊檔與 WorkManager 每 4 小時背景同步。

2. **無損尾段無聲自動切歌（無淡入淡出）**
   - 歌曲全程維持 100% 原始音量，不做任何尾段淡出或開頭淡入。
   - 透過 Media3 `TrailingSilenceAudioProcessor` 無損即時監聽 PCM 音訊電平：當上一首進入尾段並已確認持續無聲時，立即俐落切掉尾段空白、銜接下一首（同時保護曲目中段戲劇停頓與靜音前奏不誤切）。

3. **關閉螢幕背景播放與藍芽三重防禦**
   - 基於 **Android Jetpack Media3 (`MediaSessionService` + `ExoPlayer`)**，含鎖屏媒體通知、`WAKE_MODE_NETWORK`、WakeLock/WifiLock 與耳機／藍芽斷線三重自動暫停。

4. **YouTube 純音訊抽取與 SponsorBlock**
   - 整合 **`NewPipeExtractor v0.27.1`**（含 JS 簽章解密與最新 Innertube 協議）搭配 Innertube 備援，並具 15 秒錯誤防迴圈與過期直鏈自動重抓。
   - 支援頻道 RSS 追蹤、公開播放清單匯入與 SponsorBlock 自動跳過業配片段。

5. **動態同步歌詞與跨清單斷點續播**
   - 支援 `.lrc` / `.srt` / `.vtt` / `.ass` / `.ssa` / 結構化 `.txt` / Google Docs、UTF-8/16/Big5 自適應解碼、單曲時間軸偏移記憶、邊聽邊打軸與 LRCLIB 備援。
   - 透過 Room + SharedPreferences 雙軌即時落盤，重開 App 精準恢復上次所在的播放清單與毫秒級進度。

---

## 🛠️ 技術棧規格

- **套件名稱**：`com.overlord.omnistream.v3`
- **語言與編譯**：Kotlin 1.9.23 / JDK 17 / compileSdk 34 / minSdk 26
- **介面**：Jetpack Compose (Material 3 + 霸王色 Tactical HUD 暗黑主題)
- **音訊引擎**：Jetpack Media3 ExoPlayer 1.3.1 (`media3-datasource-okhttp`)
- **雲端授權**：Google Play Services Auth (`play-services-auth:21.3.0`)
- **YouTube 解析**：NewPipeExtractor v0.27.1 (+ `desugar_jdk_libs_nio:2.1.2`)
- **資料庫與背景**：AndroidX Room 2.6.1、WorkManager 2.9.0、Coil 2.6.0、OkHttp 4.12.0

---

## 📱 編譯與打包方式

- **自動 CI 建置（主力）**：推送至 GitHub `main` 後，`.github/workflows/build-apk.yml` 會自動執行 `gradle testDebugUnitTest`（全數通過才打包）與 `gradle assembleDebug`，並將 `app-debug.apk` 匯出至 `apk-export` 分支與 Actions Artifacts。
- **Google Cloud Console OAuth 設定（啟用 Google 帳號登入必要前置）**：
  - 於專案新增 **Android 類型 OAuth 2.0 用戶端 ID**，填入套件名稱 `com.overlord.omnistream.v3` 與 APK 公鑰 SHA-1 `F8:53:60:72:9F:D6:66:00:46:12:A1:52:CE:D4:BA:A5:D0:80:F9:C8`，並啟用 **Google Drive API**。
