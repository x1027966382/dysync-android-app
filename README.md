# DysyncApp

面向 Android 的抖小云原生客户端，基于 Kotlin、Media3 ExoPlayer 与 ViewPager2 构建。以竖屏信息流播放同步到 NAS 的抖音视频为核心，登录时自动识别连接模式：推荐连接 **dysync-bridge** 中间层（Rust 服务，统一接口与本地索引），也可直连抖小云服务端（新旧版均兼容）。Web 界面保留为管理页，处理同步配置等低频功能。

当前版本：**2.7.18**（versionCode 32）。

## 功能

- **竖屏信息流**：全屏上下滑切换、自动连播、相邻条预加载（按滑动方向，设置可关）；循环/随机/顺序播放模式可切换并记住
- **分类与发现**：全部/喜欢/收藏/关注/合集/短剧页签（带计数），bridge 模式另有收藏夹页签与风格分类 chips；博主列表与博主视频网格；标题/博主搜索
- **播放控制**：单击暂停、长按 2 倍速、倍速切换、静音、进度拖动；首帧前封面盖住黑屏，播放出错自动重试一次，解码错误自动切软解兜底；音频焦点托管（来电/其他 App 播放自动暂停、恢复续播，耳机拔出暂停），屏幕只在播放/缓冲中常亮、暂停清除
- **画质**：源文件原画直出不转码；画面填充可调（智能/铺满裁切/完整显示，默认智能）；详情显示实际解码分辨率/码率/编码/解码器，日志同步记录
- **返回恢复**：导航栈保存信息流位置与播放进度，逐层返回原地恢复；进程被回收后冷启动恢复上次筛选、条目与进度（返回栈本身不持久化，见已知限制）
- **封面兜底**：服务端封面缺失时本地抽帧生成并缓存（LRU 上限，设置页可清）
- **下载与详情**：一键下载到系统 Download；详情可复制标题/ID、进博主页
- **登录与安全**：服务器地址 + 账号密码登录，模式自动探测；token 经 Android Keystore 加密存储，旧版明文自动迁移；深链切换服务器需确认，媒体 token 只带给同源地址；调试日志自动脱敏，可复制/分享
- **直连**：API、封面/头像、播放流与 WebView 全部直连服务器，不走任何代理（旧版代理设置升级后自动清除）；Android 17 连局域网地址时先申请系统「附近设备」局域网权限，未授予会被系统拦成连接超时
- **应用内更新**：设置里手动检查或每天静默检查一次 GitHub 最新正式版（API 限流/出口不通时走直连网页重定向、加速镜像多路兜底，静默检查失败下次启动重试）；有新版自动并行测速多个 GitHub 加速镜像与直连、选最快线路下载，失败自动换线，校验完整后拉起系统安装器覆盖升级

## 连接方式

| 模式 | 地址 | 说明 |
|---|---|---|
| dysync-bridge（推荐） | `http://<NAS>:10202` | 部署时设置的管理员账号；全文搜索、收藏夹、风格分类、真实头像 |
| 直连抖小云 | `http://<NAS>:10101` | 抖小云账号；旧版服务端自动降级兼容（收藏/搜索能力受限） |

## 项目结构

单模块 `:app`，网络与持久化手写（OkHttp + org.json），图片加载 Coil。主要文件：`MainActivity`（播放页组装）、`MainActivityPlayer`（双播放器控制）、`MainActivityFeed`（信息流加载/分类/搜索）、`MainActivityNav`（返回恢复）、`MainActivityDetail`（详情/博主弹层）、`FeedPlaybackState`（播放状态与预载策略）、`VideoQuality`（画面填充/画质诊断纯逻辑）、`FeedAdapter`（信息流）、`ApiClient`（API 门面，单例）+ 数据层按域拆分：`ApiTransport`（共享连接池/固定线程池/模式探测/媒体地址）、`AuthApi`（登录与会话）、`FeedApi`（信息流/分类/博主/详情）、`LegacyFeedApi`（旧版 paged 降级）、`ApiModels`/`SessionStore`/`ApiParser`/`MediaUrls`（模型/会话/解析/媒体地址纯逻辑）、`SecureToken`（token 加密）、`UpdateChecker`（应用内更新与加速线路测速）、`LoginActivity`、`AuthorsActivity`、`SettingsActivity`、`AppLogger`（脱敏日志）、`ServerAddressUtils`。

## 环境与构建

- JDK 25（CI 与本地构建用；Gradle 9.3.1 自 9.1 起支持在 JDK 25 上运行）、Android SDK 37、Gradle 9.3.1（仓库含 `gradlew`）。字节码目标保持 Java 17——JDK 是构建工具，与手机系统无关，Android 不支持 Java 25 字节码

```bash
./gradlew testDebugUnitTest   # 单元测试
./gradlew assembleRelease     # Release APK
# 输出：app/build/outputs/apk/release/app-release.apk
```

## CI 与签名

GitHub Actions 在推送 `main` 时自动构建（文档改动不触发）：先跑单元测试，再打包、校验固定签名指纹后发布到 GitHub Release（`v<版本>-build<序号>`）；签名 Secrets 缺失或指纹不一致直接失败，绝不发布异签名包。签名使用固定密钥（密码保护的 keystore 以 base64 存仓库文件、密码在 CI Secrets），新版本可覆盖升级。

## 已知限制

- 直连旧版服务端时收藏页签只含默认收藏夹、搜索只按标题，bridge 模式无此限制
- WebView 的 blob 下载不支持
- 返回栈不持久化：进程被系统杀掉后冷启动只恢复顶层筛选、条目与播放进度，之前的博主/搜索/收藏夹层级不再逐层返回
