# MariaDB4j 專案源碼調查與版本配置報告

## 1. 源碼位置說明
*   **`mariaDB4j-core`**: 包含核心 Java 程式碼（如 `DB.java`, `DBConfigurationBuilder.java`）。
*   **`mariaDB4j`**: 僅作為整合測試模組，內容主要為 `src/test`。

## 2. 插件版本配置
根據使用者需求，設定插件相容性：
*   **最低支援版本**: IntelliJ IDEA 2022.2 (內建 OpenJDK 17)。
*   **目標開發版本**: 嘗試設定為 2026.2 (Build 262.8665.337)，但由於 Gradle 插件倉庫同步問題，暫時將開發依賴版本設為 **2024.1** 以確保編譯與同步正常。
*   **相容性範圍**: `plugin.xml` 中設定 `since-build="222"` (2022.2) 至 `until-build="262.*"` (2026.2)。

## 3. 已實現功能
*   **SQL 載入 (Load SQL)**: 
    *   在 Tool Window 增加 "Load SQL" 按鈕。
    *   實作 `MariaDB4jProjectService.loadSql()`，透過 `FileChooser` 選擇 `.sql` 文件並透過 `db.source()` 執行。
*   **平台自動識別**: `PlatformDetector` 支援偵測 2026 年主流作業系統與架構。
