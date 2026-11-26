# GrabX / xgrab-native 交接与问题清单

> 这份文件只记录用户需求、可观察现象、复现路径和项目结构，**不预设根因，也不把任何已有改动当成已验证的修复**。
> Codex 接手时请自己运行、抓日志、复现、定位、修复，并以实际行为为准。

## 1. 项目位置

```text
项目根目录：
/home/cicerocole/Drug/xgrab

原生 Android 项目：
/home/cicerocole/Drug/xgrab/xgrab-native

包名：
com.cicerocole.xgrab

Debug 包名：
com.cicerocole.xgrab.native

当前应用名：
GrabX

默认共享数据目录：
/storage/emulated/0/Download/xgrab

默认数据库：
/storage/emulated/0/Download/xgrab/xgrab-local.db
```

## 2. 技术栈

- Kotlin
- Jetpack Compose Material3
- Media3 ExoPlayer
- Android SQLite
- SharedPreferences
- FileProvider
- ZipOutputStream
- Android 26+
- 当前版本：`2.0.0-native`
- Release 使用项目现有签名配置；不要改包名，否则会丢失已有安装数据。

## 3. 目录结构

```text
xgrab-native/
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/cicerocole/xgrab/nativeapp/
│       │   ├── MainActivity.kt          # Compose 页面、媒体库、播放、设置、筛选、图集
│       │   ├── NativeRepository.kt      # SQLite、媒体加载、扫描、图集分组、元数据
│       │   ├── GroupRules.kt            # 作品集分组规则存储与匹配
│       │   ├── PostRules.kt             # 原帖解析规则存储与匹配
│       │   ├── CaptureQueue.kt          # 下载任务队列、CaptureProcessor、X 下载流程
│       │   ├── XClient.kt               # X GraphQL 解析与媒体下载
│       │   ├── SyncConfig.kt            # 自动导入目录配置
│       │   ├── PlaybackPrefs.kt         # 播放筛选与最后播放位置
│       │   ├── BackupZip.kt             # 媒体备份 ZIP
│       │   ├── DatabaseBackup.kt        # 数据库导入/导出/合并
│       │   ├── SelectionZip.kt          # 媒体多选导出 ZIP
│       │   ├── CookieStore.kt / Diag.kt
│       │   └── ...
│       └── res/
├── gradle/
├── gradlew
├── gradlew.bat
├── PARITY.md
├── TEST_REPORT.md
└── CODEX_HANDOFF.md
```

## 4. 数据与配置

```text
Download/xgrab/xgrab-local.db        SQLite 主库
Download/xgrab/.media/               本地媒体
Download/xgrab/.auto_include/        自动导入媒体
Download/xgrab/group-rules.json      作品集分组规则
Download/xgrab/post-rules.json       原帖解析规则
Download/xgrab/sync-folders.json     自动导入目录
Download/xgrab/cookies.txt           X Cookie（首次可导入）
Download/xgrab/xgrab-selection-*.zip 多选导出
```

SQLite 表：

```text
local_media(id INTEGER PRIMARY KEY, path TEXT, payload TEXT)
auto_media(id INTEGER PRIMARY KEY, path TEXT, payload TEXT)
moves(id INTEGER PRIMARY KEY, payload TEXT)
app_state(key TEXT PRIMARY KEY, value TEXT)
```

payload 为 JSON，常见字段：

```text
id, origin, post_id, post_url, media_index, path, uri, filename,
ext, category, gender, style, text, author_name, gallery,
favorite, size, duration, created_at
```

注意：`auto_media` 实际没有 `post_id` 列，只有 `id/path/payload`。不要按未确认的列名写 SQL。

