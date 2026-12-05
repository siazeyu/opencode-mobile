# 更新日志

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [0.1.3] - 2026-12-06

### 新增

- 悬浮菜单新增「终端」：原生调试面板可在 proot 运行环境内直接执行命令，不依赖
  Web UI / OpenChamber 服务启动；rootfs 未就绪时自动使用 Android 终端，方便查看
  启动日志。支持保留 `cd`、停止当前命令与手动切换模式。
- 悬浮菜单新增「检查更新」：每 24 小时在页面加载后自动检查 GitHub Release，也可
  手动检查；发现新版本时显示非强制更新卡片。下载使用 `DownloadManager`，支持通知栏
  进度、后台下载和断线/断网自动重连，重新打开面板可恢复进度；移动网络先确认。
- 更新安装前校验 SHA-256、APK 签名与 `versionCode`，未授权「安装未知应用」时会
  跳转系统设置并在返回后继续。

### 变更

- 系统监控移除 CPU 采样与曲线，只保留内存、存储、电池、网络、运行时状态和运行时长。
- 运行时改为标准 npm 全局布局：包放在 `/opt/opencode/lib/node_modules`，可执行文件
  在 `/opt/opencode/bin`，npm 全局 prefix 指向 `/opt/opencode`。OpenChamber 网页里的
  OpenChamber / OpenCode 更新现在会写回正在运行的副本。

### 修复

- 修复运行时内 OpenChamber 与 OpenCode 更新失败：`opencode upgrade` 此前从
  `/opt/opencode/node_modules` 启动，无法识别 npm 安装方式；`npm install -g` 又会
  装到 `/opt/node`，更新不到正在运行的副本。现在两者都落在 `/opt/opencode`。
- `@opencode/cli/bin/opencode.exe` 必须是真实文件；proot 的 `--link2symlink` 会把
  postinstall 的硬链接变成符号链接。构建时把平台包里的二进制移到
  `bin/opencode.exe`，平台包里的名字改为指向它的相对符号链接；`/opt/opencode/bin/npm`
  在运行时安装 OpenCode 时也跳过 postinstall 并做同样的重命名，后续
  `opencode upgrade` 才能继续识别 npm 安装方式。
- OpenChamber 以 `--foreground` 启动时会拒绝网页自更新（要求 systemd/launchd）。
  入口脚本现在提供 `systemd-run`/`systemctl` 垫片并监督服务重启，更新期间 proot
  根进程保持存活。

## [0.1.2] - 2026-12-02

### 新增

- 悬浮菜单新增「系统监控」面板：每秒刷新 CPU（`/proc/stat`）、内存、存储、电池
  （电量/充电/温度）、网络、运行时阶段与进程运行时长，全部本地采集、无需额外权限。
- 重做启动遮罩：渐变背景、应用图标、状态文字、主题色进度环和重试按钮；横屏可滚动。
- 悬浮球与菜单换用统一的深色主题、圆角、描边和按下高亮；WebView 加载时顶部显示
  细进度条，背景色与页面一致，减少切换白闪。

### 安全

- 解压器把归档里的绝对符号链接改写成 rootfs 内的相对链接，不再创建指向宿主
  `/sdcard` 等真实路径的链接；清理旧 rootfs 时改用不跟随符号链接的遍历，避免
  “先放链接、升级时删除用户存储”。
- 运行时升级/重解压前先结束上一进程遗留的 proot；结束孤儿后等待端口释放，仍被
  占用就换端口，避免新实例绑定失败直到超时。
- 发布工作流会校验 `versionCode` 相对上一个 Release 必须递增，并核对 APK 内的
  `versionName`/`versionCode` 与 `version.properties` 一致。
- WebView 的麦克风授权校验请求来源，只允许当前回环运行时端口；注入语音兼容层时
  只给已有的 `script-src` / `script-src-elem` / `default-src` 追加 CSP nonce，没有
  脚本指令的策略保持原样。语音桥接对象还要求页面能力令牌，外部 iframe 无法直接调用。
- 运行时 UI 密码改为通过环境变量传给 `openchamber serve`，不再出现在 guest 进程
  的命令行里。

### 修复

- 启动后不再出现整块黑屏：Web 界面自带的 `#initial-loading` 是一个空白的深色块，
  之前宿主在文档提交（`onPageCommitVisible`）时就撤掉启动遮罩，React 挂载前会露出
  这块近黑色页面；现在只有页面真正画出内容（离开加载态且出现文字/图像，或 React
  根节点已挂载）才撤遮罩，`about:blank`、错误页等非运行时文档也无法提前关掉它；
  60 秒仍未绘制则显示
  「界面加载超时」和重试按钮，而不是继续黑屏。
- 修复语音兼容层的 CSP 注入把界面自己的模块脚本一并拦截的问题：运行时只发送
  `frame-ancestors` 时不再新增 `script-src 'nonce-…'`，React 能正常挂载，不再停在
  加载页直到 60 秒超时。
