# DysyncApp — 抖小云 Android 客户端

原生竖屏播放器：调服务端 API 获取视频数据，像刷抖音一样上下滑播放同步到 NAS 的抖音视频。支持两种连接方式——连 **dysync-bridge 中间层**（推荐，Rust 服务跑在 NAS Docker 里，统一接口+本地索引）或**直连抖小云**（dysync.net，新旧版都兼容）。登录时自动探测识别模式。不再是 WebView 套壳；Web 界面保留为「管理页」，处理同步配置等低频功能（直连模式）。

## 功能特性

- **抖音式信息流** — 全屏竖屏播放，上下滑切换，自动连播，下一条预加载；播放模式可切换单曲循环/随机播放/顺序播放（右侧按钮，选择会记住）
- **分类页签** — 全部（随机刷）/ 喜欢 / 收藏 / 关注 / 合集 / 短剧，页签带各分类视频数；bridge 模式多一个「收藏夹」页签（自定义收藏夹，长按可选单个收藏夹）
- **博主** — 博主网格列表；点博主（列表/播放页头像/作者名）先弹他的视频列表（封面网格、分页加载），点某一条才播放，关掉弹层不打断当前视频；头像加载失败显示首字占位
- **搜索** — 按标题或博主关键词搜索
- **播放控制** — 单击暂停/播放、长按 2 倍速（按住期间显示提示，松手恢复选定倍速）、倍速切换（1.0/1.25/1.5/2.0）、静音、底部进度条拖动、时间显示；竖屏视频铺满裁切，横屏视频完整显示
- **视频详情** — 右侧详情按钮查看标题/博主/分类/发布时间/分辨率/时长/大小/视频ID，可复制标题与ID、下载、进博主页
- **下载** — 一键下载当前视频到系统 Download 文件夹
- **原生登录** — 服务器地址 + 账号密码登录，token 本地保存，过期自动回登录页。连 bridge 填 `http://<NAS>:10202` + 部署时设置的 `ADMIN_USER/ADMIN_PASS`；直连抖小云填 `:10101` + 抖小云账号。登录时探活 `/api/health` 自动识别模式并记住（设置页与调试日志可见当前模式）
- **代理穿透** — API、封面/头像、播放流与 WebView 共用同一 HTTP 代理配置，外网也能刷
- **Web 管理页** — 设置里进入，同步配置/账号管理等在网页操作（文件上传、HTML5 全屏、长按复制链接、下载带 Cookie、自签名证书确认）
- **2.7.2** — 播放卡屏/黑屏修复（本地待推，尚未真机验证）：首帧出来前封面盖住黑屏、缓冲与预载延后防抢带宽、切换解绑旧画面、出错自动重试一次
- **2.7.1** — 风格分类本地缓存+启动并行加载，bridge 分类查询走索引加速
- **2.7.0** — 风格分类（bridge）：页签下方横滑 chips（全部/舞蹈/美食/…带数量），点选按风格筛选信息流，与喜欢/收藏/关注等页签及搜索正交组合，返回可恢复；视频详情显示风格并可点进同风格流。直连模式或旧 bridge 无分类接口时自动隐藏
- **2.6.0** — App 端缩略图临时缓存：服务端封面加载失败/为空时，本地从播放地址抽一帧生成封面并缓存（filesDir/thumbs，LRU 上限 200MB/2000 张，只抽可见条目、并发 2、失败冷却）；设置 → 数据可看缓存大小并清空
- **2.5.0** — 返回逻辑优化（导航栈+状态快照）：进博主/搜索/收藏夹前保存当前信息流，返回逐层原地恢复列表、位置与播放进度，不重新刷；博主网格点选后返回回网格原位；详情进博主列表返回先回详情；非「全部」页签返回先回「全部」，「全部」双击返回才退出；开启系统预测性返回动画
- **2.4.0** — 播放模式真正生效：循环播完重播、顺序播完自动下一条（到末尾自动加载下一页）、随机播完/上滑随机跳一条，切换模式立即按新模式预加载；点博主改为先弹视频列表点选播放；头像失败首字兜底并绕开旧坏缓存
- **2.3.1** — 设置页「测试连接」先探活 `/api/health` 识别 dysync-bridge 并显示视频总数，不再把 bridge 根路径的 404 误报成直连
- **2.3.0** — 支持连接 dysync-bridge 中间层：登录自动识别模式，bridge 下信息流/搜索（全文）/博主/收藏夹走中间层接口，播放/封面/头像带 token 鉴权，详情补标签与收藏夹信息；未部署 bridge 时仍可直连抖小云（旧版兼容保留）
- **2.2.1** — 修复双播放器共享 LoadControl 导致切页签/预加载时播放报错卡住；登录防重复提交
- **调试日志** — 设置 → 调试日志：查看/复制/分享/清空运行日志（接口、播放、倍速、下载、崩溃均记录，密码与完整 token 自动脱敏），出问题直接复制发给开发者
- **Scheme 唤起** — `dysync://192.168.5.9:10101` 打开播放页；带路径的链接打开 Web 管理页对应页面

