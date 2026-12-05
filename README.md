# OpenCode Mobile

在 Android 手机上运行 **OpenCode**（AI 编码代理）与 **OpenChamber**（Web 控制台）的自包含应用。
所有运行时都打包在 APK 内，首次启动只做本地解压，不下载任何东西。

> 这是一个独立实现：只用上游开源组件（Ubuntu Base、Node.js、OpenCode、OpenChamber、proot），
> 不包含任何第三方应用的私有代码、资源或语言包。

**官网**：<https://siazeyu.github.io/opencode-mobile/> ｜
**下载 APK**：<https://github.com/siazeyu/opencode-mobile/releases/latest>

---

## 它是什么

```
┌─────────────────────────────────────────────┐
│ MainActivity（WebView）                      │  ← 原生外壳，只做容器
│   └── http://127.0.0.1:<port>  (OpenChamber) │
├─────────────────────────────────────────────┤
│ RuntimeService（前台服务）                    │
│   └── proot ──► Ubuntu 24.04 rootfs          │
│                  ├── Node.js 24              │
│                  ├── opencode CLI            │
│                  └── OpenChamber server      │
├─────────────────────────────────────────────┤
│ /data/data/dev.opencode.mobile/files/        │
│   ├── runtime/rootfs/     解压后的 Linux      │
│   ├── home/               guest 的 /root      │
│   └── workspace/          与 guest 共享的项目 │
└─────────────────────────────────────────────┘
```

* **终端**：日常使用 OpenChamber 自带的 Web 终端（xterm + node-pty）；悬浮菜单另有一个
  原生调试终端，用于在 Web UI 启动前排查运行时问题。
* **文件**：`files/workspace` 以 bind mount 挂到 guest 的 `/root/workspace`，双向可见。
* **数据**：guest 的 `/root` 本身也在 rootfs 之外（`files/home`），以 bind mount 挂回 `/root`；
  会话、登录凭据、`~/.config/opencode`、shell 历史都留在那里，升级 APK 或重新解压运行时都不会丢。
* **手机存储**：授权后把 `/storage/emulated/0` 挂到 guest 的 `/root/storage`，
  并额外建 `/sdcard`、`/storage/emulated/0` 两个软链。
* **磁盘映射**：可以挑选任意文件夹（含 SD 卡），挂载到 guest 的 `/root/disks/<名称>`。
* **悬浮菜单**：应用内悬浮球，可拖动、靠边自动半隐藏；展开后是调试终端、系统监控、
  检查更新、磁盘映射、权限、重载页面、重启运行时和退出。
* **调试终端**：悬浮菜单里直接执行 proot 运行环境内的命令，不依赖 Web UI 启动完成；
  首次解压完成前可先用 Android 终端查看启动日志。
* **系统监控**：悬浮菜单里实时查看内存、存储、电池、网络和运行时状态。
* **应用更新**：每天在后台检查 GitHub Release，发现新版本时显示非强制更新卡片；
  `DownloadManager` 负责进度通知、断线重连和后台下载，安装前校验 SHA-256、签名与版本。
* **运行时内更新**：OpenChamber 网页里的 OpenChamber / OpenCode 更新按钮可直接使用；
  运行时按 npm 全局安装布局打包，更新会写回正在运行的副本，并由入口脚本重启服务。
* **退出**：返回键到底时二次确认，选择「后台运行并退出」或「停止并退出」。
* **网络**：Web UI 只监听 `127.0.0.1` 的随机高端口，使用每次安装随机生成的 32 字节密码。

## 功能