- 解压器跳过归档开头的 `./` 根目录条目，不再把 rootfs 自身当成越界软链接；
  此前首次启动会直接以 `Blocked symlink escape: .../runtime/rootfs` 中止安装。
- 复用遗留 proot 后启动存活监控；它退出时状态会变为错误并允许重试，而不是一直
  停留在“已就绪”。
- 存储权限被撤销后清理非空的旧 `/sdcard` 挂载点，guest 不再看到写入会落回私有
  目录的陈旧存储。
- SAF 目录选择会持久化 URI 权限；失效或不可写的磁盘映射在启动时跳过，不再 bind
  一个必然失败的路径。
- 重新解压前先检查剩余空间，空间不足时保留仍可用的旧运行时；旧 `/root` 迁移失败
  也会中止升级，不再删除未能复制的数据。
- 启动流程异常退出时清理已启动的 proot；`onReceivedError` 使用回调中的 WebView。
- 悬浮菜单快速关闭再打开时不再被旧的淡出回调隐藏。
- `Prefs` 的写入改用 `apply()`，不再在主线程同步落盘。
- 复用遗留 proot 后，存活监控绑定启动代际与端口：重启换端口后旧监控不再误报
  “运行时已停止”，重复打开应用也不会再叠加监控线程。
- 重启时先同步结束旧 proot 与遗留孤儿，再启动新实例，避免新 worker 复用正在退出
  的运行时后又被杀掉。
- 通知栏“停止”与 `onDestroy()` 不再在主线程等待 proot 退出，消除最长约 3 秒的
  ANR 风险。
- 找不到空闲回环端口时直接报错，不再回退到已占用的端口并等满启动超时。
- `resolv.conf`/`hosts` 改用唯一临时文件原子替换，worker 与网络回调并发刷新时不再
  互相截断。
- 解压时符号链接/硬链接的两种创建方式都失败会中止安装，不再静默留下缺失条目；
  特殊权限应用失败会打印告警。
- 页面加载后第一次朗读会等待 TTS 初始化完成，不再必然失败；过期的取消请求也不再
  打断新的朗读。
- 本地 `scripts/release.sh` 增加与 CI 一致的 `versionCode` 递增和 APK 版本一致性
  校验（`scripts/check-release-version.sh`）。

### 测试

- 新增 `scripts/check-extractor.sh`：验证绝对链接改写、路径穿越拒绝、归档根目录
  `./` 条目可正常解压与不跟随链接的删除；`scripts/build-apk.sh` 在编译前自动运行。

## [0.1.1] - 2026-12-01

### 安全

- 默认构建改为不可调试的 release 包（`android:debuggable="false"`），发布包不再暴露
  `run-as` 与 `chrome://inspect`；排障请显式使用 `scripts/build-apk.sh --debug`。
- WebView 只允许导航到当前运行时端口，其它 `127.0.0.1` 服务交给系统浏览器。
- WebView 拦截 `intent://`、`market://`、`file://` 等非 `http(s)`/`mailto` scheme，
  网页内容不能触发任意 Intent；下载也只接受 `http(s)`。
- 解压器拒绝解析后落在 rootfs 之外的软链接，并通过真实路径校验硬链接与写入父目录，
  防止“先放软链接、再借它写到根目录外”。
- 打包脚本在签名密钥缺失时默认失败，必须显式 `ALLOW_NEW_KEY=1` 才生成新密钥。
- 打包时会校验密钥证书的 SHA-256 必须与已发布证书一致，密钥被误换或从错误备份
  恢复会直接失败，而不是产出一个所有老用户都无法覆盖安装的 APK。

### 修复

- 修复停止/重启竞态：首次解压期间停止不会再让 proot 在服务停止后启动；等待超时不再
  静默放弃重启。
- “重新加载页面”与空白页恢复会重新登录，不再掉到登录页。
- `migrateLegacyHome` 只在所有文件复制成功时写迁移标记，失败会在下次启动重试。
- 渲染进程崩溃后延迟重建 WebView，避免部分 ROM 在回调里销毁 View 崩溃。
- 空白页探测不再依赖固定的 `#root` DOM id。
- 旧 rootfs 无法删除时现在会让安装失败并给出原因，而不是在残留文件上继续解压。
- 内置运行时版本标记缺失时直接报错，不再把空版本当成“已就绪”。
- 官网最新 release 有多个 APK 时优先选择非 `debug` 的正式包。
- `check-runtime.sh` 通过 `$ORIGIN`/RPATH 解析原生插件的依赖，不再把 sherpa 的
  `.node` 误报为缺库。
- apt 对快照镜像的瞬时 503 整步重试（`Acquire::Retries` + 最多 5 次），运行时构建
  不再因一次网络抖动直接失败。
- `jniLibs/arm64-v8a/*.so` 纳入版本控制，Release 工作流可在干净 checkout 上直接
  构建 APK，不再依赖本地预先运行 `fetch-proot.sh`。
- 运行时首次启动会把内置工作区初始化为 Git 仓库；设置页与 walkthrough 不再因
  `git rev-parse --show-toplevel` 在无仓库目录失败而卡住。