## 服务端 API

### dysync-bridge 中间层（推荐）

登录时先探活 `GET /api/health`（信封 `code=0` 且 `data.status="ok"` 并带 `totalVideos`），识别为 bridge 后走下表接口，模式按服务器地址记住；探活不通或非 bridge 则直连抖小云。响应信封 `{code, data}`，错误 `{code:<HTTP状态>, message}`（登录密码错误回 HTTP 401 + message，App 原样提示）。

| 接口 | 说明 |
|---|---|
| `GET /api/health` | 探活识别（免鉴权） |
| `POST /api/auth/login` | `{username,password}`（ADMIN_USER/ADMIN_PASS）→ `{token,expiresAt,userName}`，30 天 |
| `GET /api/feed?type=all\|favorite\|collect\|follow\|custom\|mix\|series&cateId=&authorId=&keyword=&order=random\|latest\|oldest&seed=&page=&pageSize=` | 信息流（条目带相对 `playUrl/coverUrl/avatarUrl`、cateId/cateName/tags、epoch 毫秒时间） |
| `GET /api/categories` | 风格分类列表 `{items:[{name,count}],total,categorized}`；feed 加 `category=` 参数筛选，条目带 `category` 字段 |
| `GET /api/summary` | 分类准确计数 + `customCollect` + 收藏夹/合集/短剧列表（也用于校验登录态，bridge 无 session 接口） |
| `GET /api/authors?keyword=&sort=count\|recent&page=&pageSize=` | 博主分页 |
| `GET /api/video/{id}` | 视频详情 |
| `GET /api/video/{id}/play` / `cover` / `avatar` | 媒体代理，需鉴权：App 用 `?token=` 拼地址（播放器/图片/系统下载共用） |

### 直连抖小云（dysync.net）

App 使用的接口（响应信封 `{code, data, message}`，`code=0` 成功）：

| 接口 | 说明 |
|---|---|
| `POST /api/auth/login` | 登录，返回 JWT token，后续请求带 `Authorization: Bearer <token>` |
| `GET /api/auth/session` | 校验会话 |
| `GET /api/video/feed?type=&authorId=&keyword=&order=latest\|publish\|random&seed=&pageIndex=&pageSize=` | 信息流分页（仅可播放 mp4） |
| `GET /api/video/feed/summary` | 各分类数量 |
| `GET /api/video/feed/authors` | 博主分页列表 |
| `GET /api/video/play/{id}` | 视频流（支持 Range，匿名） |
| `GET /api/video/cover/{id}` / `avatar/{id}` | 封面 / 头像（匿名） |

**旧版服务端兼容**：没有 feed 系列接口的旧版 dysync.net 也能用。App 探测到接口返回网页（SPA 回退）后自动降级：登录兼容根级 `token` 响应，数据改走 `POST /api/video/paged`（客户端过滤可播放 mp4、按作者名过滤、随机抓页洗牌），封面/头像用实体里的远程 URL，分类计数用 paged 总数，博主列表从视频聚合。降级状态按服务器地址记住。旧版下收藏页签只含默认收藏夹，搜索只按标题。

## 项目结构

```
app/src/main/java/com/example/dysync/
├── MainActivity.kt       # 竖屏播放页（ViewPager2 + Media3 ExoPlayer 双实例预加载）
├── FeedAdapter.kt        # 信息流条目（封面、作者、操作栏、进度条、手势）
├── LoginActivity.kt      # 原生登录
├── AuthorsActivity.kt    # 博主列表
├── AuthorVideosSheet.kt  # 博主视频列表弹层（点选播放）
├── AvatarImage.kt        # 头像加载与首字占位兜底
├── ApiClient.kt          # API 客户端 + JSON 解析（ApiParser 有单元测试）
├── WebActivity.kt        # WebView 管理页
├── SettingsActivity.kt   # 设置（服务器/代理/账号/管理入口/调试日志）
├── AppLogger.kt          # 调试日志（环形缓冲 + 文件轮转 + 脱敏）
├── DebugLogActivity.kt   # 日志查看页（复制/分享/清空）
├── ProxyUtils.kt         # 代理与地址配置
└── DysyncApplication.kt  # Application（Coil 图片与 API 共用 OkHttp/代理）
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
8. 上传 APK 为 GitHub Actions Artifact，并发布到 GitHub Release（标签 `v版本号-build编号`）

构建成功后，在仓库 Releases 页面下载最新 APK。

## 已知限制

- **系统下载不走代理**：DownloadManager 无法配置代理。开启代理在外网使用时，下载视频可能失败；局域网内直连正常。播放本身走代理，不受影响。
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