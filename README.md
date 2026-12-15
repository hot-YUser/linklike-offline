# Link! Like! Love Live! 真・最終離線全功能紀念版（v6.5.0）

本專案以唯讀歸檔（`lovelive_archive`）為唯一來源，建置免 Root、完全脫離官方伺服器的單一終極離線 Android APK（`arm64-v8a`、`リンクラ` `v6.5.0`），並提供三種資源讀取模式與雙包名選擇。

## 套件版本選擇（共用同一份 30.52 GiB 資源包）

兩組 APK 擁有完全相同的遊戲內容與離線功能，僅套件名稱與內嵌本機埠號不同，可依個人環境選裝或同機並存：

| 參數 | 輸出檔案 | 套件名（Package ID） | 內嵌本機埠 | 適用對象 |
| :--- | :--- | :--- | :--- | :--- |
| `--package main` | `out/linklike-v6.5.0-arm64.apk` | `com.oddno.lovelive` | `18492` | 直接覆蓋使用主包名的使用者 |
| `--package offline` | `out/linklike-v6.5.0-offline-arm64.apk` | `com.oddno.lovelive.offline` | `18493` | 欲保留手機既有官方版本、獨立並存安裝的使用者 |

## 核心特色

* **單一融合體驗**：保留官方最終版全套紀念內容（65 首 Home BGM 播放器、卡片鑑賞頁 MiniChara Spine、貼紙 `スクフェス` 分頁、製作名單與權利表記），同時完整還原營運時期全部互動機能（頂部 `Chapter RANK SS` 傳送門、`?` 快速手冊、首頁左上「初心者ミッション」、個人檔案雙頁 `フレンドカード設定` 助戰卡切換、成員粉絲等級 5 類細項與排行榜、完整 7 日登入獎勵流程）。
* **融合頂欄與五鍵底欄**：
  * 頂欄預設顯示時間／電量／`?` 快速手冊、`Chapter RANK SS` 與 `BGM Selector` 並排、精簡玩家名稱欄與右上角 `OFF-LINE` 圖標（隱藏原版 SIsCa 餘額）。
  * 底欄由左至右固定為「返回、Sticker、漢堡排選單（含原生 `=` ↔ `X` 展開動畫）、Member、Home」。
* **零紅點與全任務完成預設**：所有常駐、每日、每週、主線、限定、新手、音遊任務與禮物盒預設皆為已完成且已領取，搭配原生層紅點抑制 Hook，全介面預設不出現提示紅點。
* **完整全玩法與本機存檔**：
  * **活動紀錄（Story ADV）**：解鎖全 46 期、398 話 3D 劇情與語音。
  * **成員與圖鑑**：收錄全 549 個可遊玩卡片系列（涵蓋 R／SR／UR／mSR／mUR、9 張 LR、26 張 DR、17 張 BR 與連動 UR）、18 位角色語音與演出動畫、236 首樂曲、5,265 種貼紙、95 種表情貼與 197 篇四格漫畫。
  * **音遊（スクールアイドルショウ）**：全 154 首譜面（617 張難度譜面）、10 組卡組與 22 位 NPC 助戰，並已根治 Home BGM 與音遊試聽／打歌的播放衝突。
  * **歷史轉蛋與學園偶像舞台**：預設開放全 215 期歷史卡池（期限延展至 9999 年永不過期），依開池時間由新到舊排列，可於離線控制台依期數／生日／特別池篩選、切換排序或關鍵字搜尋一鍵置頂；支援 Standard／Dream／Daily／Grade／Music Learning 全關卡出擊與結算存檔。
* **全等級預設封頂與時鐘模式**：帳號 `Fan Lv. 9999`、各成員粉絲等級 `999`、全樂曲熟練度 `Lv. 50`、舞台階級 `LOVELIVE Tier 1000`、音遊 `LL100` 與全 549 張卡片預設直接封頂（可於控制台開關）；遊戲時鐘預設固定於關服紀念日（`2026/06/30 10:00`），並可免重啟切換為跟隨裝置即時時間或自訂日期時間。
* **內建原生離線控制台**：直接於遊戲內開啟，無須額外開啟瀏覽器（仍可透過 `http://127.0.0.1:<port>/ui` 存取）。提供三處入口：
  1. 標題畫面右上選單最上方「オフライン設定」
  2. 遊戲內漢堡排選單 → 展開子選單 →「メニュー」→「オフライン設定」
  3. 點擊頂欄右上角 `OFF-LINE` 圖標（可於控制台自由開關）
  
  控制台支援即時切換頂欄各元件與日期時鐘模式（免重啟生效）、依分類／排序／關鍵字搜尋置頂 215 個歷史卡池、開關全遊戲等級封頂、切換 Home BGM 模式（65 首播放器／原版季節自動 BGM）、開關新手任務鈕／登入獎勵／紅點隱藏／任務預設完成／影片下載容量真實 MB 顯示／解除靜音保護、調整標題選單項目、切換全解鎖或開荒模式、編輯玩家資料與匯出／還原 SQLite 存檔（`.db`）。

