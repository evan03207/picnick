# Picnick

Picnick 是以本機搜尋為主的 Android 相簿。可以用截圖裡的文字、照片內容、日期或地點找圖，也能把常用條件存成智慧相簿。

## 下載 Android 測試版

[下載 Picnick 0.2.0-beta.9 APK](https://github.com/evan03207/picnick/releases/download/v0.2.0-beta.9/Picnick-0.2.0-beta.9-release.apk) · [版本說明與 SHA-256](https://github.com/evan03207/picnick/releases/tag/v0.2.0-beta.9)

支援 Android 10 以上，安裝檔約 160 MB。這是公開測試版，仍在收集相容性、搜尋準確度與初次索引耗電的回饋。可先只授權少量測試照片。若裝置已有舊版 Debug，請先閱讀版本說明，避免解除安裝時遺失 App 內的資料。

## 開始使用

1. 在 Android 10 以上的裝置或模擬器安裝 App，選擇允許讀取的照片。第一次試用建議先準備一小批測試照片。
2. 開啟設定查看索引進度。尚未完成索引的照片可能不會出現在搜尋結果中。
3. 在搜尋頁輸入關鍵字，例如收據上的店名，按搜尋送出。可以再依日期、資料夾或截圖等條件縮小範圍。
4. 要用「海邊的狗」這類畫面描述找圖，請在設定下載語意搜尋模型，並等待照片的語意索引建立。
5. 在「相簿」選擇「尋找重複照片」或「尋找相似照片」。重複照片先按大小篩選，再以全檔 SHA-256 比對。系統若未提供原檔，結果會標示原檔未確認。相似照片可能有重要差異，請逐張檢視後再決定是否保留。

## 資料與網路

文字辨識、圖文向量計算與搜尋都在裝置上執行。照片索引包含辨識出的文字及其他可能敏感的資訊，請勿將索引、私人照片或未遮蔽的記錄附在問題回報中。

- 語意搜尋使用 SigLIP 2。視覺模型、文字模型和分詞資料由 App 從 Hugging Face 下載，原始碼倉庫不含模型權重。
- 台灣活動、節日及場館的種子資料隨 App 提供。知識包更新從 GitHub 下載。
- 上方提供的 0.2.0-beta.9 安裝包預設開啟每週知識包更新檢查，可在設定關閉。目前主分支的 0.2.0-beta.10 原始碼改為預設關閉，保留你先前明確選擇的開關狀態。兩版都可以手動檢查更新。
- 背景索引以本機城市表比對地點。只有在你手動同意該次精準地點解析後，才會將照片經緯度交由 Android 系統的 Geocoder 查詢地名。系統服務可能透過網路處理座標。

## 從原始碼建置

使用 JDK 17、Android SDK Platform 35 和專案內的 Gradle Wrapper。以 Android Studio 開啟專案根目錄，或將 `ANDROID_HOME` 設為本機 SDK 路徑。第一次建置需要連網取得 Gradle 和相依套件。

**Windows PowerShell**

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

**macOS 或 Linux**

```sh
sh ./gradlew :app:assembleDebug
sh ./gradlew :app:testDebugUnitTest
```

測試用 APK 位於 `app/build/outputs/apk/debug/app-debug.apk`。可從 Android Studio 選擇模擬器執行。Debug APK 僅供開發測試，正式發行需另行簽署。

## 參與開發

| 路徑 | 用途 |
| --- | --- |
| [app/src/main/java/com/picnick/app](app/src/main/java/com/picnick/app) | Kotlin 原始碼。畫面在 `ui`，搜尋邏輯在 `domain`，模型與索引在 `ai`、`indexing` |
| [app/src/main/assets/knowledge_seed](app/src/main/assets/knowledge_seed) | 隨 App 打包的初始資料 |
| [app/src/test](app/src/test) | 單元測試與 Robolectric 介面測試 |
| [app/schemas](app/schemas) | Room 資料庫版本與遷移測試所需結構 |
| [knowledge_packs](knowledge_packs) | App 讀取的更新清單與來源資料 |

請從最新的 `main` 開分支，每次提交集中處理一件事。修改行為時附上回歸測試，調整資料庫時保留舊版結構並測試升級。提交前執行上方兩個指令，並用 `git diff --cached` 確認只包含預期檔案。

修改知識包時，用 Python 3.12 執行 `python scripts/build_knowledge_packs.py`，核對輸出的版本、檔案網址和 SHA-256 是否與 [更新清單](knowledge_packs/manifest.json) 一致。產物位於 `dist/knowledge/`，不需要提交。一般 App 建置不需要 Python。

送出 Pull Request 時，請說明修改原因、測試結果和仍待確認的項目。回報問題時請附版本或提交編號、裝置型號、Android 版本、重現步驟與預期結果。
