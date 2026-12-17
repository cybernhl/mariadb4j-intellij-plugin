# MariaDB4j Manager - IntelliJ IDEA Plugin

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Version](https://img.shields.io/badge/Version-1.0--SNAPSHOT-orange.svg)]()

**MariaDB4j Manager** 是一個專為 IntelliJ IDEA 開發者設計的插件，旨在提供「零安裝、零配置」的 MariaDB 資料庫開發體驗。透過整合 [MariaDB4j](https://github.com/vorburger/MariaDB4j) 核心，開發者可以直接在 IDE 中管理嵌入式 MariaDB 實例，解決傳統開發環境中 MySQL 安裝繁瑣及 SQLite 語法不相容的痛點。

---

## 🌟 核心特色

- **零安裝 (Zero Install)**：插件會根據作業系統與架構（Windows, macOS Intel/M1/M2, Linux）自動下載對應的 MariaDB 二進制文件。
- **100% MySQL 相容**：原生支援 `NOW()`, `TINYINT`, `JSON` 等 MySQL 語法，與生產環境保持一致。
- **項目級隔離**：預設將數據儲存在專案目錄內的 `.idea/mariadb4j/data`，實現不同專案間的資料隔離。
- **一鍵式管理**：
  - **Start / Stop / Restart**：快速控制資料庫生命週期；預設 port 被占用時會自動改用可用 port，並在面板明說實際 port。
  - **Load SQL**：載入 `*.sql` 腳本進行數據初始化或 Schema 更新，支援一次選取多檔或整個資料夾依序匯入。
  - **Reset & Mock**：快速清空並重建資料庫，執行前會先確認，並可選擇先備份。
  - **Backup / Restore / Open folders**：備份與還原資料庫，並可直接開啟 data／backup 等相關資料夾。
  - **SQL Query Console**：在面板內執行查詢（`Ctrl+Enter`），保留查詢歷史，危險語句執行前會跳出確認。
  - **Tables 分頁**：瀏覽資料表、列數近似值與大小，可對單表執行 `SELECT * LIMIT 100` 快速預覽。
  - **Status Verification**：Verify 結果直接顯示在面板，快速查看關鍵表列數與數據統計；面板同時顯示連線資訊與健康資訊（uptime、MariaDB 版本、資料表數量）。
  - **Log 主控台**：面板內顯示插件與 `mariadbd` 輸出，方便判讀啟動失敗原因。
  - **Tools 選單**：主要操作同時掛到 IDE 的 Tools 選單，不必先打開面板才能執行。
- **Settings 擴充**：可設定 `characterSet`（字元集）、`customDataDir`（自訂 data 目錄）與 `keyTables`（Verify 檢查的關鍵表清單）。
- **Auto Connect（尚未實作）**：目前仍是 stub，僅偵測 Database Tools 相關狀態，不會自動建立 data source 或寫入 `.idea/dataSources.xml`；評估見 [docs/Feature_Roadmap.md](docs/Feature_Roadmap.md)。

---

## 🚀 快速上手

### 1. 安裝需求
- **IntelliJ IDEA**: 2022.2 (Build 222) 以上版本。
- **JDK**: 插件執行需要 JBR 17 (IDE 內建)。

### 2. 使用步驟
1. 安裝插件後，在 IDE 右側或底部工具欄找到 **MariaDB4j** 面板。
2. 點擊 **Start**：插件會自動偵測環境，首次啟動會下載約 50-100MB 的 MariaDB Binary。若預設 port 被占用，插件會自動改用可用 port 並在面板明說實際 port，請以面板顯示的連線資訊為準。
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
- **可配置項**：Settings 提供 `characterSet`、`customDataDir`、`keyTables` 等設定，適應不同私服專案的字元集、data 位置與關鍵表清單。
- **建置**：專案已補齊 Gradle wrapper，可直接以 `./gradlew` 建置，不需預先安裝 Gradle。

---

## 📁 專案結構

- `mariaDB4j-core`: 核心 Java 庫，負責與 MariaDB 二進制交互。
- `mariadb4j-intellij-plugin`: IntelliJ 插件實作模組，包含 UI 與 IDE Service。
- `docs/`: 包含詳細的技術調查報告、實作計畫與開發日誌。
- 功能研究、定位判斷、已實作清單與下一批候選功能見 [docs/Feature_Roadmap.md](docs/Feature_Roadmap.md)。

---

## 🤝 貢獻與開發

如果您想參與開發，請參考 `docs/Development_Log.md`。

### 編譯指令
```bash
./gradlew :mariadb4j-intellij-plugin:buildPlugin
```

### 運行沙盒測試
```bash
./gradlew :mariadb4j-intellij-plugin:runIde
```

---

## 📜 鳴謝
本專案基於 [vorburger/MariaDB4j](https://github.com/vorburger/MariaDB4j) 進行二次開發與 IDE 整合。

---
**Maintainer**: AI Assistant (Project: MariaDB4j Manager)