| 功能 | 状态 |
| --- | --- |
| 内置 Ubuntu 24.04 + Node 24 + OpenCode + OpenChamber | ✅ 全部打包进 APK |
| 首次启动离线解压（约 1–3 分钟） | ✅ |
| 前台服务保活 + 通知栏停止 | ✅ |
| WebView 自动登录（随机密码，不打扰用户） | ✅ |
| 工作区与宿主共享 | ✅ |
| 手机存储 `/sdcard` 读写（运行时授权） | ✅ |
| 后台运行（前台服务 + 电池优化白名单引导） | ✅ |
| 横屏 + 输入法不闪烁 | ✅ 见下文 |
| WebView 渲染进程崩溃自恢复（黑屏） | ✅ 自动重建并重新登录 |
| 应用内悬浮球（可拖动、靠边隐藏） | ✅ 长按后拖动，松手自动吸附边缘 |
| 悬浮调试终端 | ✅ proot 运行环境，或未就绪时的 Android 终端 |
| 系统监控（内存 / 存储 / 电池 / 网络） | ✅ 悬浮菜单内实时刷新 |
| 应用内检查更新 | ✅ 每日自动检查、手动检查、后台下载、断点/断线重连 |
| 更新包完整性校验 | ✅ SHA-256 + APK 签名 + `versionCode` |
| 自定义目录映射（`/root/disks/<名称>`） | ✅ 支持内部存储与 SD 卡 |
| 退出二次确认（后台继续 / 停止） | ✅ |
| 升级应用保留数据（会话、凭据、工作区） | ✅ `/root` 与 `workspace` 都在 rootfs 之外 |
| OpenChamber / OpenCode 运行时内自更新 | ✅ 网页按钮直接更新，入口脚本负责重启 |
| arm64 | ✅ 唯一目标架构 |
| 在线更新内置运行时（Ubuntu/Node） | ❌ 未实现（可自行替换 assets） |

## 关于输入法闪烁

参考应用在 `MainActivity` 里注入了一段脚本，同时监听 `window.resize` 与
`visualViewport.resize`，并在回调里**同时**改写 `.oc-mobile-app-shell` 的高度、
切换 compact 模式、修改 `term.options.fontSize`。终端 `fit()` 之后又触发
`onResize` → PTY resize → 布局再变，形成自激振荡，横屏右侧终端最明显。

本项目的做法是**不注入任何布局脚本**：

* WebView 使用 `adjustResize`，输入法弹出时由系统改变 WebView 尺寸；
* OpenChamber 2.x 自身已经用 `visualViewport` + `--oc-keyboard-inset` +
  `.oc-keyboard-open` 处理键盘，不需要宿主再插一层；
* 不修改 xterm 字号，不把 `visualViewport.height` 反写进容器高度。

结论：闪烁是宿主注入逻辑造成的，去掉它即消失。

## 构建

一键（已在本仓库构建机跑通，产物 `build/opencode-mobile-release.apk`；加 `--debug`
可生成用于排障的 debug 包）：

```bash
./scripts/build-all.sh          # = fetch-proot + build-runtime + check-runtime + build-apk
```

分步见下文。

### 0. 依赖

运行时构建机需要 **linux/arm64 的 Ubuntu 24.04**，以及 `curl xz-utils npm apt dpkg binutils`（`ldconfig`、`readelf`、`strip` 分别由 glibc 与 binutils 提供）。
打 APK 需要 JDK 17+ 与：

```bash
sudo apt install aapt apksigner zipalign openjdk-17-jdk patchelf binutils zip unzip
```

`patchelf`/`binutils` 只在 `scripts/fetch-proot.sh` 与 `scripts/check-runtime.sh` 用到；
`zip`/`unzip` 供打包脚本与 Kotlin 编译器解压。

`scripts/build-apk.sh` 会自己下载 Kotlin 编译器、Android API 28 平台包、R8、`commons-compress`、
`xz`（全部校验 SHA256），**不需要 Android SDK 或 Gradle**。

版本号只有一个来源：仓库根目录的 `version.properties`（`versionCode` / `versionName`），
Gradle、打包脚本与发布文档都读它。

### 1. 打包运行时（生成 `assets/runtime-arm64.tar.xz`）

```bash
./scripts/build-runtime.sh          # 首次 / 全量
./scripts/build-runtime.sh --keep-rootfs   # 复用已有 rootfs，只重打包
./scripts/check-runtime.sh          # 校验 ELF 依赖、入口与关键文件
```

