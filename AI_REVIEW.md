# Picnick 專案完整審查書（AI Code & Spec Review Dossier）

> **建立日期**：2026-12-27  
> **目標平台**：Android (`minSdk = 29`, `compileSdk = 35`, `targetSdk = 35`, Kotlin 2.1, Jetpack Compose + Material 3)  
> **資料庫版本**：Room `version = 8`（完整保留正式 Migration 鏈 `3→4→5→6→7→8`，schema 檔 `app/schemas/com.picnick.app.data.local.PicnickDatabase/8.json`）  
> **端側 AI 模型**：SigLIP 2 Base (`onnx-community/siglip2-base-patch16-224-ONNX`，768 維，原生多語系) ＋ ML Kit 中／英文 OCR  
> **GitHub 儲存庫**：`https://github.com/evan03207/picnick`（Public，`main` 分支）

這份文件是專為**外部 AI 審查員**與開發者撰寫的完整技術審查書，涵蓋系統架構、核心不變量、全檔案索引、功能實作細節、已知工程踩坑紀錄、自動化與實機測試清單，以及建議優先審查的風險點。

---

## 1. 專案願景與不可違反的核心不變量（Invariants）

**Picnick** 要解決的核心問題是：「**記得照片裡有什麼內容或文字，或大概參加過哪個公開活動，但完全忘了哪一天拍的。**」

### 不可違反的原則
1. **100% 離線照片隱私**：使用者照片、OCR 文字、GPS 座標、向量、搜尋紀錄皆只存於手機本機，**絕不上傳任何照片或個資**。
2. **單向只讀知識包（Knowledge Packs）**：唯一會連網的功能只有：
   - 第一次由使用者主動點擊下載的 HuggingFace 公開 SigLIP 2 ONNX 模型（下載完完全離線推論）。
   - 每週 Wi-Fi（或手動觸發）單向讀取 GitHub Public Repo 的靜態公開活動／地標／節日 JSON 知識包（`knowledge_packs/manifest.json`）。
   - Android 原生 `Geocoder` 反查城市與鄉鎮區名稱（結果寫入本機 SQLite 與網格快取）。
3. **嚴禁破壞性資料庫遷移**：`PicnickDatabase` **嚴禁使用 `.fallbackToDestructiveMigration()`**。所有 schema 異動都必須提供正式 `Migration` 物件並通過 `RoomMigrationTest`，確保使用者本機 3,688+ 張已建立索引的照片（OCR、向量、收藏、智慧相簿、活動命名）永遠不會遺失。
4. **絕不私自解除安裝測試機 App**：更新實機一律使用 `adb install -r` 覆蓋安裝。

---

## 2. 系統架構與全檔案職責索引

```mermaid
flowchart TD
    UI["Compose UI<br/>SearchScreen / AlbumsScreen / TimelineScreen / PhotoDetailScreen / IndexSettingsSheet"]
    VM["PicnickViewModel<br/>StateFlow + Search Prewarm + Actions"]
    SE["HybridSearchEngine<br/>Discord 語法 / 快速通道 / OCR AND / 向量矩陣 Z-score"]
    QID["QueryIntentDetector<br/>推薦標籤 &amp; 快速通道意圖解析"]
    OQP["OfflineQueryParser<br/>公開活動 / 場館 / 節日推斷"]
    AI["OnnxMultimodalEmbedder<br/>SigLIP 2 Vision(FP32) + Text(INT8) + 查詢 LRU"]
    OCR["OcrEngine<br/>ML Kit 中英 OCR + Normalized Boxes"]
    DB["PicnickDatabase (Room v8)<br/>photos / smart_albums / recent_searches / event_labels / clutter_dismissals"]
    MS["MediaStoreScanner<br/>來源分類(實拍/下載/截圖) + EXIF GPS"]
    GEO["OfflineGeoResolver + PlaceNameLocalizer<br/>台灣縣市鄉鎮修正 + 越英中譯與反向別名"]
    KP["KnowledgePackManager<br/>Seed Assets + GitHub 單向同步"]
    IDX["PhotoIndexWorker<br/>WorkManager 增量索引 &amp; 向量補齊"]
    COIL["Coil ImageLoader + MediaStoreThumbFetcher<br/>RAM 18% + 有界 48MB 256px 縮圖快取"]

    UI --> VM
    UI --> COIL
    UI --> QID
    VM --> SE
    VM --> IDX
    VM --> GEO
    VM --> KP
    SE --> QID
    SE --> OQP
    SE --> AI
    SE --> DB
    OQP --> KP
    IDX --> MS
    IDX --> OCR
    IDX --> AI
    IDX --> GEO
    IDX --> DB
```

