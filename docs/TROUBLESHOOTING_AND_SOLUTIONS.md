# MariaDB4j IntelliJ Plugin - 開發與疑難排解文件 (2026/08/05)

本文件詳述了在開發 MariaDB4j IntelliJ Plugin 過程中遭遇的核心問題、除錯過程及最終解決方案。

---

## 1. 插件版本相容性問題 (Plugin Compatibility)

### **問題描述**
插件需要支援從 IntelliJ 2022.2 (Build 222) 到 2026+ 的所有版本，但 Gradle 建置時會自動將 `since-build` 覆寫為當前開發環境的版本 (241)。

### **解決方案**
修改 `build.gradle.kts` 中的 `intellijPlatform` 配置，明確指定支援範圍：
```kotlin
intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild.set("222") // 支援 2022.2+
            untilBuild.set("263.*") // 支援至 2026 年末
        }
    }
}
```

---

## 2. 缺失系統依賴 (OS Dependencies - Linux)

### **問題描述**
MariaDB 二進制檔案在 Linux 上依賴較舊的 `libncurses5` 與 `openssl 1.1`，但在現代發行版（如 Ubuntu 24.04+）中已預設移除。要求使用者手動 `sudo apt install` 體驗不佳且需要管理員權限。

### **處理過程**
- **嘗試 1**：引導使用者執行指令（失敗：使用者權限問題）。
- **嘗試 2**：使用 GitHub Release 下載（失敗：連結失效且結構不穩定）。
- **最終方案**：
    - 實作 `BinaryDownloader` 動態下載 Debian 官方的 `.deb` 包。
    - 使用 `ar` 與 `tar` 進行「非管理員權限解壓」，將 `.so` 檔案提取至使用者家目錄的 `libs/`。
    - 透過 `LD_LIBRARY_PATH` 進行使用者連結，無需系統 UAC。

---

## 3. 二進制路徑定位與 Maven 結構 (Binary Path Resolution)

### **問題描述**
直接從 MariaDB 官方 Archive 下載的 `.tar.gz` 連結不穩定（時常 404），且解壓後目錄層級過深（如 `mariadb-xxx/bin/`），導致插件找不到執行檔。

### **處理過程**
- **方案**：改用 **Maven Central** 提供的 `mariaDB4j-db-*` Artifacts。
- **優化**：實作 `findBaseDir` 智慧搜尋演算法，自動在解壓路徑中定位包含 `bin/mariadbd` 的真實目錄，解決不同平台路徑命名不一致的問題。

---

## 4. macOS 誤報依賴缺失 (False-Positives on Mac)

### **問題描述**
現代 macOS (Ventura+) 將系統庫移入 `dyld shared cache`，導致 `/usr/lib/libncurses.dylib` 等實體檔案消失。原有的 `File.exists()` 檢查會失效，導致插件持續噴出錯誤通知。

### **解決方案**
更新 `DependencyChecker.java`，在 macOS 平台上預設判定系統庫已存在（因為啟動時 dyld 會自動連結），徹底消除誤報訊息。

---

## 5. 運行時類別缺失 (NoClassDefFoundError)

### **問題描述**
啟動時報錯 `org.springframework.core.io.support.ResourcePatternResolver` 找不到。原因是 `mariaDB4j-core` 將 Spring 標記為 `compileOnly`，並未打包進 Plugin。

### **解決方案**
在插件的 `build.gradle.kts` 中明確加入 Spring 核心依賴：
```kotlin
dependencies {
    implementation("org.springframework:spring-core:6.2.3")
}
```

---

## 6. 大型 SQL 檔案載入與 Reset 失敗

### **問題描述**
- 執行 `Load SQL` 讀取 30MB 檔案時，因為原代碼使用 Classpath 讀取而找不到絕對路徑，且會導致 IDE 畫面凍結。
- `Reset DB` 功能因找不到臨時 SQL 腳本而報錯。

### **解決方案**
- **串流處理**：改用 `InputStream` 方式調用 `db.source()`，支援讀取實體硬碟檔案。
- **背景任務**：將執行過程封裝進 `Task.Backgroundable`，提供進度條並不阻塞 UI。
- **內存 Reset**：將 Reset 指令改為 `ByteArrayInputStream` 直接傳入，不再建立實體 Temp 檔案。

---

## 7. 重要路徑資訊

- **二進制根目錄**：`~/.mariadb4j/bin/11.4.5/[platform]/`
- **本地庫目錄**：`~/.mariadb4j/bin/11.4.5/[platform]/osx/libs/`
- **資料庫數據**：`ProjectDir/.idea/mariadb4j/data`

---
**維護者**：Neo Chang / AI Assistant
**最後更新日期**：2026/08/05
