# Picnick

**Picnick** 是一款**完全離線優先**的 Android 智慧相簿 App，專注於解決「記得照片內容或畫面上的文字，但忘了哪天拍的」的找圖痛點。

## v1 MVP 核心功能
- **端側語意搜尋**：支援中英文自然語言描述找圖（以端側多模態圖文模型產生本機向量，不需上傳雲端）。
- **圖內文字搜尋（OCR）**：離線辨識截圖、收據、白板、菜單、路牌上的中英文文字，並透過 SQLite FTS5 即時檢索。
- **預設主題分類 ＋ 動態智慧相簿**：利用圖文向量 zero-shot 自動分類，並可儲存自訂查詢條件成為動態智慧相簿。
- **複合篩選（內容 × 脈絡）**：支援依截圖／含文字／時間區間／離線城市地名篩選。
- **混合背景索引排程**：首啟前景優先索引最近 500 張照片，其餘在充電與閒置時由 WorkManager 背景補齊，提供進度追蹤與暫停控制。
- **輕量 3 分頁介面**：搜尋、相簿、時間軸，含全螢幕檢視、收藏、分享、刪除與複製 OCR 文字。

## 技術架構
- **語言與 UI**：Kotlin + Jetpack Compose + Material 3
- **端側 AI**：ONNX Runtime Mobile（首啟下載模型，支援 NNAPI/GPU）+ ML Kit Text Recognition v2（中英離線）
- **資料儲存**：Room + SQLite FTS5 + 本機向量檢索（float16 / cosine similarity）
- **背景工作**：WorkManager + Foreground Service

## 建置需求
- Android Studio / JDK 17+ / Android SDK (compileSdk 35, minSdk 29)