### 核心檔案索引表

| 層級 | 檔案路徑（相對於 `app/src/main/java/com/picnick/app/`） | 職責摘要 |
|---|---|---|
| 啟動與 DI | `PicnickApp.kt` | `AppContainer` 單例容器、全域 Coil `ImageLoaderFactory`（`RGB_565`、`MemoryCache 18%`、`DiskCache 48MB`、註冊 `MediaStoreThumbFetcher`） |
| 主入口 | `MainActivity.kt` | Android 14+ 相片權限請求（含 `READ_MEDIA_VISUAL_USER_SELECTED`）、三頁籤導覽（搜尋／相簿／時間軸）、多層 `BackHandler`、看圖器與設定頁掛載 |
| AI 模型 | `ai/ModelConfig.kt` | SigLIP 2 預設參數（768 維、version=2、`minSimilarity=0.055`、`relativeScoreRatio=0.58`、原生繁中免繁轉簡）＋保留舊版 `TradToSimpConverter` |
| AI 模型 | `ai/ModelManager.kt` | HuggingFace 拆分式下載（`vision_model.onnx` FP32 355MB + `text_model_int8.onnx` INT8 270MB + `tokenizer.json` 33MB）、自動清理舊版不相容檔 |
| AI 模型 | `ai/MultimodalEmbedder.kt` | ONNX Runtime 拆分式按需載入、Text `BASIC_OPT` 加速冷啟動、96 筆文字向量 LRU 快取、分類原型 `category_prototypes_v2.bin` 磁碟快取 |
| AI 模型 | `ai/SentencePieceTokenizer.kt` | `JsonReader` 串流解析 33MB Gemma BPE `tokenizer.json`、零裝箱開放定址雜湊表、二進位快取 `tokenizer_cache_v2.bin`（~0.3s 還原） |
| AI 模型 | `ai/OcrEngine.kt` | ML Kit 中／英文辨識，輸出完整文字與正規化文字框座標 `ocrBoxesJson`（供原圖螢光筆動畫） |
| AI 模型 | `ai/FaceQualityAnalyzer.kt` | 端側人臉數量、張眼、微笑與清晰度品質分析基礎元件（搭配 Room v8 `faceCount` / `qualityScore` / `blurScore`） |
| 地理 | `data/geo/OfflineGeoResolver.kt` | 110m 網格快取、Android `Geocoder` 反查、修正台灣非六都 `臺灣省` 問題（正確輸出 `縣市·鄉鎮區`） |
| 地理 | `data/geo/PlaceNameLocalizer.kt` | 越南文變音符號剝離（`đ→d` + NFD）、常見越南城市／郡／區繁中化、中越英反向別名匹配與數字郡邊界防護 |
| 知識包 | `data/knowledge/KnowledgePackManager.kt`、`KnowledgeSyncWorker.kt`、`KnowledgeModels.kt` | 內建 seed JSON 與 GitHub `raw.githubusercontent.com` 單向只讀更新（`events_tw.json`、`venues_tw.json`、`holidays_tw.json`） |
| 資料庫 | `data/local/PicnickDatabase.kt`、`Entities.kt`、`Daos.kt`、`EmbeddingCodec.kt` | Room v8 正式遷移鏈（含 `clutter_dismissals` 與 `fileSizeBytes` / `manualCategoryKey` / `faceCount` / `qualityScore` / `blurScore` 基礎欄位）、int16 向量無損壓縮（768 維 = 1.5KB）、`PhotoSearchRow` 輕量投影避免 2MB `CursorWindow` 溢位 |
| 媒體 | `data/media/MediaStoreScanner.kt` | 同步 MediaStore 新增／修改／刪除、自動判定來源類型（`CAMERA` / `DOWNLOADED` / `SCREENSHOT`）、讀 EXIF 座標與檔案大小 |
| 設定 | `data/settings/AppPreferences.kt` | DataStore 偏好設定（暫停索引、僅充電閒置索引、每週知識包自動更新） |
| 領域邏輯 | `domain/SearchEngine.kt` | 混合檢索引擎：Discord 前綴語法、`ShortArray` 扁平記憶體向量矩陣快取、來源／地點 `<5ms` 快速通道、複合詞拆分、多提示詞集成、自適應 Z-score 截斷、同場拍攝／找相似圖 |
| 領域邏輯 | `domain/SearchTextNormalizer.kt` | 搜尋文字正規化工具（空白、標點與大小寫整理） |
| 領域邏輯 | `domain/QueryIntentDetector.kt` | 離線智慧標籤推薦器（截圖／相機／下載／含文字／台灣縣市／越南城市／場館／資料夾／時間與年份） |
| 領域邏輯 | `domain/OfflineQueryParser.kt` | 公開活動／節日／場館自然語言意圖拆解與軟加權推斷晶片 |
| 領域邏輯 | `domain/EventClusterEngine.kt` | 依時間空檔與 GPS 位移自動聚類活動膠囊，支援使用者自訂命名 |
| 索引背景 | `indexing/PhotoIndexWorker.kt` | 雙階段索引（Stage A OCR+EXIF+向量、Stage B 僅補算向量）；無待處理照片立即返回不卸載搜尋文字模型 |
| 介面狀態 | `ui/PicnickViewModel.kt` | 集中式 StateFlow、啟動時背景預熱 SigLIP 2 文字模型與向量矩陣、重解析地點進度追蹤 |
| 縮圖快取 | `ui/MediaStoreThumbFetcher.kt` | 專供 64~320px 格狀縮圖的有界 48MB 磁碟快取（命中 `<1ms`，未命中走系統 `loadThumbnail()`） |
| 介面畫面 | `ui/screens/SearchScreen.kt` | 可收闔精簡篩選清單、推薦標籤列、Discord 補全抽屜、三段式手繪稿日期點選器（總覽 / 1~12 月格 / 垂直滾輪年份）、結果高亮摘錄 |
| 介面畫面 | `ui/screens/AlbumsScreen.kt` | 活動膠囊（1 大 2 小拼貼）、來源相簿（相機實拍／下載／截圖）、智慧主題分類、動態智慧相簿 CRUD、裝置資料夾 |
| 介面畫面 | `ui/screens/TimelineScreen.kt` | 1~8 欄連續捏合縮放（原比例大圖＋統一 256px 縮圖鍵）、3 槽分組快取、方向性 18 張預載、右側滑塊與年月氣泡 |
| 介面畫面 | `ui/screens/PhotoDetailScreen.kt` | `HorizontalPager` 左右滑動、下滑透明背景拖曳離開、上滑顯示 EXIF 資訊、雙指縮放、OCR 左至右螢光筆畫線動畫、順藤摸瓜跳轉晶片 |
| 介面畫面 | `ui/screens/IndexSettingsSheet.kt` | 索引進度、失敗重試、SigLIP 2 模型下載與錯誤診斷、知識包更新與地點精準重解析進度條 |
| 文件 | `docs/COMPETITOR_ANALYSIS.md`（相對於專案根目錄） | Picnick vs Google Photos / Apple Photos 競品優劣勢分析與可借鏡功能藍圖 |