脚本会：

1. 校验并解压 Ubuntu Base 24.04.4（sha256 固定）；
2. 装入 Node.js v24.23.0；
3. **不依赖 chroot** 地安装 git / python3 / ripgrep / curl / ca-certificates 等：
   把 apt 的 `Dir::State`、`Dir::Cache` 指向 rootfs，`--download-only` 解析依赖，
   再用 `dpkg-deb --extract` 展开，最后 `ldconfig -r` 重建 `ld.so.cache`、
   合并出 `ca-certificates.crt`（这一步等价于包管理器 postinst 的关键副作用）。
   软件源固定在 `snapshot.ubuntu.com` 的日期快照（默认 `20261115T000000Z`），
   同一份代码不会因为上游更新而装出不同的包版本；升级依赖时再显式改
   `UBUNTU_SNAPSHOT`；
4. `npm ci` 安装 `@opencode/cli@2.4.3` 与 `@openchamber/web@2.8.2`，依赖树由
   `scripts/runtime/package-lock.json` 固定（不再随构建时间漂移）；
5. 只保留 arm64 的 opencode 二进制（`opencode.exe` 是真实文件，平台包里的名字
   改为指向它的相对符号链接，不是重复的 270 MB 副本）；
6. 按 npm 全局安装布局放到 `/opt/opencode/lib/node_modules` 与 `/opt/opencode/bin`，
   并让 npm 的全局 prefix 指向 `/opt/opencode`；
7. 删掉文档、缓存、其它架构的二进制、TypeScript 类型声明，并 strip Node 的调试符号；
8. 生成 `/usr/local/bin/oc-runtime` 入口与 `systemd-run`/`systemctl` 垫片；
9. 以 `tar --sort=name --mtime=@0 --owner=0 --group=0` + `xz -T1 -3` 打成
   `runtime-arm64.tar.xz`，并写入 `runtime-version.txt`（sha256）。

> 归档元数据（顺序、时间、属主）已归一化，xz 也固定单线程，因此在同一套
> Ubuntu 24.04 arm64 工具链上重建会得到**相同的 sha256**；只有内容真的变化时
> 用户才需要重新解压。宿主 `xz`/`ldconfig` 版本不同仍可能改变字节，发布前
> 请在固定的构建环境里比对 `runtime-version.txt`。

> 版本是刻意锁定的：`@openchamber/web@2.8.2` 要求 Node ≥ 24.14 与 `opencode ≥ 2.2.4`，
> 对应 Node 24.23.0 + OpenCode 2.4.3。三者必须一起升级，旧组合会被新版直接拒绝启动。

guest 内可用的工具：

| 类别 | 内容 |
| --- | --- |
| Shell | `bash`、`dash`、coreutils、`less`、`nano`、`procps`、`psmisc`、`file` |
| 开发 | `git` 2.43、`python3` 3.12（含 venv）、`make` |
| 搜索/网络 | `ripgrep` 14.1、`curl`、`openssh-client`，CA 证书已就绪 |
| 归档 | `tar`、`xz`、`zip`、`unzip`、`jq` |
| 运行时 | Node.js 24.23.0、npm 11、OpenCode 2.4.3、OpenChamber 2.8.2 |

### 2. 准备 proot（生成 `jniLibs/arm64-v8a/*.so`）

```bash
./scripts/fetch-proot.sh
```

Android 只允许 App 执行 `nativeLibraryDir` 里的文件（`targetSdk ≥ 29` 时连 App 私有目录
也被 SELinux 禁止执行），所以 proot、loader 及其依赖都以 `lib*.so` 形式随 APK 安装：

| 文件 | 来源 | 处理 |
| --- | --- | --- |
| `libproot.so` | Termux proot 5.1.107.102 | `NEEDED libtalloc.so`、`RUNPATH=$ORIGIN` |
| `libproot-loader.so` | 同上 | 原样 |
| `libtalloc.so` | Termux libtalloc 2.5.0 | `SONAME` 改写 |
| `libandroid-shmem.so` | Termux 0.7 | 原样 |

