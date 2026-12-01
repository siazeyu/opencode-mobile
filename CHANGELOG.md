# 更新日志

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [Unreleased]

### 安全

- 默认构建改为不可调试的 release 包（`android:debuggable="false"`），发布包不再暴露
  `run-as` 与 `chrome://inspect`；排障请显式使用 `scripts/build-apk.sh --debug`。
- WebView 只允许导航到当前运行时端口，其它 `127.0.0.1` 服务交给系统浏览器。
- 打包脚本在签名密钥缺失时默认失败，必须显式 `ALLOW_NEW_KEY=1` 才生成新密钥。

### 修复

- 修复停止/重启竞态：首次解压期间停止不会再让 proot 在服务停止后启动；等待超时不再
  静默放弃重启。
- “重新加载页面”与空白页恢复会重新登录，不再掉到登录页。
- `migrateLegacyHome` 只在所有文件复制成功时写迁移标记，失败会在下次启动重试。
- 渲染进程崩溃后延迟重建 WebView，避免部分 ROM 在回调里销毁 View 崩溃。
- 空白页探测不再依赖固定的 `#root` DOM id。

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

### 变更

- APK 产物统一为 `build/opencode-mobile-release.apk` / `build/opencode-mobile-debug.apk`。
- 官网与 README 的体积、空间与单位统一（245 MB APK / 943 MB 解压后 / 预留 1.5 GB）。
- 官网次要文字颜色提升到 WCAG AA 对比度，并声明 `color-scheme: dark`。

## [0.1.0] - 2026-12-01

### 新增

- 首个公开版本：内置 Ubuntu 24.04、Node.js 24、OpenCode 2.4.3、OpenChamber 2.8.2；
- proot 运行时、前台服务保活、WebView 自动登录、工作区与手机存储映射；
- 官网与 GitHub Release。