### 測試檔清單（`app/src/test/java/com/picnick/app/`，共 7 組、31 項單元測試全數通過）
- `ai/FaceQualityAnalyzerTest.kt`（3 項）：驗證人臉與畫面品質分數計算
- `data/geo/PlaceNameLocalizerTest.kt`（7 項）：越南文變音符號剝離、台灣省雜訊過濾、複合 `城市·行政區` 與數字郡邊界測試
- `data/local/RoomMigrationTest.kt`（4 項）：驗證 Room 正式遷移鏈（含 `v7 → v8`）不丟失既有資料
- `data/media/MediaStoreSourceClassifierTest.kt`（4 項）：驗證相機實拍／下載／截圖分類規則
- `domain/QueryIntentAndSemanticSearchTest.kt`（5 項）：驗證推薦標籤偵測、「截圖」與純地點 `<5ms` 快速通道、複合詞拆分、放寬後語意召回與矩陣快取
- `domain/SearchEngineSyntaxTest.kt`（6 項）：驗證 Discord 前綴語法、1 個月～9 年時區邊界、`sourceType` 優先權、智慧相簿、中越地點比對
- `domain/SearchTextNormalizerTest.kt`（2 項）：驗證搜尋文字正規化規則

---

## 3. 已完成功能清單（含 2026-12-27 最新一輪修復）

