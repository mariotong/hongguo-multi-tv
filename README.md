# 红果聚合 TV（Hongguo Multi-TV）

<p align="center">
  <img src="docs/hongguo-icon.png" width="52" alt="Hongguo" />
  &nbsp;&nbsp;
  <img src="docs/douyin-icon.png" width="52" alt="Douyin" />
  &nbsp;&nbsp;
  <img src="docs/bilibili-icon.png" width="52" alt="Bilibili" />
  &nbsp;&nbsp;
  <img src="docs/youtube-icon.png" width="52" alt="YouTube" />
  &nbsp;&nbsp;
  <img src="docs/tiktok-icon.png" width="52" alt="TikTok" />
  &nbsp;&nbsp;
  <img src="docs/renren-icon.png" width="52" alt="Renren" />
  &nbsp;&nbsp;
  <img src="docs/tvbox-icon.png" width="52" alt="MyTV" />
</p>

<p align="center">
  <b>专为大屏电视与遥控器打造的七合一聚合视频 Android TV 客户端</b><br/>
  红果短剧 · 抖音 · 哔哩哔哩 · YouTube · TikTok · 人人视频 · MyTV（TVBox 点播 / 直播 / 网盘）
</p>

<p align="center">
  <a href="README.en.md">English</a> ·
  <a href="https://github.com/mariotong/hongguo-multi-tv-openapi">配套七平台聚合 OpenAPI 服务端 →</a> ·
  <a href="LICENSE">Apache-2.0 License</a>
</p>

---

## 项目简介

**Hongguo Multi-TV（红果聚合 TV）** 是一款基于 **Kotlin + Jetpack Compose for TV + AndroidX Media3 (ExoPlayer)** 构建的大屏原生客户端（最低支持 Android 6.0 / `minSdk 23`）。

