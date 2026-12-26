# DysyncApp 构建指南

## 环境要求

- JDK 25（构建工具；Gradle 9.3.1 支持在 JDK 25 上运行，AGP 9.1.1 最低要求 JDK 17）
- Gradle 9.3.1（仓库含 `gradlew`）
- Android SDK API 37
- Android Build Tools 37.0.0
- 字节码目标保持 Java 17：Android 运行时不支持 Java 25 字节码，不要随构建 JDK 一起升

## 本地构建

```bash
# 安装依赖
gradle clean

# 构建 Release APK
gradle assembleRelease

# 输出路径
# app/build/outputs/apk/release/app-release.apk
```

## GitHub Actions 自动构建

工作流文件：`.github/workflows/build-apk.yml`

### 触发方式

- 推送到 `main` 分支自动触发
- 手动触发（Actions → workflow_dispatch）

### 关键步骤

1. **Checkout** — 拉取代码
2. **Set up JDK 25** — 安装 Temurin JDK 25
3. **Accept Android SDK Licenses** — 接受 SDK 许可证
4. **Install Android SDK Platform & Build Tools** — 安装 API 37 和构建工具 37.0.0
5. **Install Gradle** — 下载 Gradle 9.3.1
6. **Prepare Signing Keystore** — 优先解码 Secrets 里的固定密钥，未配置则生成临时密钥（新 APK 无法覆盖升级）
7. **Run Unit Tests** — 执行 `gradle testDebugUnitTest`，失败不发版
8. **Build Release APK** — 执行 `gradle assembleRelease`
9. **Upload APK as Artifact** — 上传 APK 为 Actions Artifact

## 已知问题与修复

### 1. PNG 图标文件损坏

**症状**：`AAPT2 aapt2-8.5.0-11315950-linux Daemon: Unexpected error during compile 'ic_launcher.png'`

**原因**：项目中现有的 `mipmap-*` 目录下的 PNG 图标文件损坏或格式不兼容。

**修复**：在 CI 构建前，用 ImageMagick 重新生成所有密度的图标：

```bash
sudo apt-get update -y && sudo apt-get install -y imagemagick
for dpi in mdpi hdpi xhdpi xxhdpi xxxhdpi; do
  case $dpi in
    mdpi) size=48 ;;
    hdpi) size=72 ;;
    xhdpi) size=96 ;;
    xxhdpi) size=144 ;;
    xxxhdpi) size=192 ;;
  esac
  convert -size ${size}x${size} xc:"#FE2C55" -fill white -gravity center -pointsize $((size/2)) -annotate +0+0 "抖" app/src/main/res/mipmap-$dpi/ic_launcher.png
  cp app/src/main/res/mipmap-$dpi/ic_launcher.png app/src/main/res/mipmap-$dpi/ic_launcher_round.png
done
```

### 2. Kotlin 编译错误（API 34 兼容性）

**症状**：`compileReleaseKotlin` 任务失败，报错包括：
- `Function invocation 'supportZoom()' expected`
- `Unresolved reference 'setAppCacheEnabled'`
- `Unresolved reference 'SslError'`
- `Unresolved reference 'downloadListener'`
- `Unresolved reference 'DownloadManager'`
- `Unresolved reference 'requestProperty'`

**原因**：代码使用了已废弃或不存在的 API。

**修复**：

| 问题 | 旧代码 | 新代码 |
|------|--------|--------|
| supportZoom | `supportZoom = true` | `setSupportZoom(true)` |
| AppCache | `setAppCacheEnabled(true)` / `setAppCachePath(...)` | 删除（API 34 已移除） |
| SSL 错误 | 未处理自签名证书 | 实现 `onReceivedSslError`，目标主机弹框确认（`SslError` 类一直存在，并非 API 34 移除） |
| 下载监听 | `WebView.downloadListener = ...` | `WebView.setDownloadListener(...)` |
| 下载管理器 | 缺少 import | `import android.app.DownloadManager` |
| 请求属性 | `requestProperty(...)` | `setRequestProperty(...)` |
| 主机名校验 | `conn.hostnameVerifier = { _, _ -> true }` | `conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }` |

### 3. AndroidManifest.xml 命名空间警告

**症状**：`package="com.example.dysync" found in source AndroidManifest.xml... is no longer supported`

**说明**：这是 Gradle AGP 8.x 的警告，不影响构建。如需修复，在 `AndroidManifest.xml` 中移除 `package` 属性。

## 依赖

### build.gradle.kts (app 模块)

```kotlin
// 根 build.gradle.kts
plugins {
    id("com.android.application") version "9.1.1" apply false
}

// app/build.gradle.kts（AGP 9 内置 Kotlin，不再单独 apply kotlin-android）
plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.dysync"
    compileSdk = 37
    compileSdkMinor = 0
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.example.dysync"
        minSdk = 24
        targetSdk = 37
    }

    compileOptions {
        // 构建 JDK 25，字节码目标保持 17（Android 不支持 Java 25 字节码）
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
```

## 调试技巧

### 查看完整日志

```bash
# 在项目根目录执行
gradle assembleRelease --info 2>&1 | tee build.log
```

### 清理并重新构建

```bash
gradle clean
gradle assembleRelease
```

### Android 17 / HyperOS 安装问题

**症状**：APK 安装后无法打开（小米 15 / HyperOS / Android 17）。

**原因**：
1. `targetSdk = 35` 太低，Android 17 对低 targetSdk 应用的兼容性处理不同
2. `AndroidManifest.xml` 中 `package="..."` 属性已废弃（AGP 8+ 不再支持）
3. `network_security_config.xml` 中 `base-config` 的 `cleartextTrafficPermitted="false"` 会阻止 HTTP 流量

**修复**（commit `b422acf`）：
- `compileSdk` / `targetSdk` 34 → 35
- 删除 manifest 中的 `package` 属性
- `base-config` 的 `cleartextTrafficPermitted` 改为 `true`

### APK 安装后打不开

**症状**：APK 安装后点击图标无反应（小米 15 / HyperOS / Android 17）。

**原因**：`signingConfig = signingConfigs.getByName("debug")` 在 CI 环境下找不到 `debug.keystore`，生成的 APK **完全没有签名**（无 V1/V2/V3），导致系统拒绝启动。

**修复**（commit `01b3932`）：
- 新增 `signingConfigs.ciRelease`，通过环境变量配置密钥
- CI 在构建前用 `keytool` 生成签名密钥
- `gradle assembleRelease` 时传入 `CI_KEYSTORE_PATH` 等环境变量

### 检查 APK 内容

```bash
# 解压 APK
unzip app-release.apk -d apk_contents

# 查看图标
ls -la apk_contents/res/mipmap-*/
```