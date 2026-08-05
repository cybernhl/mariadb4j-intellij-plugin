# Dependency Analysis and Pure Kotlin Alternative Evaluation

本文件針對 `mariadb4j-intellij-plugin` 及其核心庫 `mariaDB4j-core` 目前使用的主要依賴進行分析，評估是否可以使用 Pure Kotlin 或標準 Java API 替代，以減少依賴體積與複雜度。

## 依賴列表與現狀分析

### 1. Spring Framework (`spring-core`, `spring-context`)
*   **目前用途**: 
    *   主要用於 `ch.vorburger.mariadb4j.Util.extractFromClasspathToFile`。
    *   使用 `PathMatchingResourcePatternResolver` 進行類路徑資源掃描（例如 `classpath*:/**`），這對於從 JAR 中解壓 MariaDB 二進制文件與 SQL 腳本至關重要。
    *   經檢查，`spring-context` 目前似乎沒有被程式碼直接使用（`MariaDB4jSpringService` 並不在目前的 `mariaDB4j-core` 原始碼中）。
*   **Pure Kotlin 替代方案**:
    *   **挑戰**: Kotlin/JVM 標準庫並未內建強大的 Ant 風格路徑匹配或跨多個 JAR 的資源掃描機制。
    *   **替代**: 可手動遍歷 `ClassLoader.getResources("")` 並使用 `java.util.zip.ZipInputStream` 處理 JAR 內容，但邏輯較為複雜且容易在不同環境下（如 IntelliJ Plugin 的 PluginClassLoader）出錯。
    *   **評估**: 
        *   `spring-core`: **保留 (Keep)**。其資源路徑解析非常成熟且健壯。
        *   `spring-context`: **建議移除 (Remove)**。目前專案似乎僅依賴 `spring-core` 的資源功能，`spring-context` 可能為冗餘依賴。

### 2. `ch.vorburger.exec:exec`
*   **目前用途**: 
    *   管理外部 `mysqld` 進程。
    *   提供啟動、停止、超時控制、監控控制台輸出（等待 "ready for connections" 字樣）以及 JVM 關閉掛鉤（Shutdown Hook）等功能。
*   **Pure Kotlin 替代方案**:
    *   **替代**: 使用 Java 的 `ProcessBuilder`。結合 Kotlin Coroutines 可以實現非阻塞的串流處理（stdout/stderr）。
    *   **挑戰**: `ch.vorburger.exec` 是由 MariaDB4j 同一作者開發的專用庫，封裝了許多邊界情況。
    *   **評估**: **保留 (Keep)**。該庫體積極小且功能專一，替換成 Pure Kotlin 需要重寫大量進程管理邏輯。

### 3. `org.apache.commons:commons-lang3`
*   **目前用途**: 
    *   `StringUtils`: `isNotBlank`, `join` 等。
    *   `SystemUtils`: `JAVA_IO_TMPDIR`, `IS_OS_WINDOWS`, `IS_OS_MAC` 等。
*   **Pure Kotlin 替代方案**:
    *   `StringUtils.isNotBlank(s)` -> `s?.isNotBlank() ?: false`
    *   `StringUtils.join(list, " ")` -> `list.joinToString(" ")`
    *   `SystemUtils.JAVA_IO_TMPDIR` -> `System.getProperty("java.io.tmpdir")`
    *   `SystemUtils.IS_OS_WINDOWS` -> `System.getProperty("os.name").contains("Windows", ignoreCase = true)`
*   **評估**: **強烈建議替換 (Replace)**。Kotlin 標準庫已涵蓋大部分需求，這是一個可以輕易移除的外部依賴。

### 4. `commons-io:commons-io`
*   **目前用途**: 
    *   `FileUtils`: `forceMkdir`, `copyURLToFile`, `deleteDirectory` 等。
    *   `IOUtils`: `toInputStream`, `closeQuietly` 等。
*   **Pure Kotlin 替代方案**:
    *   `FileUtils.forceMkdir(dir)` -> `dir.mkdirs()`
    *   `FileUtils.deleteDirectory(dir)` -> `dir.deleteRecursively()`
    *   `FileUtils.copyURLToFile(url, file)` -> `url.openStream().use { input -> file.outputStream().use { output -> input.copyTo(output) } }`
    *   `IOUtils.toInputStream(str, charset)` -> `str.byteInputStream(charset)`
*   **評估**: **建議替換 (Replace)**。Kotlin 對於 `File` 與 `InputStream`/`OutputStream` 有非常豐富的擴展函數（`kotlin.io`），足以替代 Commons IO。

---

## 總結評估表

| 依賴項 | 替換難度 | 建議 | 備註 |
| :--- | :--- | :--- | :--- |
| Spring Core/Context | 高 | **保留** | 若要移除，需手動實作資源掃描邏輯，風險較高。 |
| ch.vorburger.exec | 中 | **保留** | 核心組件，替換工作量大，且該庫本身很輕量。 |
| Commons Lang3 | 低 | **替換** | Kotlin 標準庫已有完整對應。 |
| Commons IO | 低 | **替換** | Kotlin 的 `kotlin.io` 擴展函數已足夠。 |

## 後續步驟建議

1.  **逐步重構**: 首先在 `mariaDB4j-core` 中將 `StringUtils` 與 `FileUtils` 的呼叫點改為 Kotlin/Java 標準 API。
2.  **更新 Gradle 配置**:
    *   一旦移除 `mariaDB4j-core` 對 Commons Lang/IO 的依賴，即可從 `mariadb4j-intellij-plugin/build.gradle.kts` 中移除。
    *   針對 Spring 依賴，目前在 `mariaDB4j-core` 是 `compileOnly`，而在 Plugin 是 `implementation`。如果未來計畫將 Plugin 與 Spring 完全解耦，需考慮重寫 `Util.extractFromClasspathToFile`。