通过对接配套的统一后端服务 **[hongguo-multi-tv-openapi](https://github.com/mariotong/hongguo-multi-tv-openapi)**，电视端**无需打包庞大本地动态库（免 NDK / 免 `.so`）**，只需配置一个 OpenAPI 地址与 Bearer Key，即可在一款应用内流畅观看 **7 大主流长短视频与直播平台**，共享服务端统一登录态，并针对红果短剧与大屏 5 键遥控器做了深度体验与性能优化。

---

## 系统架构

```mermaid
flowchart LR
    subgraph TV["Android TV / 平板客户端 (hongguo-multi-tv)"]
        UI["Compose TV 大屏界面\n5键遥控状态机 & 触屏自适应"]
        Player["Media3 ExoPlayer\n双路预解析 + 片头流预缓存"]
        Store["OpenApiPrefs & CoreClient\n同源鉴权 / 跨源剥离 Token"]
    end

    subgraph Server["统一聚合网关 (hongguo-multi-tv-openapi)"]
        API["REST /v1/* + /api/v1/*\nWebSocket 实时事件与弹幕"]
        Auth["服务端持久化登录态\n扫码 / OAuth / Cookie 共享"]
        Proxy["同源流式媒体代理\nHTTP 206 Range / HLS / DASH"]
    end

    subgraph Upstreams["七大内容源"]
        HG["红果短剧 / 漫剧"]
        DY["抖音短视频 / 直播"]
        BL["哔哩哔哩 / 番剧 / 直播"]
        YT["YouTube (JSDOM签名+OAuth)"]
        TK["TikTok (双语字幕)"]
        RR["人人视频"]
        TB["MyTV (TVBox / 直播 / 网盘)"]
    end

    UI --> Player --> Store
    Store <==>|"HTTPS + Bearer Key"| API
    Player <==>|"HTTP Range / HLS"| Proxy
    API --> Auth
    API & Proxy --> HG & DY & BL & YT & TK & RR & TB
```

---

## 全模块界面预览

### 1. 一键切换平台与红果短剧主页

| 八个平台模式切换（含海外短剧，各自记住浏览位置和登录状态） | 红果短剧主页（支持「列表 / Feed」双模式切换与全频道导航） |
| :---: | :---: |
| ![模式切换](docs/screenshots/01-mode-picker.png) | ![红果短剧首页](docs/screenshots/02-hongguo-recommend.png) |

### 2. 海外短剧（17 个平台，中英双语）

| 「全部」：每个平台的完整片单，可以一直往下翻，标题中英双语 | 「Gay」：跨平台 BL 片单，同一部剧只显示一份 |
| :---: | :---: |
| ![海外短剧全部](docs/screenshots/11-overseas-all.png) | ![海外短剧 Gay](docs/screenshots/12-overseas-gay.png) |

| 「历史观看」：服务端记录，不用登录，角标显示看到第几集 | 剧集详情：标签、简介中英对照，分集选择 |
| :---: | :---: |
| ![历史观看](docs/screenshots/13-overseas-history.png) | ![海外短剧详情](docs/screenshots/14-overseas-detail.png) |

| 双语字幕：英文在上、字号较大，中文在下；没有软字幕时由服务端识别语音生成，每条一句 |
| :---: |
| <img src="docs/screenshots/15-overseas-player.png" width="72%" alt="海外短剧双语字幕" /> |

### 3. 沉浸式短剧播放器与 5 键遥控器全功能抽屉

| 1080P 沉浸式播放（实时弹幕、单集点赞/收藏量、底部进度条） | 免菜单键侧边抽屉（暂停/收藏/清屏 + 选集/评论/信息/设置） |
| :---: | :---: |
| ![短剧播放器](docs/screenshots/04-short-player.png) | ![播放侧边面板](docs/screenshots/05-player-drawer.png) |

### 4. 跨平台多模块首页与全局能力

| 继续观看（七端历史同步与秒级断点续播） | YouTube 首页（服务端自动签名 + OAuth 高清播放） |
| :---: | :---: |
| ![继续观看](docs/screenshots/06-continue-watching.png) | ![YouTube 首页](docs/screenshots/07-youtube-home.png) |

| 哔哩哔哩首页（分区推荐、热门、番剧、直播、弹幕三连） | 抖音首页（推荐瀑布流、精选与直播间） |
| :---: | :---: |
| ![哔哩哔哩首页](docs/screenshots/08-bilibili-home.png) | ![抖音首页](docs/screenshots/09-douyin-feed.png) |

| 全局 T9 九宫格首字母搜索 + 手机扫码远程输入 |
| :---: |
| <img src="docs/screenshots/10-search-t9.png" width="72%" alt="全局搜索与扫码输入" /> |

---

## 核心功能亮点

### 1. 七大平台深度聚合
- **红果短剧（`MyHongguo`）**：支持**登录推荐**、**匿名推荐**、**短剧**、**漫剧**、**热播榜单**、**云端账号收藏（含双向写回）**、**账号点赞（直达点赞分集）**、**观看历史**；每个频道右上角支持一键切换 **海报列表模式** 与 **全屏沉浸 Feed 连刷模式**。
- **抖音（`MyDouyin`）**：个性化推荐流、精选横屏、热门与实时直播间（支持直播弹幕 WebSocket）。
- **哔哩哔哩（`MyBili`）**：首页推荐、全部分区、热门、番剧影视、直播，支持 1080P/4K 画质切换、高帧率 Canvas 弹幕与点赞/投币/一键三连。
- **YouTube（`MyYouTube`）**：首页推荐、订阅、音乐、新闻、课程，配合服务端 JSDOM 签名器与 Google TV OAuth 稳定高清播放，支持多语言/双语字幕。
- **TikTok（`MyTikTok`）**：For You 推荐流、双语文案对照与点击句子跳转时间轴。
- **人人视频（`MyRenren`）**：剧集分类筛选、多集连播与字幕切换。
- **影视 MyTV（`MyTV`）**：兼容 TVBox 订阅源、多线路自动切换、电视频道分组直播（`CH+/CH-` 换台）以及 **WebDAV / OpenList 网盘直连播放**。
- **海外短剧**：通过红果 OpenAPI 的海外短剧网关（APIShort）接入 17 个海外短剧平台，包括 PineDrama、DramaBox、ReelShort、NetShort、DramaWave、GoodShort、StardustTV、ShortWave、JoyReels、FlickReels 等，片名、简介和字幕都提供中英双语，详见下方「海外短剧」。

### 海外短剧

| 标签页 | 内容 |
|---|---|
| **全部** | 每个平台的最大入口，把该平台所有片单和分类串起来，可以一直往下翻 |
| **Gay** | 跨平台 BL 片单，约 2,600 部，按 dramadex 热度排序；同一部剧在多个平台都有时只显示一份 |
| **历史观看** | 看过的剧都记在服务端，按最近观看排序，卡片显示「看到 N/总 集」；不用登录 |
| 推荐 / 热播 / 猜你喜欢 / 新剧 / 配音 / 漫剧 / 分类 | 各平台原生片单 |

- **搜索**：中文关键词会先翻成英文，再同时搜索全部平台。PineDrama 的官方搜索用不了，改为查服务端的本地片名索引。
- **双语字幕**：英文在上，字号较大；中文在下。关闭双语时只显示中文。没有软字幕的集，由服务端用 Groq Whisper 识别语音后再翻译；每条字幕只放一句，时间按逐词对齐。
- **付费集**：只要上游返回了视频地址就能播放。
- 标签页和平台都由服务端的 `/v1/short-drama/catalog` 下发，服务端新增频道后客户端不用更新。

### 2. 毫秒级切集与秒播性能引擎
- **双路提前预取 + 片头媒体流预热**：播放红果短剧或推荐 Feed 时，播放器自动提前解析**当前剧下一集**与**列表下一部剧**，并在内存预缓存片源开头约 5 秒数据，实测按 `↓` 切剧/连播首帧耗时低至 **85–110 ms**。
- **电视盒子低内存友好**：ExoPlayer `DefaultLoadControl` 针对电视盒子调优（`800ms` 起播缓冲、`12MB` 有界内存池），`Activity.onStop` 立即释放硬件 `MediaCodec` 解码器，`onStart` 无感原位重建。
- **老电视封面兼容**：配合服务端自动将 `.heic` 竖版海报转为标准 JPEG，解决部分物理电视硬解不支持 HEIC 导致封面空白的问题。

### 3. 精准断点续播与观影舒适度
- **集数 + 秒数双重续播**：播放期间每 **5 秒** 以及暂停、切集、退出时即时上报观看进度；再次打开未看完剧集自动定位到上次集数与秒数（弹出 `已从第 X 集 MM:SS 续播`），上一集已播完则自动从下一集 `00:00` 接续。
- **分集评论与剧集信息页**：播放内随时查看**当前集真实评论**（支持长评展开与游标翻页）及**单集互动详情**（本集点赞数、全剧收藏数、完整简介），并支持一键打开完整剧集详情页，按 `返回` 直接回到原播放秒数。
- **丰富播放控制**：支持 `0.75× ~ 2×` 倍速（长按右键临时 `2×` 倍速）、多清晰度切换、弹幕开关/密度/显示区域调节、**画面比例切换**（完整画面 / 等比铺满 / 拉伸铺满）、**定时停止**（本集播完 / 3 集 / 5 集 / 30 分钟 / 60 分钟）以及网络波动 **3 次指数退避自动重试**。

### 4. 极简 5 键遥控器 + 触屏自适应 + 手机扫码助手
- **零菜单键依赖**：针对仅有「上下左右 + OK + 返回」的极简电视遥控器设计确定性焦点状态机（`RemoteMachine`），无需物理 `MENU` 键即可呼出全部选集、评论、详情、画质、倍速与定时设置。
- **UI 模式自适应**：默认根据设备自动切换 **TV 遥控大屏布局** 与 **平板/手机触屏手势布局**（上下滑动切集、双击暂停、长按 2 倍速、拖动进度条），也可在设置中强制指定。
- **手机扫码助手**：左侧栏底部一键弹出局域网/服务端遥控二维码，手机扫码即可远程输入搜索词、推送视频链接、配置代理或粘贴 TVBox 订阅源。

---

## 遥控器按键指南

| 场景 | 按键 | 功能说明 |
| :--- | :--- | :--- |
| **竖屏短剧 / Feed** | `↑` / `↓` | 切换上一集 / 下一集（Feed 模式下切换上一部 / 下一部剧） |
| | `OK`（确认键） | 打开右侧多功能面板（暂停/继续、收藏、清屏、选集、本集评论、剧集信息、播放设置） |
| | `←` / `→` | 快退 / 快进；**长按 `→`** 开启临时 `2×` 倍速播放 |
| | `返回` | 关闭当前抽屉面板；无面板时退出播放器回到浏览页 |
| **长视频 / 直播** | `←` / `→` | 快退 / 快进预览（长按加速跳转） |
| | `OK` | 暂停 / 继续播放（直播模式下呼出频道列表） |
| | `↓` | 打开底部控制抽屉（选集、评论、信息、线路、画质、倍速、字幕、弹幕、画面、定时） |
| | `CH+` / `CH-` | 直播换台 / 多集长视频切换上下集 |
| **全局浏览** | `←`（在内容首列） | 焦点回到左侧导航栏 |
| | `返回`（在内容区） | 先回左侧导航栏，连按两次退出应用 |

---

## 快速开始

### 环境要求
- **JDK 17+**
- **Android SDK**（`compileSdk 37`、`minSdk 23`、`targetSdk 35`）
- 已部署的配套服务端：**[hongguo-multi-tv-openapi](https://github.com/mariotong/hongguo-multi-tv-openapi)**

### 1. 克隆与构建 APK

```bash
git clone https://github.com/mariotong/hongguo-multi-tv.git
cd hongguo-multi-tv

# 运行全部单元测试并构建 Debug APK（同时产物 arm64-v8a / armeabi-v7a / universal 三个包）
./scripts/build-tv.sh debug
```

构建产物位于 `app/build/outputs/apk/debug/`：
- `app-universal-debug.apk`：通用安装包（兼容所有 32/64 位电视与模拟器）
- `app-arm64-v8a-debug.apk`：64 位主流智能电视 / 盒子推荐安装
- `app-armeabi-v7a-debug.apk`：32 位老款电视 / 盒子推荐安装

### 2. 配置 OpenAPI 服务地址与密钥

支持以下两种配置方式（任选其一，**切勿将真实密钥提交到代码库**）：

- **方式一：安装后在电视端界面配置（推荐）**
  1. 安装并打开 `红果聚合 TV`；
  2. 进入左侧栏底部 **设置 → OpenAPI 服务与 Key 配置**（也可以用手机扫码助手直接推送）；
  3. 填入你的 `hongguo-multi-tv-openapi` 地址（如 `https://your-domain.example.com/multi`）与 `Bearer API Key`，点击「保存并重连」即可生效。

- **方式二：编译时通过环境变量注入**
  ```bash
  MULTI_TV_OPENAPI_URL="https://your-domain.example.com/multi" \
  MULTI_TV_API_KEY="your_bearer_key" \
  HONGGUO_API_BASE="https://your-domain.example.com" \
  ./scripts/build-tv.sh debug
  ```

---

## 目录结构

```text
hongguo-multi-tv/
├── app/
│   ├── build.gradle.kts                 # Android 构建配置（支持环境变量或本机私有文件注入）
│   └── src/
│       ├── main/java/dev/margbug/mydouyin/tv/
│       │   ├── MainActivity.kt          # Activity 入口、按键分发与解码器前后台生命周期
│       │   ├── core/                    # OpenAPI 客户端、数据模型、同源安全拦截器与本地偏好
│       │   ├── image/                   # Coil 海报加载器与服务端图片代理适配
│       │   ├── player/                  # ExoPlayer 控制器、预加载策略、弹幕引擎、字幕解析与播放界面
│       │   ├── remote/                  # 确定性 5 键遥控器状态机（RemoteMachine）
│       │   └── ui/                      # 全局状态（AppViewModel）、模式切换、网格/Feed、详情、搜索与设置
│       └── test/                        # JVM 单元测试（遥控状态机、触屏寻址、预加载与恢复策略等）
├── docs/
│   ├── screenshots/                     # 各模块实机高清截图
│   └── tv-core-contract.md              # 客户端与统一 OpenAPI 服务端通信契约文档
├── scripts/
│   └── build-tv.sh                      # 一键单测与多架构 APK 打包脚本
├── .env.example                         # 环境变量配置示例
└── LICENSE                              # Apache License 2.0
```

---

## 致谢与开源协议

- 本项目基于 [MyDouyin](https://github.com/margbug01/MyDouyin) 的 Android TV 端架构衍生改造，移除了客户端对本地平台抓取逻辑的依赖，全面对接自托管 **[hongguo-multi-tv-openapi](https://github.com/mariotong/hongguo-multi-tv-openapi)** 统一接口，并深度重做了红果短剧推荐流、双路预缓存秒切、精准断点续播、5 键遥控器抽屉、分集评论与剧集信息体验。
- 本仓库基于 **[Apache License 2.0](LICENSE)** 开源发布。仅供个人学习与技术交流使用，请勿用于任何商业或违规用途。