## 三種資產讀取模式

| 模式 | 適用情境 | 手機端額外空間 | 事前步驟 |
| :--- | :--- | :--- | :--- |
| **模式 A：分捲封裝（`.llpack`）** | 免電腦、完全離線隨身攜帶 | 約 30.5 GiB | 執行 `pack_assets.py pack`，將 8 個 `.llpack` 與 `assets.idx` 放入 `/sdcard/Download/LinkLikeOffline/`，並授與 App「所有檔案存取權限」 |
| **模式 B：區網資產伺服器** | 居家 Wi-Fi 或 USB 連線，手機免佔空間 | 僅按需熱快取 | 電腦執行 `lan_asset_server.py --port 18494`，於控制台填入電腦區網位址（如 `http://192.168.1.10:18494`） |
| **模式 C：原生散檔預載** | 進階使用者直接推送 | 約 30.5 GiB | 執行 `pack_assets.py merge` 並推送至 App `files/D/`，建立 `.preloaded_full` 標記檔 |

## 快速開始

### 1. 建置 APK

需要 Python 3.9+（含 `sqlcipher3`、`UnityPy`）、Java 11+、Android SDK（`android.jar`、`d8.jar`、`zipalign`、`apksigner.jar`）、Android NDK r27+（編譯 `libv65hook.so`）與 `apktool.jar`。

```bash
# 同時建置 main 與 offline 兩組包名 APK
# （選填：LINKLIKE_KEYSTORE / LINKLIKE_KS_PASS / LINKLIKE_KEY_PASS 指定簽章金鑰，未設定時自動於本機快取產生隨機密碼開發金鑰）
python3 tools/build_apk.py \
  --package all \
  --archive /path/to/lovelive_archive

# 僅建置其中一組（main 或 offline）
python3 tools/build_apk.py --package main --archive /path/to/lovelive_archive
python3 tools/build_apk.py --package offline --archive /path/to/lovelive_archive
```

安裝至 Android 裝置：

```bash
adb install out/linklike-v6.5.0-arm64.apk
# 或獨立並存套件：
adb install out/linklike-v6.5.0-offline-arm64.apk
```

### 2. 準備遊戲資源（以模式 A 為例）

```bash
python3 tools/pack_assets.py --archive /path/to/lovelive_archive verify
python3 tools/pack_assets.py --archive /path/to/lovelive_archive pack --out-dir /path/to/LinkLikeOffline
```

將 `assets.idx` 與 `assets_00.llpack`..`assets_07.llpack` 複製到手機 `/sdcard/Download/LinkLikeOffline/`，開啟 App 並授與檔案存取權限即可遊玩。

### 3. 自動化驗證

```bash
python3 tools/verify_release.py \
  --archive /path/to/lovelive_archive \
  --package all \
  --verify-assets
```

## 目錄結構

* `native_hook/`：零外部相依的 AArch64 原生 Inline Hook 模組（`arm64_hook.h`、`il2cpp_v600_addrs.h`、`v65_hook.cpp`），以 `-static-libstdc++` 靜態連結編譯為 `libv65hook.so`。
* `android_server/`：內嵌 Java 本機 HTTP/1.1 伺服器、JNI 橋接（`NativeBridge.java`）與原生 WebView 控制台（`OfflineConsoleActivity.java`）。
* `tools/build_apk.py`：統一 v6.5.0 建置與雙包名封裝腳本。
* `tools/patch_unity_data.py`：修補 `data.unity3d` 的 26 處隱藏 UI 節點與 3 處底欄五鍵排序並執行 Round-Trip 校驗。
* `tools/gen_init_data.py`：生成公開零個資 SQLCipher 資料庫與含 54,507 筆 `AssetSizes` 的唯讀 `masterdata_ro.sqlite`。
* `tools/patch_metadata.py`：改寫 `global-metadata.dat` 連線端點指向本機對應埠。
* `tools/pack_assets.py` / `tools/lan_asset_server.py`：分捲打包與區網即時串流工具。
* `tools/verify_release.py`：自動化回歸檢驗腳本（涵蓋 SQL／549 卡、API 契約、Zero-PII、靜態 `libv65hook.so` ELF 與 JNI 符號、`AssetSizes`、Unity 五鍵排序、簽章與 54,508 筆資產完整性）。
