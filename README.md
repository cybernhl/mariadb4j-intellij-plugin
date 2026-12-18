# MariaDB4j Manager - IntelliJ IDEA Plugin

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Version](https://img.shields.io/badge/Version-1.0--SNAPSHOT-orange.svg)]()

**MariaDB4j Manager** 是一個專為 IntelliJ IDEA 開發者設計的插件，旨在提供「零安裝、零配置」的 MariaDB 資料庫開發體驗。透過整合 [MariaDB4j](https://github.com/vorburger/MariaDB4j) 核心，開發者可以直接在 IDE 中管理嵌入式 MariaDB 實例，解決傳統開發環境中 MySQL 安裝繁瑣及 SQLite 語法不相容的痛點。

![MariaDB4j Tool Window — Default 實例運行中](docs/images/tool-window-running.jpg)

*Tool Window 實機畫面（macOS Apple Silicon）：Default 實例 RUNNING、MariaDB 11.4.5、NORMAL preset 256MB/100 conn、Log 分頁即時顯示 mariadbd 輸出。Data Dir 路徑已遮蔽。*

---

## 🌟 核心特色

- **零安裝 (Zero Install)**：插件會根據作業系統與架構（Windows x64, macOS Apple Silicon, Linux x64；MariaDB 11.4.5 未發布 macOS Intel 二進制，該平台會明確報錯）自動下載對應的 MariaDB 二進制文件。
- **100% MySQL 相容**：原生支援 `NOW()`, `TINYINT`, `JSON` 等 MySQL 語法，與生產環境保持一致。
- **項目級隔離**：預設將數據儲存在專案目錄內的 `.idea/mariadb4j/data`，實現不同專案間的資料隔離。
- **多實例 (Multi-Instance)**：同一個專案可建立多個實例 profile（例如 Company A / Company B、產品 A / 產品 B），各自有 port、database、字元集與 data 目錄，可同時運行並在面板上方切換；下方所有操作（Query/Tables/Verify/Log/Backup）都作用於目前選取的實例。舊版單實例設定會自動遷移成名為 Default 的 profile，沿用原 `.idea/mariadb4j/data` 路徑，既有資料不消失；新實例預設資料放在 `.idea/mariadb4j/instances/<slug>/data`，備份同理分子目錄。
- **一鍵式管理**：
  - **Start / Stop / Restart**：快速控制資料庫生命週期；預設 port 被占用時會自動改用可用 port，並在面板明說實際 port。
  - **Load SQL**：載入 `*.sql` 腳本進行數據初始化或 Schema 更新，支援一次選取多檔或整個資料夾依序匯入。
  - **Reset & Mock**：快速清空並重建資料庫，執行前會先確認，並可選擇先備份。
  - **Backup / Restore / Open folders**：備份與還原資料庫，並可直接開啟 data／backup 等相關資料夾。
  - **SQL Query Console**：在面板內執行查詢（`Ctrl+Enter`），保留查詢歷史，危險語句執行前會跳出確認。
  - **Tables 分頁**：瀏覽資料表、列數近似值與大小，可對單表執行 `SELECT * LIMIT 100` 快速預覽。
  - **Status Verification**：Verify 結果直接顯示在面板，快速查看關鍵表列數與數據統計；面板同時顯示連線資訊與健康資訊（uptime、MariaDB 版本、資料表數量）。
  - **Log 主控台**：面板內顯示插件與 `mariadbd` 輸出，方便判讀啟動失敗原因。
  - **Tools 選單**：主要操作同時掛到 IDE 的 Tools 選單，不必先打開面板才能執行（作用於目前選取的實例）。
  - **性能限制**：每個實例可選資源 preset（Light 64MB/20 連線、Normal 256MB/100 連線、Custom 手填記憶體上限與最大連線數），啟動時以 `innodb-buffer-pool-size` / `max-connections` 等參數傳給 mariadbd；另有同時啟動實例數上限（Settings，預設 3）與 per-instance 閒置自動停止（分鐘，0=關閉；只看插件操作，外部程式長連線不計）。
  - **跨實例串聯輔助**：Query Console 的「Cross-Instance SQL...」可選來源實例＋表名，產生 FEDERATED 建表 SQL 範本填入編輯器供檢查修改後自行執行（需欄位定義與來源表一致、FEDERATED 引擎可用）。同一實例內的多個 schema 則可直接跨 schema JOIN，不需要 FEDERATED。
- **Settings 擴充**：可設定 `characterSet`（字元集）、`customDataDir`（自訂 data 目錄）與 `keyTables`（Verify 檢查的關鍵表清單）。
- **Auto Connect（尚未實作）**：目前仍是 stub，僅偵測 Database Tools 相關狀態，不會自動建立 data source 或寫入 `.idea/dataSources.xml`；評估見 [docs/Feature_Roadmap.md](docs/Feature_Roadmap.md)。

---

## 🚀 快速上手

### 1. 安裝需求
- **IntelliJ IDEA**: 2022.2 (Build 222) 以上版本。
- **JDK**: 插件執行需要 JBR 17 (IDE 內建)。

### 2. 使用步驟
1. 安裝插件後，在 IDE 右側或底部工具欄找到 **MariaDB4j** 面板。
2. 在面板上方選擇實例（預設只有 Default；按 **Add** 可新增第二個實例，自動配下一個未用 port），點擊 **Start**：插件會自動偵測環境，首次啟動會下載約 50-100MB 的 MariaDB Binary。若預設 port 被占用，插件會自動改用可用 port 並在面板明說實際 port，請以面板顯示的連線資訊為準。**Start All / Stop All** 可一次啟停所有實例（受同時啟動上限約束）。
3. 點擊 **Load SQL**：選擇專案中的 SQL 初始化腳本進行執行，可一次選取多檔或整個資料夾。
4. **連接資料庫**：
   - **JDBC URL**: `jdbc:mariadb://localhost:3306/test` (預設；實際 port 以面板連線資訊為準)。
   - **User**: `root` / **Password**: (空)。
5. **快速驗證**：用 **Query Console**（`Ctrl+Enter` 執行）或 **Tables** 分頁確認資料已正確匯入；需要回到乾淨狀態時用 **Reset & Mock**，重要資料先用 **Backup** 備份。

---

## 🛠 技術實作細節

- **二進制管理**：模仿 Gradle Wrapper 機制，將 Binary 快取於 `~/.mariadb4j/bin/`。
- **環境自我檢測**：啟動前自動檢查 OS 層級的依賴（如 `openssl`, `libncurses`），並在缺失時提供安裝建議。
- **生命週期綁定**：支援隨專案開啟自動啟動，隨專案關閉自動停止（可在 Settings 中配置）。
- **進程監控**：透過 Java 代碼精確控制 `mysqld` 守護進程，確保不會產生殭屍進程；面板以狀態機呈現啟動／運行／停止／錯誤狀態，並顯示 uptime、版本與資料表數量等健康資訊。
- **可配置項**：Settings 提供 Default 實例欄位、`keyTables` 與同時啟動實例數上限；各實例 profile（port、字元集、data 目錄、資源 preset/上限、autoStart、閒置自動停止）在面板上方以 Add/Edit/Duplicate/Remove 管理。移除實例不會刪除其 data 目錄。
- **A/B 模擬範例**：建立 `Company A`（port 3306）與 `Company B`（port 3307）兩個實例，各自 Load SQL 匯入 schema，應用程式分別連兩個 JDBC URL 即可模擬跨公司部署；要跨實例查表，用 Query Console 的 Cross-Instance SQL 產生 FEDERATED 範本，或先 Backup 一邊、Restore/Load 到另一邊的另一個 schema 後同實例 JOIN。若只是同版本多套資料，同一實例多 schema 更省資源且可直接 JOIN，見 [docs/Feature_Roadmap.md](docs/Feature_Roadmap.md) 第 5 章。
- **建置**：專案已補齊 Gradle wrapper，可直接以 `./gradlew` 建置，不需預先安裝 Gradle。

---

## 📁 專案結構（第四批：shared subproject + headless CLI）

```
:mariadb4j-core              無 IDE 依賴的共用核心（嚴禁 com.intellij import）
  ├─ ch.vorburger.mariadb4j          MariaDB4j runtime（DB/設定/程序管理）
  ├─ ch.vorburger.mariadb4j.core     InstanceEngine（多實例狀態機/操作）、BinaryDownloaderCore
  └─ ch.vorburger.mariadb4j.intellij 模型型別（InstanceProfile/DbState 等；套件名保留舊名，
                                      FQCN 不變，既有 .idea/mariadb4j.xml 設定相容）
:mariadb4j-intellij-plugin   IntelliJ 插件：UI/Settings/Actions，適配 core 引擎
:mariadb4j-cli               Headless CLI：serve/load/verify/query/backup，不需 IDE
docs/                        技術調查、實作計畫與開發日誌
```

- 功能研究、定位判斷、已實作清單與下一批候選功能見 [docs/Feature_Roadmap.md](docs/Feature_Roadmap.md)。

## 💻 Headless CLI（不開 IDE 也能起 DB）

下載：GitHub Actions run 的 Artifacts 區有 `mariadb4j-cli-<commit sha>`，解開後
`bin/mariadb4j-cli`（Windows 用 `bin/mariadb4j-cli.bat`）即可執行，需 JDK 17+。
本機建置：`./gradlew :mariadb4j-cli:installDist`。

```bash
# 前景啟動（Ctrl+C 乾淨停止），印出 JDBC URL
mariadb4j-cli serve --port 3306 --db lineage --data-dir ./.mariadb4j/data

# 私服 smoke 情境：匯入 schema → 驗證關鍵表 → 查詢 → 備份
mariadb4j-cli load schema.sql seed/ --db lineage --data-dir ./.mariadb4j/data
mariadb4j-cli verify --db lineage --key-tables accounts,characters,etcitem,droplist
mariadb4j-cli query --sql "SELECT COUNT(*) FROM accounts;" --db lineage
mariadb4j-cli backup --db lineage --out ./lineage-backup.sql

# 對已在跑的實例（插件或 serve）直接查詢，不另外啟動
mariadb4j-cli query --existing --port 3306 --db lineage --sql "SELECT 1;"
```

- 指令：`serve` / `load`（`--keep-running` 匯完轉 serve）/ `verify`（空 DB 或關鍵表缺失 exit 1）/
  `query`（`--existing` 連既有 port）/ `backup`；`--help` 有完整說明。
- 常用參數：`--port --db --data-dir --charset --memory --max-connections --preset
  LIGHT|NORMAL|CUSTOM --key-tables --sql --out`，也可 `--config profile.properties`
  （或扁平 JSON）提供預設值，命令列優先。首次執行會下載 MariaDB binary 到 `~/.mariadb4j/bin`。
- CI 的 `cli-smoke` job 會真的起 MariaDB 跑 load/verify/query/serve/backup 全流程驗證。

---

## 🤝 貢獻與開發

如果您想參與開發，請參考 `docs/Development_Log.md`。

### 編譯指令
```bash
./gradlew :mariadb4j-intellij-plugin:buildPlugin   # 插件 zip
./gradlew :mariadb4j-cli:installDist              # CLI（build/install/mariadb4j-cli/bin/）
./gradlew :mariadb4j-cli:distZip                  # CLI 發佈 zip
```

### 運行沙盒測試
```bash
./gradlew :mariadb4j-intellij-plugin:runIde
```

### 從 GitHub Actions 下載插件 zip
每次 push 到 `master`（或在 Actions 頁面手動觸發 **Build Plugin** workflow），GitHub Actions 會自動建置插件：

1. 到 repo 的 **Actions** 頁面，點進最新一次 **Build Plugin** run。
2. 在 run 頁面下方 **Artifacts** 區下載 `mariadb4j-intellij-plugin-<commit sha>`（插件）或
   `mariadb4j-cli-<commit sha>`（headless CLI），保留 30 天。
3. 下載下來的是 artifact 壓縮包，**先解開一層**，裡面才是插件本體的 zip（例如 `mariadb4j-intellij-plugin-1.0-SNAPSHOT.zip`）。
4. 在 IntelliJ IDEA 開 **Settings → Plugins → 齒輪圖示 → Install Plugin from Disk...**，選解開後的插件 zip，安裝後重啟 IDE。

---

## 📜 鳴謝
本專案基於 [vorburger/MariaDB4j](https://github.com/vorburger/MariaDB4j) 進行二次開發與 IDE 整合。

---
**Maintainer**: AI Assistant (Project: MariaDB4j Manager)
