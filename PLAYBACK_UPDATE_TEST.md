# 播放与下载目录更新验证（2026-11-25）

- 新下载目录改为当前存储模式下的 `.media/X/<postId>/`，采集页提示同步更新。既有 `.auto_include` 文件保持原路径可读，本轮不批量搬移旧媒体。
- 播放隐藏系统状态/导航栏与应用底部导航；播放器不预留标题、底部空白，返回与筛选作为浮层。媒体保持原比例，比例不同的媒体可能留黑边。
- 分类与收藏写入所有图集成员记录，使用事务，和自动扫描共用锁；UI 更新共享媒体状态，失败提示并记录日志。
- 修改播放筛选/排序重新创建分页状态，从新列表第 0 项起播；不再恢复旧列表的最后播放 ID。

## 本轮验证

真机当前未连接，本轮使用 Android 36 x86_64 模拟器（1080×2400）。

- assembleDebug / assembleDebugAndroidTest / assembleRelease / lintDebug 成功；仍有项目原有 lint 警告。
- 15 项 Android Instrumentation 回归通过；新增图集成员原分类不同，整体更改后扫描、重新构建 Repository，所有成员分类一致，取消收藏也不会被另一页旧值恢复。
- 新下载目录函数断言位于 `.media/X/<postId>`。本轮未重新使用真实 X Cookie 做网络下载。
- 实际界面点击 B->G、C->R，检查 SQLite 已写入；force-stop 后冷启动仍显示 G/R。
- TEST 1 页面切 B 筛选后显示新列表第一项 TEST 1；翻页后清除 B 筛选显示全部列表首项 TEST 0。
- 视频 UI 层级确认 SurfaceView 与播放器边界均为 `[0,0][1080,2400]`，截图确认无系统栏和底部导航；画面上的返回、筛选、分类等浮层可见。
- 最终 crash buffer 为空。

安装包：`/home/cicerocole/Drug/xgrab/GrabX-2.0.0-native.apk`
SHA-256：`108466c3708315a75fd91ee80ed117e1257c3593864d1ce49137837b5db92885`

## 2026-11-25 根目录下载与播放后铺满修正

- 新下载直接写入 `.media/` 根目录，取消 X/帖子 ID 子目录。
- 之前只确认播放器容器覆盖屏幕，未覆盖横屏视频按原比例缩小的情形；现设为 RESIZE_MODE_ZOOM，等比放大并居中裁切，播放后也铺满。
- 模拟器 Android 36、1080×2400：640×360 动态测试视频播放后两次截图画面不同，确认解码播放持续；顶部、中部、底部采样行均覆盖有效视频像素，没有比例适配黑边。SurfaceView 范围为整个屏幕。
- 15 项 Android Instrumentation 回归通过；根目录断言更新；assembleDebug/assembleDebugAndroidTest/assembleRelease/lintDebug 成功，APK 签名验证成功，crash buffer 为空。
- 本轮无真机连接，无真实 X 网络下载验证。
- 旧文件手动移动会留下旧路径索引；当前扫描能发现新路径，但不会自动转移旧记录的收藏/分类。应用“迁移本地媒体”会复制外部索引文件并更新路径，原文件仍保留，应先核对再自行清理；本轮未自动移动用户文件。

最新 APK SHA-256：`72458537ece1e64f3c9f08cdd59f886ae45021bc0f3266e698e91c05c022b12d`