### 3. 编译 APK

```bash
./scripts/build-apk.sh
```

产物：`build/opencode-mobile-release.apk`（默认）或 `build/opencode-mobile-debug.apk`
（`--debug`）。两者都用 `signing/debug.keystore` 签名，但只有 debug 包带
`android:debuggable="true"`。发布包会先校验 `assets/runtime-arm64.tar.xz` 与
`runtime-version.txt` 的 sha256 一致、`jniLibs` 齐全，并在签名后确认没有 debuggable 标记。

脚本流程：`aapt` 编译资源并生成 `R.java` → `javac` 编译 R/BuildConfig → `kotlinc` 编译
Kotlin → `d8`（R8 的 dexer）打包 Kotlin 标准库、`commons-compress`、`xz` → `aapt`
把 `assets/runtime-arm64.tar.xz` 原样（`-0 .xz`，不压缩）放进 APK →
补 `classes.dex` 与 `lib/arm64-v8a/*.so` → `zipalign -p 4` → `apksigner`。

> 也提供标准 AGP 工程（`app/build.gradle.kts`），但仓库不附带 `gradlew`/wrapper；
> 它同样读取 `version.properties`，并在 `signing/debug.keystore` 存在时使用同一签名。
> 日常构建与发布以 `scripts/build-apk.sh` 为准。

> **签名密钥必须备份。** `signing/debug.keystore` 不进 Git。丢失后所有已安装用户都无法
> 覆盖升级，只能卸载重装（会删除运行时、工作区与 `files/home`）。密钥缺失时打包脚本
> 会直接失败；确认是全新安装线后才加 `ALLOW_NEW_KEY=1` 生成新密钥。

### 4. 发布

发布由 `.github/workflows/release.yml` 完成。推送 `main` 后，工作流先读取
`version.properties`：若 `v<versionName>` 还不存在，就在 arm64 runner 上重建运行时、
构建签名 APK 并创建 Release；版本号没变时只跑一个几秒的检查，不会重复构建。
发布前还会用 `gh` 读取上一个 Release 的 `versionCode`，要求本次严格递增，并核对
APK 内的 `versionName`/`versionCode` 与 `version.properties` 一致。

所以发版只需要：

```bash
# 1. 改 version.properties（versionCode 必须递增）并更新 CHANGELOG
# 2. 提交并推送
git add -A
git commit -m "Release 0.1.3"
git push origin main
```

也可以在 Actions → Release → Run workflow 手动触发；勾选 `dry_run` 只构建校验、
不创建 Release。仓库需要配置 secret `SIGNING_KEYSTORE_B64`（`signing/debug.keystore`
的 base64），密钥指纹不匹配时构建会直接失败。

发布只上传**正式包**（`opencode-mobile-release.apk`）与 `SHA256SUMS`，不会把可调试的
支持包一起传上去（官网会优先选择非 `debug` 的 APK）。

本地仍可用 `scripts/release.sh` 直接发布（需要 `gh` 登录与
`signing/debug.keystore`）：

```bash
./scripts/release.sh --dry-run   # 全量构建 + 校验和，不发布
./scripts/release.sh --yes       # 创建 tag 与 GitHub Release
```

脚本会拒绝脏工作区、非 `main` 分支、已存在的 tag 和带 debuggable 标记的 APK。
同一版本不要同时用本地脚本和 Release 工作流发布。

## 首次启动

1. 安装并打开 App；
2. 首次会依次询问两个权限：
   * **访问手机存储**（`READ/WRITE_EXTERNAL_STORAGE`）——用于把 `/sdcard` 挂进运行环境；
   * **允许后台运行**（忽略电池优化）——防止息屏后服务被系统冻结。
   两者都可以「稍后」再给，之后在系统设置里授权，返回 App 会自动重新挂载；