### A. 搜尋體驗與效能核心
1. **徹底解決內容搜尋超慢（數秒 → 毫秒級）**：
   - 改用 `PhotoDao.filterPhotosLite()` 輕量投影 `PhotoSearchRow`，完全排除 `embedding` 與 `ocrBoxesJson` 欄位，避免 16MB SQLite 資料表反覆觸發 Android 2MB `CursorWindow` 溢位重掃。
   - 新增 `HybridSearchEngine.EmbeddingMatrix` 扁平 `ShortArray` 記憶體向量快取，3,688 × 768 維內積計算耗時僅 ~3ms、零 GC 配置。
   - `OnnxMultimodalEmbedder`：改用 `BASIC_OPT` 加速載入、新增 96 筆查詢文字向量 LRU 快取；`PicnickViewModel` 啟動時背景預熱文字模型與向量矩陣；`PhotoIndexWorker` 無待處理或少量同步時不再卸載溫熱的文字模型。
2. **解決語意結果過於保守、不完全**：
   - 依 SigLIP 2 實際 sigmoid 相似度分布校準預設門檻：`minSimilarity` `0.10 → 0.055`、`relativeScoreRatio` `0.80 → 0.58`。
   - 新增 **Prompt Ensembling（多提示詞集成）與常用雙語同義詞擴充**（原始查詢 + `"一張${q}的照片"` / `"a photo of $q"` + 人物／美食／Cosplay／風景／貓／狗／夜景／旅遊等雙語擴充）。
   - 改採**自適應統計 Z-score 截斷**（候選 >= 25 時取 `max(threshold, relativeCutoff, mean + 1.30 * std)`；候選 < 25 避免小集合被統計誤殺）。
3. **智慧文字意圖偵測與推薦標籤（含快速通道）**：
   - `QueryIntentDetector` 即時偵測輸入詞是否像「**截圖**／相機實拍／下載／含文字」、「**地點**（相簿實際城市、台灣 22 縣市、越南常見城市、場館）」、「**資料夾**」、「**今年／去年／年份**」，在搜尋框下方顯示一鍵推薦標籤（如 `直接找截圖 (412)`、`地點：雲林縣 (1355)`）。
   - 搜尋框直接輸入「截圖」「雲林」「胡志明市」等關鍵字時，**直接走 `<5ms` 快速通道**跳過語意編碼器，避免慢速推論與視覺雜訊。
   - 複合詞如「`雲林 美食`」自動拆出地點加權，並只將「`美食`」送進 SigLIP 2 語意編碼。
4. **可收闔精簡篩選清單與單行提示字**：
   - 預設收起為單行快捷列（`篩選清單 ▾`、`地點`、`資料夾`、`日期`、`範圍`、`類型`）。
   - 選完條件、送出搜尋、清除搜尋或開始滑動結果時**自動收起並清除焦點關閉鍵盤**；展開清單與補全抽屜右上角皆有明確 `收起 ▴` 按鈕。
5. **三段式手繪稿日期點選器 (`SketchDatePickerDialog`)**：
   - 總覽頁預設顯示**今天**的「**年份 / 月 / 日**」三列。
   - 點「**月**」展開 `1~12 月` 3×4 格狀排開＋「不限月份（整年）」。
   - 點「**年**」切換為**垂直卷軸滾輪**（`LazyColumn` + `rememberSnapFlingBehavior` + 中央高亮＋漸層字級，右側附可點擊與拖曳的垂直滑塊）。
   - 點「**日**」可選單日或「整月（不限日）」。
   - 支援「**指定日期／年月**」與「**起迄區間**」兩種模式與「`整年 / 整月 / 單日`」粒度快捷鍵。
