# DysyncApp — 抖小云 Android 客户端

一个基于 WebView 的 Android 应用，用于在手机上访问局域网内的抖小云（NAS）服务。支持代理穿透，可在外部网络环境下使用。

## 功能特性

- **WebView 内嵌浏览** — 在应用内直接加载抖小云 Web 界面，支持文件上传（网页里的文件选择）、HTML5 视频全屏、标题同步
- **代理穿透** — 通过 WebView 官方 ProxyController 走 HTTP 代理访问局域网服务，POST/Cookie/流媒体/WebSocket 全部走代理
- **下拉刷新** — 内置 SwipeRefresh 下拉刷新（页面内部滚动时不误触）
- **长按链接菜单** — 长按链接/图片可复制链接、在浏览器打开、分享
- **下载管理** — 网页中的下载请求调用系统 DownloadManager，并带上登录 Cookie（系统下载不走代理，见已知限制）
- **Scheme 唤起** — `dysync://192.168.5.9:10101/path` 唤起并打开对应地址（`dysyncs://` 对应 https）
- **设置页** — 配置代理开关、代理地址、目标 URL，带输入校验、连接测试、清除登录状态
- **自签名证书** — 目标服务 HTTPS 证书不受信任时弹框让用户决定是否继续

## 项目结构

```
dysync-android-app/
├── app/
│   ├── src/main/
│   │   ├── java/com/example/dysync/
│   │   │   ├── MainActivity.kt          # 主界面、WebView 配置、下载处理
│   │   │   ├── ProxyUtils.kt           # 代理配置、SSL 信任、Cookie 同步
│   │   │   ├── SettingsActivity.kt     # 设置页（代理配置）
│   │   │   └── DysyncApplication.kt   # Application 类
│   │   ├── res/
│   │   │   ├── mipmap-*/              # 应用图标（各分辨率）
│   │   │   ├── xml/
│   │   │   │   ├── backup_rules.xml    # 备份规则
│   │   │   │   ├── data_extraction_rules.xml  # 数据提取规则
│   │   │   │   └── network_security_config.xml
│   │   │   └── menu/main_menu.xml      # 顶部菜单（刷新/主页/浏览器/设置）
│   │   └── build.gradle.kts
├── docs/BUILD.md                       # 构建指南与已知问题
├── .github/workflows/build-apk.yml     # GitHub Actions 自动构建
├── build.gradle.kts
└── settings.gradle.kts
```

## 环境要求

- **JDK 21**
- **Android SDK**（API 级别 35）
- **Gradle 8.7**

## 本地构建

```bash
# 清理（仓库暂无 gradlew，用本机 Gradle 8.7）
gradle clean

# 构建 Release APK
gradle assembleRelease

# 输出路径
app/build/outputs/apk/release/app-release.apk
```

## CI/CD

项目已配置 GitHub Actions 工作流（`.github/workflows/build-apk.yml`），每次推送到 `main` 分支或手动触发 `workflow_dispatch` 时自动：

1. 签出代码
2. 安装 JDK 21
3. 接受 Android SDK 许可证
4. 安装 SDK 平台和构建工具
5. 安装 Gradle 8.7
6. 准备签名密钥（优先用 Secrets 里的固定密钥，见下）
7. 执行 `gradle assembleRelease`
8. 上传 APK 为 GitHub Actions Artifact

构建成功后，在 Actions 页面的 Artifacts 区域下载 `DysyncApp-APK`。

## 已知限制

- **系统下载不走代理**：DownloadManager 无法配置代理。开启代理在外网使用时，网页内下载可能失败；局域网内直连下载正常。
- **blob:/data: 下载不支持**：网页用 JS 生成的下载无法交给系统下载器，会有提示。
- **CI 签名**：仓库 Secrets 未配置 `CI_KEYSTORE_BASE64` / `CI_KEYSTORE_PASSWORD` / `CI_KEY_PASSWORD` 时，CI 每次生成临时密钥签名，新 APK 无法覆盖升级旧版（签名不同），需先卸载。配置固定密钥后即可覆盖升级。
- **本地构建需自备 Gradle**：仓库暂未包含 gradlew 脚本（只有 wrapper 配置），本地请用 Gradle 8.7 直接执行 `gradle assembleRelease`，或先运行 `gradle wrapper` 生成脚本。

## 历史问题记录（已修复）

- PNG 图标曾为 1×1 占位图，本地构建图标空白；现已生成各密度真实图标并加自适应图标，CI 不再临时生成。
- 代理曾用 `shouldInterceptRequest` 手动转发请求（无 POST body/Cookie、请求发两遍、响应全量进内存），导致登录/上传/视频失效；现改用 ProxyController。
- 长按复制链接、Scheme 唤起、设置改目标地址曾因代码问题实际不生效，现已修复（见 git 历史）。

## 配置说明

### 代理设置
在设置页中可配置：
- **代理开关** — 是否启用 HTTP 代理
- **代理地址** — 代理服务器 IP/域名
- **代理端口** — 代理服务器端口
- **目标 URL** — 抖小云 NAS 的地址（默认 `http://192.168.5.9:10101`）

### Scheme 唤起
应用注册了 `dysync://` Scheme，可通过以下方式唤起：
```bash
# 打开 http://192.168.5.9:10101/path
adb shell am start -W -a android.intent.action.VIEW -d "dysync://192.168.5.9:10101/path" com.example.dysync
```

## 许可证

MIT License