3. 通知栏出现「正在解压内置运行时」，屏幕保持常亮；
4. 解压完成 → 自动启动 OpenChamber → WebView 自动登录；
5. 之后每次启动只需几秒。

### 更新应用与数据保留

| 操作 | 运行时（rootfs） | `/root`（`files/home`） | 工作区（`files/workspace`） |
| --- | --- | --- | --- |
| 覆盖安装同版本/新版 APK | 保留 | 保留 | 保留 |
| 新版 APK 内置了新运行时 | 重新解压 | 保留 | 保留 |
| 应用内「重启运行时」 | 保留 | 保留 | 保留 |
| 卸载 App | 删除 | 删除 | 删除 |

首次升级到带持久化 `/root` 的版本时，启动过程会先把旧 rootfs 里的 `/root`
合并到 `files/home`（只补缺失的文件，不覆盖已有文件，完成后写
`files/home/.oc-home-migrated`），随后才继续解压。旧安装里的会话与凭据因此不会丢。

### 手机存储与后台

| 项目 | 说明 |
| --- | --- |
| 挂载点 | `/storage/emulated/0` → guest 的 `/root/storage`，并软链 `/sdcard`、`/storage/emulated/0` |
| 读写范围 | 共享存储的普通文件；其它 App 的 `Android/data`、`Android/obb` 仍无法访问（系统限制） |
| 权限变化 | 授权/撤销后 `MainActivity.onResume` 会对比状态，自动重启运行时以重新挂载 |
| 保活 | `START_STICKY` 前台服务 + 常驻通知 + 运行时持有 CPU/Wi-Fi 锁；电池优化白名单通过 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 申请 |
| 网络切换 | 默认网络变化时立刻把新 DNS 写入 guest 的 `/etc/resolv.conf`，Wi-Fi 与蜂窝互切后不需要重启 |
| 国产 ROM | 另需在系统「自启动/后台弹出界面/省电策略」里放行（App 无法自动申请） |

### 悬浮菜单

页面右侧有一个圆形悬浮球，属于应用内的普通 View（不需要「显示在其他应用上层」权限）：

| 操作 | 行为 |
| --- | --- |
| 拖动 | 跟随手指移动，松手后吸附到最近的一侧，并半移出屏幕（透明度 55%） |
| 点按 | 展开菜单；若处于隐藏态，会先滑回屏幕内 |
| 再点按 / 点空白处 | 收起菜单 |
| 菜单项 | 终端、系统监控、检查更新、磁盘映射、权限、查看日志、重新加载页面、重启运行时、退出 |

### 调试终端

菜单 →「终端」打开一个原生调试面板，不必等 Web UI 和 OpenChamber 服务启动：

| 模式 | 行为 |
| --- | --- |
| 运行环境 | 通过 proot 在 `/root/workspace` 里执行一条 `bash -lc` 命令；`cd` 会保留到下一次输入 |
| Android | 首次解压尚未完成时自动使用；在 App 私有目录运行 `/system/bin/sh`，可查看启动日志 |

命令一次执行一条，运行中可点「停止」结束；面板右上角可手动切换模式，关闭面板会停止当前命令。

### 系统监控

菜单 →「系统监控」会打开一张实时卡片，每秒刷新一次，全部数据都来自本机、不需要额外权限：

| 指标 | 来源 |
| --- | --- |
| 内存 | `ActivityManager.MemoryInfo` |
| 存储 | `StatFs(filesDir)` |
| 电池 | 粘性 `ACTION_BATTERY_CHANGED`（电量、充电状态、温度） |
| 网络 | `ConnectivityManager` 当前活动网络 |
| 运行时 | `RuntimeState` 的当前阶段与消息 |
| 运行时长 | 进程启动至今 |

点卡片外的遮罩、卡片右上角 `✕` 或返回键即可关闭；关闭后停止采样。

### 应用更新

菜单 →「检查更新」打开原生更新卡片，也可以在 Web UI 首次绘制后自动检查
（24 小时内只查一次）：