6. **精準 OCR 與螢光筆動畫**：
   - 移除舊版 FTS4 單字 `OR` 雜訊，改採完整詞組 `AND` 匹配。
   - 點開照片後依 `ocrBoxesJson` 在原圖上播左至右螢光筆畫線動畫。

### B. 時間軸與流暢度（「剛剛好」三層快取）
1. **有界 48MB 256px 縮圖磁碟快取 (`MediaStoreThumbFetcher`)**：僅攔截 64~320px 縮圖，命中直接以 `RGB_565` 解碼（`<1ms`），未命中走系統原生 `ContentResolver.loadThumbnail()`；每 40 次寫入檢查並維持 `<= 48MB` 容量上限。
2. **RAM 共享快取 (`18%`)**：調整 `PicnickApp` Coil `MemoryCache` 為 `18%` 並於搜尋結果牆與時間軸共用 `memoryCacheKey("thumb_256_${mediaId}")`。
3. **3 槽分組快取 + 方向性 18 張預載 (`TimelineScreen`)**：快取「日／月／年」三種粒度的分組列表（切頁籤零白屏閃爍）；滑動時僅朝目前滑動方向預載可視範圍外 18 張 `256px` 縮圖。
4. **連續雙指縮放與原比例檢視**：1~8 欄連續捏合不回彈跳回、雙指中心錨定；1 欄大圖採用照片原始長寬比；右側配可拖曳垂直滑桿與對應位置的年月氣泡。

### C. 相簿、活動與看圖器
- **活動膠囊**（`EventClusterEngine`）：離線聚類＋自訂活動命名＋1 大 2 小拼貼封面，命名後可於搜尋直接叫出整場活動。
- **來源相簿**：明確區分「相機實拍」、「下載／存圖」、「螢幕截圖」。
- **地名本地化**：台灣非六都正確顯示 `縣市·鄉鎮區`；越南地名去變音並中文化（如 `Thành phố Hồ Chí Minh` → `胡志明市`），中文搜尋可反向命中舊資料庫原名。
- **手勢看圖器**：`HorizontalPager` 左右滑動切圖、下滑透明背景拖曳離開、上滑顯示 EXIF 資訊、雙指縮放、點擊隱藏上下列、順藤摸瓜跳轉晶片（同場拍攝／找類似畫面／定位時間軸）。

---

## 4. 關鍵工程踩坑紀錄與已知取捨

| 問題／限制 | 根因與處置 |
|---|---|
| **SigLIP 2 視覺量化檔報錯 `ConvInteger(10)`** | ARM64 `onnxruntime-android 1.20.0` 未實作 `ConvInteger(10)`。目前改用 FP32 `vision_model.onnx`（355MB）＋ INT8 `text_model_int8.onnx`（270MB），已於 Redmi Note 14 Pro+ 5G (Android 16) 驗證正常推論。 |
| **SigLIP 2 文字池化對長度敏感** | 訓練時採固定 64 token、右補 `<pad>`、無 mask pooling；分詞器與 `OnnxMultimodalEmbedder` 皆嚴格對齊 `maxTextTokens = 64`。 |
| **SQLite 16MB 資料庫拖垮搜尋** | `photos` 表含 `embedding` 與 `ocrBoxesJson` BLOB/大字串，實機 `picnick.db` 約 16MB；`SELECT *` 溢位 2MB `CursorWindow` ~8 次。改為 `filterPhotosLite` 投影解決。 |
| **RAM 與磁碟快取邊界** | 因 ONNX 模型在原生層已佔用數百 MB，Coil RAM 快取刻意限制在 `18%`，自訂縮圖磁碟快取限制 `48MB`，預載僅限制在滑動方向 `18` 張。 |
| **Windows 開發機 JDK 坑** | `C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot` 的 `lib\modules` 損毀；需固定使用 `C:\Users\evan1\AppData\Local\Programs\jdk-17-clean\jdk-17.0.21.1+2`。 |
| **已記錄但尚未實作的 Backlog** | 端側人臉偵測與人物分群命名（`人物:阿明`）、智慧分類內手動勾選剔除／保留、模糊／重複照片清理、影片關鍵幀搜尋、OCR 準確度進一步調校、競品（Google Photos / Apple Photos）完整對標升級。 |

