# 更新日志

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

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