* 有新版本时显示版本号、安装包大小、Release 说明和「下载更新 / 稍后」；
  不强制更新，点「稍后」后同一版本不再自动提示，手动检查仍可看到；
* 下载使用系统 `DownloadManager`，进度显示在卡片和通知栏；关闭卡片或切到后台
  都会继续下载；
* 网络中断时由 `DownloadManager` 等待网络并自动继续；面板重新打开会从
  `DownloadManager` 恢复当前进度；
* 移动网络下先确认再下载，Wi-Fi 下直接下载；下载前检查剩余空间；
* 下载完成后校验 SHA-256（来自 GitHub 资产 digest 或 `SHA256SUMS`）、APK 签名
  和 `versionCode`，通过后才把内容 URI 交给系统安装器；
* 首次安装需要允许「安装未知应用」，从系统设置返回后会自动继续；
* 更新下载放在 App 专属外部目录，不需要存储权限，也不会出现在公共下载目录。

> 应用更新只替换 APK；`files/home`、`files/workspace` 等运行时数据仍保留，
> 与覆盖安装的保留行为一致。

### 磁盘映射

菜单 →「磁盘映射」→「添加映射」→ 系统目录选择器 →

1. 选中的目录会用 `DocumentsContract` 还原成真实路径（内部存储 `/storage/emulated/0/...`，
   SD 卡 `/storage/<UUID>/...`）；
2. 填一个名称（`A–Z a–z 0–9 . _ -`，1–32 字符）；
3. 保存后按提示重启运行时，目录即出现在 guest 的 `/root/disks/<名称>`。

`ProotLauncher` 在启动前为每个映射创建挂载点，并追加
`-b <真实路径>:/root/disks/<名称>`。映射存在 SharedPreferences（`mounts.xml`），
所以卸载 App 前会一直有效。

> 目录选择器返回的是 SAF URI；只有能还原出真实文件路径的目录才能用于 proot 挂载。
> 像「最近」「图片」这类虚拟位置无法还原，会提示换一个目录。

### 退出

WebView 回到底时按返回键：

* **后台运行并退出** —— 只关闭界面，运行时与通知继续（推荐）；
* **停止并退出** —— 结束 proot / OpenChamber，正在跑的命令会中断。

### 权限

菜单 →「权限」可以随时查看并申请：存储读写、忽略电池优化、通知（Android 13+）。
首次启动的对话框只是同一套逻辑的引导入口。

解压实测：桌面 arm64 上 12.1 秒（Java 版 xz 解码，22 678 个条目）；
手机上通常 40–120 秒（大版本升级后条目更多），略慢属正常。

日志：`/data/data/dev.opencode.mobile/files/logs/runtime.log`（可用 `adb shell run-as` 查看）。

## 数据位置

| 路径 | 内容 |
| --- | --- |
| `files/runtime/rootfs` | Linux 根文件系统（可随时由 APK 内的归档重建） |
| `files/home` | guest 的 `/root`：OpenCode 会话、凭据、配置、历史（**升级不丢**） |
| `files/workspace` | 项目目录（guest `/root/workspace`，**升级不丢**） |
| `files/logs/runtime.log` | proot / OpenChamber 输出 |
| `files/runtime/.ready` | 解压完成标记 |
| `signing/debug.keystore` | 签名密钥（在仓库目录，不在 `build/`，请勿删除并离线备份） |

**升级应用**（`adb install -r`）只替换 APK，`files/` 全部保留。
覆盖安装要求签名一致，所以 `scripts/build-apk.sh` 把密钥固定放在 `signing/debug.keystore`；
如果换了密钥，Android 会拒绝安装，只能卸载重装，而卸载会删除全部数据。

**卸载 App 会删除全部数据**（包括工作区与 `/root`），请先自行备份。

## 安全设计

与参考应用不同，本项目默认关闭了所有对外入口：

* Web UI 只绑定 `127.0.0.1`，不启用 LAN；同设备的其它 App 仍可能连到该端口，
  但没有随机生成的 256 位密码无法登录；