---

## 5. 自動化測試與實機完整測試清單（QA Checklist）

### 5.1 自動化建置與單元測試指令
```powershell
cd C:\Users\evan1\.gemini\antigravity\scratch\picnick
$env:JAVA_HOME='C:\Users\evan1\AppData\Local\Programs\jdk-17-clean\jdk-17.0.21.1+2'
$env:ANDROID_HOME='C:\Users\evan1\AppData\Local\Android\Sdk'
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain
```

### 5.2 實機功能測試清單（建議逐項驗證 `[ ]`）

#### 一、搜尋速度、語意召回與快速通道
- [ ] 在冷啟動進入 App 約 2~3 秒後，於搜尋欄輸入「美食」或「風景」，感受是否明顯變快（無多秒卡死）。
- [ ] 重複搜尋同一個詞第二次，確認幾乎瞬間出結果（命中文字向量 LRU 快取）。
- [ ] 搜尋「美食」「風景」「人物」「聚餐」「cosplay」時，檢查是否能召回更多合理照片（不再過度保守漏圖），且頂端高度相關。
- [ ] 在搜尋框直接輸入「**截圖**」並送出：確認幾乎瞬間列出所有截圖，且上方出現 `已直接篩選：螢幕截圖` 可取消推斷晶片。
- [ ] 在搜尋框直接輸入「**雲林**」或「**胡志明市**」：確認快速命中該地點照片且未誤觸發無關語意雜訊。
- [ ] 輸入複合查詢如「**雲林 美食**」：確認上方出現地點推斷晶片，並優先顯示雲林相關的美食照片。
- [ ] 在搜尋框輸入「**2025 雲林 LINE 截圖**」（尚未送出）：確認出現 `推薦標籤：` 横列（`時間：2025年`、`地點：雲林縣`、`資料夾：LINE`、`直接找截圖`）。
- [ ] 點擊任一推薦標籤後，確認原文字被移除、條件轉成膠囊，若無剩餘文字則自動收鍵盤並佔滿結果區。

#### 二、可收闔篩選清單與三段式日期點選器
- [ ] 搜尋框提示字「搜尋內容、文字或活動」確認為乾淨單行不換行。
- [ ] 進入搜尋頁或已有搜尋結果時，確認篩選清單預設為**收起**，僅留單行 `篩選清單 ▾` ＋快捷晶片。
- [ ] 點擊 `篩選清單 ▾` 展開，確認每列精簡單行且右上角有 `收起 ▴` 按鈕；點擊可立即收合。
- [ ] 點「地點」選某縣市（如雲林縣）後，確認補全清單自動收起、鍵盤消失、結果照片牆佔滿螢幕。
- [ ] 開始滑動結果網格時，確認展開中的清單自動收合並解除搜尋焦點。
- [ ] 點「**日期**」晶片打開新版日期選擇器：
  - [ ] 首屏顯示今天日期（`年 / 月 / 日` 三列），模式預設「指定日期／年月」。
  - [ ] 點「**月**」進入 1~12 月 3×4 格狀選擇；點任一月份可返回總覽並更新；點「不限月份（搜尋整年）」可切到整年。
  - [ ] 點「**年**」進入垂直卷軸年份滾輪；上下滑動會自動吸附對齊、中央年份放大高亮。
  - [ ] 拖曳年份滾輪右側的垂直滑塊，確認滾輪同步跳轉。
  - [ ] 點「**日**」可選特定日期或切回整月。
  - [ ] 切換到「**起迄區間**」模式可分別設定起日與迄日並正確篩選。
  - [ ] 套用後確認結果數量正確、膠囊顯示合理日期標籤。

#### 三、時間軸快取、捏合與拉桿
- [ ] 連續快速上下滑動時間軸數百張照片，確認縮圖載入順暢、無明顯白格閃爍或 GC 卡頓。
- [ ] 從「時間軸」切到「相簿」再切回「時間軸」，確認**秒開**不重算分組。
- [ ] 雙指捏合／張開時間軸（1~8 欄），確認縮放連續不往回彈跳，雙指中心附近照片位置穩定。
- [ ] 捏到 **1 欄**檢視大圖時，確認照片依**原始長寬比**呈現（直圖／橫圖不硬塞 1:1）。
- [ ] 拖曳右側垂直拉桿，確認年月氣泡跟著滑塊同步移動，放開約 1.2 秒後淡出。