## 5. 构建

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export ANDROID_HOME=/home/cicerocole/Drug/xgrab/.android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.1.12297006
export ANDROID_NDK_ROOT=$ANDROID_NDK_HOME
export GRADLE_USER_HOME=/home/cicerocole/Drug/xgrab/.gradle
cd /home/cicerocole/Drug/xgrab/xgrab-native
./gradlew :app:assembleRelease
```

输出：

```text
xgrab-native/app/build/outputs/apk/release/app-release.apk
```

当前可安装包副本：

```text
/home/cicerocole/Drug/xgrab/GrabX-2.0.0-native.apk
```

## 6. 用户需求

### 6.1 原生重构与兼容

- 把 Expo/React Native 版 xgrab 重构为原生 Android Kotlin/Compose。
- 保持 `Download/xgrab` 数据目录和 `xgrab-local.db` 兼容。
- 尽量保留已有媒体、收藏、分类、任务和数据库内容。
- 不因升级清空数据。

### 6.2 图集 / 作品集

- 同一作品集的多页图片在媒体库只显示为一个条目。
- 播放时从第一张开始，左右滑动浏览全部页面。
- 底部信息栏显示**当前页**，滑动后文件名、页码、作者等信息同步更新。
- 需要支持多种命名方式：
  - `作者_帖子ID_多p后缀`，例如 `0328_128709550_p22.png`
  - `帖子id_多p_作者名称`，例如 `116499156_p0_master1200.jpg`
  - 纯 `_p0/_p1/...`
  - 文件夹即作品集
  - 正则捕获作品 ID
- 分组规则必须是**多条独立规则**，每条有：
  - 名称
  - 路径范围
  - 启用/停用
  - 模式：多页后缀 / 文件夹 / 正则捕获
  - 正则
- 设置里可以新增、编辑、删除、启停多条规则。
- 已知默认规则：Pixiv 多页、Pixiv `_pN_作者`、X 推文目录、EhViewer 画廊目录、Shaft 多页，以及可选的通用规则。
- 自动导入目录只负责“扫描哪个文件夹”，不应该在自动导入弹窗里配置作品集区分方式。

### 6.3 原帖解析 / 媒体分析

- 原帖解析规则要放在作品集分组规则后面。
- 作品集分组 + 原帖解析合并为一个设置大项：**媒体分析**。
- 原帖规则支持：
  - 路径范围
  - 正则
  - URL 模板，使用 `{post_id}`
  - 启用/停用
  - 多条规则
- 默认应覆盖 X、Pixiv、EhViewer 以及本地 Pixiv 媒体。

### 6.4 媒体库

- 筛选与播放页筛选同步。
- 筛选条件：
  - 类型：全部 / 图片 / 视频 / 音频 / 收藏
  - 性别：全部 / B / G
  - 风格：全部 / R / C
  - 排序：时间 / 大小 / 时长
  - 模式：默认 / 收藏 / 未分类 / 随机
- 筛选支持收起/展开：
  - 收起时只有一行，每一项是下拉列表。
  - 展开时是完整多行筛选。
- 排序选项单独成行，不能和性别/风格挤在一行导致截断。
- 排序规则：
  - 时间按获取/下载时间排序，不按媒体 ID。
  - 再次点击当前排序字段，切换正序/逆序。
  - 默认：时间从新到旧、大小从大到小、时长从长到短。
  - 当前字段显示 ↑ / ↓。
  - 用户示例：`时间↓` 表示从旧到新。
- 长按进入多选：
  - 分类
  - 删除
  - 分享
  - 导出 ZIP
- 媒体库和播放页的筛选、排序、方向共享同一状态，并持久化。

### 6.5 播放页

- 右侧操作栏不能太高。
- 右侧必须有分享功能，图标使用 `↗`，不要文字“分享”。
- 右侧操作栏不能遮挡视频进度条。
- 图集左右滑动时，左下角文件名/页码/作者实时更新。
- 视频/音频离开当前页后不能继续出声，不能出现上一页/下一页串音。

### 6.6 采集 / 下载

- 提交 X 链接后应有明确状态变化：
  - 已加入队列
  - 排队
  - 下载中
  - 已入库
  - 失败 + 原因
- 提交后不能出现“界面显示已加入，但任务列表没有变化、没有下载”的情况。
- 已入库任务再次提交时，用户期望能够重新下载/重新处理，而不是静默跳过。
- 提交下载不能闪退。
- 下载完成后媒体应出现在媒体库。
- X 链接可能带 `/video/1?a=...` 等后缀，需要正确解析帖子 ID。

### 6.7 设置与数据管理

- 设置页面不能因为同步统计文件数量而卡顿；文件统计应异步。
- 自动导入配置只添加目录。
- 数据库导出/导入合并。
- 媒体备份 ZIP 导入只增不覆盖。
- 存储模式切换/数据库迁移需要保留数据。
- 诊断日志导出可用。

### 6.8 应用名

- 应用显示名必须是 **GrabX**（不是 GrapX）。
- 包名保持 `com.cicerocole.xgrab`，以便覆盖安装。
- 启动器名称通过 `res/values/strings.xml` 的 `app_name` 控制。

## 7. 已反馈问题（按现象记录，不代表根因）

### 7.1 图集没有合并

- 用户文件名示例：
  - `0328_128709550_p22.png`
  - `116499156_p0_master1200.jpg`
- 现象：媒体库中这些页面仍然分别显示。
- 期望：同一作品只显示一个条目，播放页可翻页。
- 需要自己确认实际路径、文件名、数据库 payload、分组规则是否命中，不能只根据设置页文字判断。

### 7.2 提交下载没有反应 / 没有下载

- 采集页粘贴 X 链接，点击“提交下载”后没有可见下载。
- 用户截图里任务列表全是“已入库”。
- 可能需要检查：
  - 链接解析
  - 重复任务处理
  - Cookie
  - 队列状态
  - 下载器是否真正开始
- 不要预设“已入库任务被跳过”就是唯一原因；以复现日志为准。

### 7.3 提交下载后闪退

- 用户多次反馈提交下载后闪退，最近一次反馈仍未确认解决。
- 必须自己抓最新设备 logcat / crash buffer，不要假设旧版本堆栈仍适用。
- 关注提交点击、队列写入、后台下载线程、下载完成后的数据库/扫描/媒体刷新链路。
- 任何后台异常都不应该直接杀死应用；但也不要只加 `catch` 掩盖真实失败，必须保留可诊断错误。

### 7.4 播放视频/音频串音

- 播放视频时，偶尔会听到上一个或下一个媒体的声音。
- 期望：只有当前页媒体发声；离屏页必须暂停/释放。
- 需要验证纵向翻页、快速连续滑动、页面保留在 composition 中的情况。

### 7.5 右侧操作栏位置和分享

- 用户反馈右侧栏太高。
- 分享不能显示“分享”文字，必须是 `↗` 图标。
- 图标不能被底部信息栏裁掉。
- 视频页不能遮挡进度条。
- 需要同时在图片/视频/音频页面验证。

### 7.6 图集页码/文件名不更新

- 左右滑动图集后，底部仍然显示第一页文件名。
- 期望：当前页文件名、页码、作者同步。
- 注意页码指示器和底部信息栏都要更新。

### 7.7 时间排序

- 用户要求“时间”按获取/下载时间排序，而不是媒体 ID。
- 如果没有明确时间字段，需要决定可靠的回退来源，并在文档/代码中说明。
- 不要只按 `id DESC`。

### 7.8 排序方向

- 当前排序字段再次点击必须切换正/逆序。
- 默认方向和箭头语义按用户定义：
  - `时间 ↑` = 从新到旧
  - `时间 ↓` = 从旧到新
  - 大小、时长同理。
- 切换字段时恢复该字段默认方向。

### 7.9 筛选收起/展开

- 收起时只有一行，每一项是下拉列表。
- 展开时保留完整多行筛选。
- 窄屏不能截断选项。
- 筛选状态在媒体库和播放页共享。

### 7.10 设置卡顿

- 设置页曾因同步统计 5000+ 文件而卡顿。
- 文件统计必须异步，不能阻塞 Compose 主线程。
- 启动媒体列表也应先显示数据，再做文件校验。

## 8. 当前源码中已存在的相关改动

这些是代码事实，不代表已修复或根因：

- `MainActivity.kt`
  - 共享筛选状态在 `XgrabApp` 层。
  - 媒体库筛选支持收起/展开。
  - 播放页筛选使用 `PlayFilter`。
  - 图集 `GalleryImage` 支持滑动回调。
  - 右侧操作栏包含分享入口。
  - `VideoView` / `AudioPlayer` 接收 `active` 参数。
- `GroupRules.kt`
  - 多条作品集规则，JSON 存储。
  - 默认规则包含 `_pN`、`_pN_作者`、X 文件夹、EhViewer 文件夹等。
- `PostRules.kt`
  - 多条原帖解析规则。
  - 规则含 scope/pattern/template。
- `NativeRepository.kt`
  - 媒体加载、图集合并、自动扫描。
  - 增加了直接写入下载帖子的逻辑。
  - `created_at` 解析。
- `CaptureQueue.kt`
  - 下载队列与 `CaptureProcessor`。
  - 已有后台异常处理和直接入库逻辑。
- `PlaybackPrefs.kt`
  - 筛选持久化，包含排序方向字段。

请独立审查这些实现，尤其是：
- 规则是否真的命中实际路径/文件名。
- 数据库列名是否与实际 schema 一致。
- 下载完成后的刷新是否真的让 UI 看到新数据。
- 播放器是否在所有翻页路径上暂停/释放。
- 重复任务、异常路径、空值路径。

## 9. 验证清单

建议 Codex 按以下顺序实际验证：

1. 覆盖安装，确认启动器名为 GrabX，旧数据仍在。
2. 打开媒体库，确认 16k 级数据能快速显示。
3. 用 `0328_128709550_p22.png`、`116499156_p0_master1200.jpg` 测试图集合并。
4. 进入图集，左右滑动，确认底部文件名/页码更新。
5. 切换媒体库/播放页筛选，确认双向同步。
6. 收起/展开筛选，确认下拉和完整行都可用。
7. 切换排序，确认时间字段使用获取时间，重复点击切换箭头。
8. 视频页连续上下滑动，确认无串音。
9. 检查右侧 `↗` 分享按钮，图片/视频都不被遮挡。
10. 采集页提交新链接，观察任务从排队到下载/失败。
11. 重复提交已入库任务，确认行为符合产品预期。
12. 提交后抓 logcat，确认无 `FATAL EXCEPTION`。
13. 用真实 X Cookie 测试下载和入库；无 Cookie 时应给出明确提示。
14. 测试 ZIP 导出/导入、数据库导入合并、存储模式切换。

## 10. 版本控制

仓库：

```text
/home/cicerocole/Drug/xgrab/xgrab-native
分支：main
```

当前最近提交：

```text
b3085a4 fix: import downloads directly and pause offscreen players
3dc3b00 fix: harden capture scan and stop inactive media audio
858499a fix: avoid crash when post rules use unnamed capture groups
daaee26 chore: correct app name to GrabX
1600267 chore: rename app to GrapX
```

每次修改请：

```bash
git add -A
git commit -m "描述本次修改"
```

## 11. 不要误导自己

- 不要因为设置页显示某条规则就认为规则生效。
- 不要因为代码里写了 `catch` 就认为不会闪退。
- 不要因为任务列表显示“已入库”就认为文件真的存在。
- 不要只测试空数据库或 5 个测试文件，要用 16k 级真实数据和真实 X 链接。
- 不要假设用户手机与模拟器行为一致。
- 最新闪退必须以用户设备最新 logcat 为准；如果拿不到，先加可持久化的崩溃日志，再复现。

## 12. Codex 可用工具与设备

以下为当前机器实际可用工具，路径已核实。

### 12.1 构建工具

~~~text
项目自带 Gradle Wrapper：
/home/cicerocole/Drug/xgrab/xgrab-native/gradlew

java / javac：
/usr/bin/java
/usr/bin/javac

Android SDK：
/home/cicerocole/Drug/xgrab/.android-sdk

Build Tools：
.android-sdk/build-tools/36.1.0/
.android-sdk/build-tools/37.0.0/

aapt：
/home/cicerocole/Drug/xgrab/.android-sdk/build-tools/36.1.0/aapt

aapt2：
/home/cicerocole/Drug/xgrab/.android-sdk/build-tools/36.1.0/aapt2

apksigner：
/home/cicerocole/Drug/xgrab/.android-sdk/build-tools/36.1.0/apksigner

zipalign：
/home/cicerocole/Drug/xgrab/.android-sdk/build-tools/36.1.0/zipalign
~~~

没有全局 gradle，必须使用项目 ./gradlew。

### 12.2 设备与 UI 调试

~~~text
adb（SDK 版）：
/home/cicerocole/Drug/xgrab/.android-sdk/platform-tools/adb

emulator：
/home/cicerocole/Drug/xgrab/.android-sdk/emulator/emulator

sdkmanager：
/home/cicerocole/Drug/xgrab/.android-sdk/cmdline-tools/latest/bin/sdkmanager

avdmanager：
/home/cicerocole/Drug/xgrab/.android-sdk/cmdline-tools/latest/bin/avdmanager

apkanalyzer：
/home/cicerocole/Drug/xgrab/.android-sdk/cmdline-tools/latest/bin/apkanalyzer
~~~

当前连接设备：

~~~text
emulator-5554
~~~

检查命令：

~~~bash
/home/cicerocole/Drug/xgrab/.android-sdk/platform-tools/adb devices -l
~~~

可用 adb 能力：

- install -r -g
- logcat
- shell input tap/swipe/text/keyevent
- shell uiautomator dump
- shell screencap
- shell dumpsys
- shell am start/force-stop
- shell pm list packages
- shell run-as（仅 debug 包）
- 模拟器已 root，可访问 /data/data 和 /sdcard

用户真机曾使用序列号：

~~~text
10AE7S2U0M0017X
~~~

当前未连接，使用前先检查。

### 12.3 数据库工具

宿主机没有全局 sqlite3 命令，可用：

1. Python 内置 sqlite3：

~~~bash
python3 - <<'PY'
import sqlite3
print(sqlite3.sqlite_version)
PY
~~~

2. 模拟器内部：

~~~bash
adb -s emulator-5554 shell which sqlite3
# /system/bin/sqlite3
~~~

模拟器共享数据库：

~~~text
/sdcard/Download/xgrab/xgrab-local.db
~~~

模拟器已 adb root；如失效：

~~~bash
adb -s emulator-5554 root
~~~

### 12.4 常用脚本与语言

~~~text
python3         /usr/local/bin/python3
PIL             12.3.0
sqlite3 module  3.45.1
node            /home/cicerocole/.nvm/versions/node/v24.19.0/bin/node
npm             /home/cicerocole/.nvm/versions/node/v24.19.0/bin/npm
jq              /usr/bin/jq
git             /usr/bin/git
curl            /usr/bin/curl
wget            /usr/bin/wget
zip             /usr/bin/zip
unzip           /usr/bin/unzip
ffmpeg          /usr/bin/ffmpeg
ffprobe         /usr/bin/ffprobe
convert         /usr/bin/convert  (ImageMagick)
~~~

可用于构造测试图片/视频、修改 DB payload、检查媒体尺寸/时长、生成缩略图、解析 JSON、批量文件操作。

### 12.5 当前不可用或未安装

~~~text
全局 gradle      没有，使用 ./gradlew
全局 sqlite3     没有，使用 Python 或模拟器 sqlite3
jadx             未在 PATH
apktool          未在 PATH
frida            未在 PATH
scrcpy           未在 PATH
~~~

### 12.6 构建与安装示例

~~~bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export ANDROID_HOME=/home/cicerocole/Drug/xgrab/.android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.1.12297006
export ANDROID_NDK_ROOT=$ANDROID_NDK_HOME
export GRADLE_USER_HOME=/home/cicerocole/Drug/xgrab/.gradle
cd /home/cicerocole/Drug/xgrab/xgrab-native
./gradlew :app:assembleRelease

ADB=$ANDROID_HOME/platform-tools/adb
$ADB -s emulator-5554 install -r -g app/build/outputs/apk/release/app-release.apk
$ADB -s emulator-5554 shell am force-stop com.cicerocole.xgrab
$ADB -s emulator-5554 shell am start -n com.cicerocole.xgrab/com.cicerocole.xgrab.nativeapp.MainActivity
~~~

### 12.7 验证建议

- 检查应用名：

~~~bash
.android-sdk/build-tools/36.1.0/aapt dump badging app/build/outputs/apk/release/app-release.apk | grep application-label
~~~

- 检查包信息：apkanalyzer。
- 抓崩溃：

~~~bash
$ADB -s emulator-5554 logcat -c
# 操作
$ADB -s emulator-5554 logcat -d -v threadtime | grep -A40 -B5 'FATAL EXCEPTION'
~~~

- 定位按钮：uiautomator dump。
- UI 前后对比：screencap。


## 本轮接手结果

已完成下载队列、文件完整性、负数 rowid 成功判断、图集分组/保留元数据、播放生命周期和备份迁移修复。12 项隔离 Android 回归通过，正式包已生成并安装模拟器。详情与明确未覆盖项见 `TEST_REPORT.md` 顶部；历史真机数据不可当成本轮验证。当前仅 emulator-5554，用户手机未连接。


## 真机解析/自动导入后续

2026-11-14 已连接 V2403A 真机，核对真实文件名并修复 X/Pixiv/EhViewer 解析、`.media` 漏索引和已有库不自动扫描问题。正式包已安装，进入前台自动净增 441 项，媒体页显示 11,892；14 项隔离回归及真实全库副本复扫通过。原始非空元数据保持，82 条旧失效路径尚未自动更改。详见 `PHONE_MEDIA_AUDIT.md`，不要把此前“真机未连接”的阶段状态当作当前状态。


## 2026-11-25 播放与目录更新

新下载写入 `.media/X/<postId>`；播放沉浸全屏；分类/收藏写入所有图集成员并与扫描串行；播放筛选变化从第一项开始。15 项模拟器回归与实际界面重启/筛选/全屏验证通过，真机本轮未连接。最新结果、APK 校验见 `PLAYBACK_UPDATE_TEST.md`。

## 2026-11-25 SHA-256 唯一内容

用户明确要求相同 SHA-256 只保留一份文件/一条媒体记录。已实现全局内容索引、旧库去重、重复下载复用、提交后完整哈希复核再删除与待补全标记。默认扫描/下载/导入后执行；首次备份旧 DB，未连真机执行真实库清理。16 项模拟器回归通过。具体规则与测试见 MEDIA_DATABASE_DESIGN.md / CONTENT_DEDUP_TEST.md，取代此前“同内容多来源保留多条”的设计。

## 2026-11-25 独立底栏与参考项目

用户澄清“全屏”为媒体铺满 APP 底部导航上方；已恢复独立底栏并改成紧凑四入口，视频裁切填充/图片 Crop，作者与右侧操作浮层、底部渐变，单击暂停/双击收藏/细进度条代替 Media3 大面板。读了 zyronon/douyin 核心组件作布局参考，未复制源码素材。V2403A 真机安装测试通过，临时视频文件及记录已清理，16 项模拟器回归通过。详见 DOUYIN_LAYOUT_TEST.md。

## 2026-11-25 视频切换闪黑

增加相邻一页预准备（暂停），texture_view，稳定 page key，封面保留到当前首帧合成/开始播放，统一 PlaybackFocus 避免旧新同时发声。第一轮首帧回调方案仍有 5 黑帧已继续修复；最终模拟器 105 帧/真机 1078 帧连续上下 8 次切换黑帧检测为 0，16 项回归通过。真机正式版已装，临时测试文件及记录已清理。见 VIDEO_TRANSITION_TEST.md。

## 2026-11-25 所有页面统一底栏

按用户要求，将播放页紧凑文字导航应用到采集、媒体、播放、设置四页；统一 52dp 高、深色背景、当前页白色加粗和短下划线。四页模拟器逐页切换和选中状态验证通过，debug/release 构建及 lintDebug 通过；正式包已覆盖安装 V2403A 真机，UI 层级确认四入口显示及当前页状态。仅调整底栏样式，本轮未重跑媒体回归。详见 DOUYIN_LAYOUT_TEST.md 追加记录。

## 2026-11-25 媒体目录整合

按用户讨论落地 `.media/` 根目录 + 数据库分类。设置新增整合媒体入口，只归拢当前存储根下旧 X 与 .media 子目录；外部导入原位。迁移日志、快照、哈希校验、冲突改名、批量 DB 事务和重启恢复；固化图集键/页码。修复真实扫描在哈希合并前删除旧记录及新行抢占历史元数据的问题。18 项隔离回归、构建/lint/签名通过，已安装真机并启动；尚未点击批量整合真实库（约 14,312 条候选数据库路径）。详见 MEDIA_STORAGE_INTEGRATION.md。不是单一 SQL 媒体表重构，仍兼容现有 local_media/auto_media。

## 2026-11-25 来源规则澄清（最新）

用户撤销整合 UI：`.media` 仅内部下载；外部原地导入，来源应用/文件名正则/分组/链接模板可配置。已移除整合和任意外部复制迁移入口，增加 source_kind、metadata_origin，19 项隔离回归通过。外部扫描/去重/删除索引不删除原文件，ZIP 恢复分流。用户明确来源不明旧文件保留原位标待确认。真机已将 25 个匹配已完成采集任务和帖子目录/文件名的旧 X 文件迁入 .media，其他文件未搬；20,223 行/20,141 内容索引保持。首次真机分组键被改写 528 个，已恢复并修正不覆盖历史键。后续以 MEDIA_STORAGE_INTEGRATION.md 顶部为准；旧一键整合方案废弃。

## 2026-11-25 自动导入配置向导

用户批准样例驱动 + 字段模板 + 资源树方案。已新增 ImportWizard/ImportTemplates/ImportAnalysis，共享预览与实际扫描解析；SyncConfig 向后兼容保存分类型模板、目录模板、样例与来源。设置旧编辑换向导，新建入口统一；保留高级旧规则。支持字段光标插入/高亮、可选片段、类型开关、样例链接-ID校验、可折叠资源树与字段来源详情、刷新预览再保存。自定义页码参与排序。22 项最终隔离回归、构建/lint/签名通过；真机安装与入口确认，模拟器完整预览/保存流程通过；已有真机导入配置未修改。当前为本地解析，不联网抓正文。详见 IMPORT_WIZARD_TEST.md。

## 2026-11-26 播放/分类/删除/返回修复

按用户5项反馈：播放图/视频 Fit完整居中（网格仍Crop）；分类UI即时更新、父级Channel顺序IO保存、path索引和定向SQL；PlaybackSession冻结未分类队列直到筛选变化，来回页面不丢；整组删除使用完整成员，清理每页/索引/内部文件，外部每页排除并保留源；返回媒体库定位当前项，保留筛选及滚动，作者页覆盖不改变筛选/销毁播放器。24项最终回归、构建/lint/签名通过，自建四比例图片/横屏视频及返回/作者/连续GC界面验证通过，临时数据已清理。本轮真机没有连接，未安装手机；APK通过既有TG交付。详见 PLAYBACK_INTERACTION_FIXES.md。

## 2026-11-26 图集页码排序

修复 p1,p11,p2 文本排序：扩展页码识别、自然数字比较统一读取/扫描路径；旧 collection_order 不再压过可识别的文件页码，明确模板页码保留优先。25项回归、构建/lint/签名通过。真机未连接，未安装手机；修正版通过既有TG交付。见 GALLERY_ORDER_FIX.md。