- WebView 缺失 Web Speech API 时注入兼容层，由 Android 原生语音识别与
  TextToSpeech 提供语音输入和朗读；麦克风仍走现有的按需权限申请。
- 存储权限：从系统设置返回但未授权时不再卡在「正在准备运行时…」；从权限菜单补授后
  会重启运行时以挂载 `/sdcard`。
- 未授权存储时不再创建空的 `/sdcard`：`files/home/storage` 只在真正 bind 时创建。
- 从通知栏停止运行时会通知前台页面，显示「运行时已停止」与重试入口，不再停在死页。
- 应用进程被系统杀死后遗留的 proot 会在下一次启动时被识别；停止按钮与「重启运行时」
  能真正结束它，不再出现端口被旧实例占用。
- 重启时若旧工作线程卡在不可中断的步骤，改为在后台等它退出后再启动，而不是直接
  失败。
- 启动就绪判定同时校验 `/health` 的 OpenChamber 标识，避免端口被其它应用占用时误连。
- WebView 在 `onDestroy` 中销毁，避免渲染进程与 JS 桥泄漏；应用进入后台时暂停
  WebView 定时器。
- 解压器保留目录权限，`/tmp` 恢复为 1777。
- 登录 Cookie 保留完整属性（`HttpOnly`/`Path`/`SameSite`），不再截断到第一个分号。
- 网页文件上传恢复可用（`allowContentAccess`）。
- TTS 在 `onStart` 前失败时也补发 `onend`，页面不会一直等待。
- 语音兼容层的主文档请求缩短超时并禁止自动跟随重定向，避免拖慢首屏或使用错误的
  base URL。
- 磁盘映射在读取时重新校验名称与绝对路径；目录选择器结果会规范化并检查可写。
- 悬浮菜单从吸边状态展开时按最终位置布局。
- Release 工作流改为推送 `main` 后自动检查 `version.properties`：版本尚未发布时构建
  并创建 Release，版本未变时只跑一个快速检查，不再需要手动触发。

### 新增

- WebView 下载交给系统 `DownloadManager`，并带上回环会话 Cookie。
- 网页语音听写：按需申请麦克风权限，并在 `onPermissionRequest` 中授予音频采集。
- 日志按 4 MB 轮转（`runtime.log.1`），长会话不会无限增长。
- 运行时解压显示真实百分比。
- 运行时版本变化时清理 WebView 缓存。
- 首次解压空间估算提高到 6× 压缩体积，并修正权限说明文案。
- `version.properties` 成为唯一版本号来源。
- 运行时依赖改用提交的 `package-lock.json` + `npm ci`。
- Android 构建工具下载增加 SHA256 校验；打包前校验运行时与 `jniLibs` 是否齐全。
- 运行时裁剪：TypeScript `.d.ts`、非 arm64 的 `7zip-bin`、Node 调试符号；保留
  `usr/share/doc/*/copyright` 与 npm 包的 LICENSE/COPYING/NOTICE。
- 运行时构建兼容 Android 上 proot 的 `--link2symlink`：硬链接会被实体化，不再留下
  悬空 `.l2s.*` 链接；若 npm 仍弄丢 opencode 平台二进制，会从固定 SHA256 的
  tarball 恢复。`check-runtime.sh` 现在会实际执行 `opencode --version`。
- CI 静态检查、`SECURITY.md`、404 页面；官网版本与 APK 体积自动跟随最新 release。
- CI 增加 APK 编译打包任务（占位运行时 + 一次性密钥），Kotlin/aapt/d8/签名回归不再
  只能靠手工构建发现；另有每周/手动的 arm64 运行时构建任务。
- 运行时构建改用 `snapshot.ubuntu.com` 日期快照，归档元数据归一化并固定
  `xz -T1`，同一工具链上重复构建得到相同 sha256。
- `scripts/release.sh` 统一发布流程：只上传正式 APK 与 `SHA256SUMS`。
- 运行时裁剪增加 Python 回归测试与 npm `__tests__`；`check-runtime.sh` 会先确认
  `readelf` 存在，并检查 `node_modules/**/*.node` 的动态依赖。

### 变更

- APK 产物统一为 `build/opencode-mobile-release.apk` / `build/opencode-mobile-debug.apk`。
- 移除没有 `gradlew` 的孤立 wrapper 配置；命令行构建以 `scripts/build-apk.sh` 为准。
- 官网与 README 的体积、空间与单位统一，并以实际构建产物为准，不再手写固定数字。
- 官网次要文字颜色提升到 WCAG AA 对比度，并声明 `color-scheme: dark`。

## [0.1.0] - 2026-12-01

### 新增

- 首个公开版本：内置 Ubuntu 24.04、Node.js 24、OpenCode 2.4.3、OpenChamber 2.8.2；
- proot 运行时、前台服务保活、WebView 自动登录、工作区与手机存储映射；
- 官网与 GitHub Release。