#### 四、看圖器、OCR、相簿與離線安全性
- [ ] 搜尋照片內文字（如收據上的店家名稱或編號），點開照片確認左至右螢光筆畫線動畫位置正確。
- [ ] 在看圖器左右滑動切換前後張、雙指放大縮小、下滑時背景能透出上一頁（非白底）、上滑顯示拍攝資訊。
- [ ] 「相簿」頁籤確認「相機實拍／下載／截圖」三個來源相簿數字合理且可點入。
- [ ] 「相簿」頁籤替某活動膠囊改名後，回到搜尋輸入該名稱可整場叫出。
- [ ] 覆蓋安裝新版本後，確認原本 3,688+ 張索引、收藏、智慧相簿與活動命名全部完整保留。
- [ ] 關閉網路（飛航模式）後，確認搜尋、日期篩選、推薦標籤、活動膠囊、時間軸、看圖器 100% 可用。

---

## 6. 給審查 AI 的重點審查建議（Audit Focus Areas）

若你是受委託檢閱本專案的 AI，請特別針對以下 6 個面向進行嚴格審查並指出潛在問題或改善建議：

1. **快取一致性與生命週期**：
   - `HybridSearchEngine.EmbeddingMatrix` 以 `countEmbeddedByVersion(version)` 判斷是否失效；如果剛好「刪掉 1 張又新增 1 張」導致總數不變，會不會產生短暫 stale ID？（可檢視是否應加入 `MAX(indexedAtMillis)` 或 `SUM(mediaId)` 校驗。）
   - `MediaStoreThumbFetcher` 若使用者用其他 App 覆蓋編輯同一張 `mediaId` 照片（`dateModifiedSeconds` 變動），磁碟縮圖會不會沿用舊圖？
2. **執行緒安全與記憶體管理**：
   - `OnnxMultimodalEmbedder` 在 `ensureTextLoaded()` 與 `unloadTextModel()` 並發時的鎖順序是否絕無 deadlock 風險（`textLoadMutex` vs `textRunMutex`）？
   - `TimelineGroupCache` 使用靜態 `LruCache` 持有 `TimelinePhotoRow` 引用，是否存在記憶體壓力或跨使用者狀態殘留問題？
   - `SearchEngine` 的 `rememberKnownPlaces` 在上萬張照片時的 O(N) 掃描是否值得快取？
3. **語意搜尋準確度與 Z-score 邊界**：
   - 檢視 `HybridSearchEngine.kt` 第 4 段：SigLIP 2 的 `mean + 1.30f * std` 在「幾乎整本相簿都拍同一主題」（高基數真陽性）或「完全沒有相關照片」（純噪音）時的表現是否合理？
   - `encodeSemanticQuery` 的多提示詞等權重平均，對中英混合查詢或專有名詞（如動漫角色名）會不會稀釋原本的語意向量？
4. **查詢快速通道的誤判風險**：
   - `QueryIntentDetector.resolveExactPlace` 與 `resolveExactSourceType` 是否會誤傷「含地點名的普通詞」（例如 `"台南牛肉湯"` 是否被 `compound` 拆分正確處理？`"相機"` 如果使用者想找拍到相機的照片怎麼辦？）
5. **Compose UI 重組與手勢衝突**：
   - `SearchScreen.kt` 檔案已超過 1,800 行，建議評估拆分為 `SearchDatePickerDialog.kt`、`SearchFilterDrawers.kt`、`SearchResultGrid.kt` 以利維護。
   - `SketchDatePickerDialog` 中年份滾輪（`LazyColumn`）與右側拖曳滑塊同步時，是否有邊界抖動或 `dragFraction` 未歸零的極端情況？
6. **測試覆蓋缺口**：
   - 目前缺少針對 `MediaStoreThumbFetcher` 容量修剪、`TimelineGroupCache`、`OfflineGeoResolver`、`EventClusterEngine`、以及 `SketchDatePickerDialog` 閏年 `2/29` 邊界的單元／UI 測試。