* WebView 只允许导航到当前运行时端口，其它 `127.0.0.1` 服务会交给系统浏览器处理；
  非 `http(s)`/`mailto` 的 scheme（`intent://`、`market://`、`file://` 等）一律拦截，
  网页不能借此触发任意 Intent；
* 密码为 32 字节随机 Base64URL，端口为随机高端口，均存在 App 私有 SharedPreferences；
* `network_security_config` 只对 `127.0.0.1` / `localhost` 放行明文，**不信任用户 CA**；
* 应用更新只接受 HTTPS 下载地址，安装前校验 SHA-256、APK 签名和 `versionCode`；
  `REQUEST_INSTALL_PACKAGES` 仅用于把校验后的内容 URI 交给系统安装器；
* 解压器拒绝 `..` 路径、越界硬链接，以及解析后落在 rootfs 之外的软链接；归档中的
  绝对软链接会改写成 rootfs 内的相对链接，清理旧运行时也不会跟随软链接删除目标；
* 发布工作流要求 `versionCode` 严格递增，并核对 APK 的版本与 `version.properties`
  一致，避免发布无法覆盖安装的包；
* 发布包 `android:debuggable="false"`，关闭 WebView 远程调试；只有 `--debug` 包可 `run-as`；
* 麦克风权限只在网页真的请求 `getUserMedia` 时才申请，并且只授予当前回环运行时
  端口；第三方 iframe 不能借用该权限，语音桥接对象也要求主文档注入的能力令牌；
* 不实现 SSH、文件服务器、能力服务器等对外服务；
* 无遥测、无 Crashlytics、无广告、无内购。

## 已知限制

* **targetSdk 固定为 28**：这是为了能执行私有目录里的 guest 二进制（Android 10 起
  `targetSdk ≥ 29` 会被 SELinux 禁止 `execve`，Termux 同样如此）。副作用是无法上架
  Google Play，安装时可能看到「为旧版 Android 构建」提示。
* 仅 arm64-v8a；不支持 32 位设备与 x86 模拟器。
* 运行时解压后约 856 MiB（`du` 口径），APK 约 220 MB；首次解压建议预留 1.5 GB 可用空间。
* 没有做增量更新：运行时归档 sha256 变化时需要重新解压；构建脚本已尽量让相同
  输入产生相同归档，但仍受宿主工具链版本影响。
* **运行时升级会重建 rootfs**（`files/runtime/rootfs`），在 guest 里用
  `apt install`、`npm -g`、`pip install` 装进 `/usr`、`/opt`、`/etc` 的东西会丢失。
  OpenChamber / OpenCode 的网页自更新会写入 `/opt/opencode`，因此在下一次 APK
  内置运行时变化前一直有效，之后会被重新解压的版本覆盖。
  需要长期保留的内容请放在 `$HOME`（`/root`）、工作区，或写进运行时构建脚本。
* proot **不是安全沙箱**：guest 里的进程仍以应用 uid 运行，也不隔离网络与其它
  App。请只运行可信的代码；回环 Web UI 虽然使用随机端口与 256 位密码，同设备的
  其它 App 理论上仍可扫描到端口（没有密码无法登录）。
* 未在真机上验证 proot 启动链路（本仓库的构建机只能验证到 Node/OpenChamber 层），
  首次上机请按 `docs/ARCHITECTURE.md` 的自检清单逐项确认。

## 许可证

* 本项目代码：MIT；
* OpenCode：MIT；
* OpenChamber：MIT；
* proot：GPLv2（二进制来自 Termux 仓库，源码：<https://github.com/termux/proot>）；
* libtalloc：LGPL-3.0-or-later（Samba）；
* libandroid-shmem：BSD-2-Clause（Termux）；
* Ubuntu Base 24.04：Ubuntu 许可证（可再分发）；
* Node.js：MIT。

分发 APK 时请同时提供 proot 的源码或书面要约，并保留上述声明。
