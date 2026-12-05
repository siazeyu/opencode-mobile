# 架构与实现说明

## 1. 进程模型

```
zygote
 └── dev.opencode.mobile (untrusted_app_27 域, targetSdk 28)
      ├── MainActivity ── WebView ── HTTP/WS ──┐
      └── RuntimeService                       │
           └── libproot.so  ── ptrace ─────────┤
                └── loader ── mmap ── /usr/local/bin/oc-runtime
                     └── bash ── openchamber ── opencode (Bun) ── node-pty
```

* `RuntimeService` 是 `START_STICKY` 前台服务，进程退出后系统会尝试重建。
* proot 以 `--kill-on-exit` 启动，服务销毁时子进程树一起结束。
* OpenChamber 自己再拉起一个 `opencode serve` 子进程（随机端口），二者都活在 guest 内。

## 2. 为什么要 targetSdk 28

Android 10 起，`targetSdk ≥ 29` 的 App 被 SELinux 禁止 `execve()` 私有目录中的文件
（`untrusted_app_29` 域对 `app_data_file` 没有 `execute` 权限）。这条规则按 targetSdk
选择域，与运行时权限无关，用户无法授权。

三条可行路线：

1. **targetSdk 28**（Termux 采用）：域是 `untrusted_app_27`，允许执行私有目录文件。
   本项目选择此路线——简单、可靠、无私有补丁。
2. 所有可执行文件放 `nativeLibraryDir`（`apk_data_file`，允许执行）：只适合少量二进制，
   不可能把整个 rootfs 塞进去。
3. 自研 loader（先 `memfd_create` 再 `execveat`，或完全用户态加载 ELF）：可行但复杂，
   需要非平凡的 SELinux 绕过研究，不适合作为第一版。

代价：无法上架 Google Play；安装时可能提示「为旧版 Android 构建」。功能不受影响。

## 3. proot 的落地细节

Termux 的 proot 是 bionic 二进制，链接器为 `/system/bin/linker64`，因此只能在 Android 上执行。
为了让它出现在可执行位置，我们把文件改成 `lib*.so` 放进 `jniLibs`：

```
app/src/main/jniLibs/arm64-v8a/
  libproot.so            # patchelf: NEEDED libtalloc.so, RUNPATH=$ORIGIN
  libproot-loader.so     # 静态、无 INTERP，proot 直接 exec 它
  libtalloc.so           # SONAME 改写为 libtalloc.so
  libandroid-shmem.so    # SysV IPC 模拟
```

运行时环境变量：

| 变量 | 值 | 作用 |
| --- | --- | --- |
| `PROOT_LOADER` | `<nativeLibDir>/libproot-loader.so` | 覆盖 Termux 编译期路径 |
| `PROOT_TMP_DIR` | `<cacheDir>/proot-tmp` | `--link2symlink` 的工作目录 |
| `LD_LIBRARY_PATH` | `<nativeLibDir>` | 兜底查找 libtalloc |

启动参数：

```
libproot.so --link2symlink --kill-on-exit -0 \
  -r <filesDir>/runtime/rootfs \
  -b /dev -b /proc -b /sys \
  -b <filesDir>/workspace:/root/workspace \
  -w /root/workspace \
  /usr/local/bin/oc-runtime
```

> 注意：guest 里的 `oc-runtime` 由 proot 的 loader 载入，不经过 `execve`，所以即使
> Android 限制 `execve` 也依然能跑；真正被 `execve` 的只有 `nativeLibraryDir` 里的 loader。
> loader 由 proot（宿主侧）执行，guest 内部不需要访问 `nativeLibraryDir`，因此不作 bind——
> proot 对不存在的 bind 目标会直接报错。

## 4. 运行时内容

`scripts/build-runtime.sh` 产出的 `runtime-arm64.tar.xz`（约 220 MB，解压约 856 MB）：

```
/opt/node/                        Node.js v24.23.0（含 npm，去掉 include/docs）
/opt/node/etc/npmrc               prefix=/opt/opencode（全局安装落在运行时里）
/opt/opencode/lib/node_modules/   @opencode/cli@2.4.3 + @openchamber/web@2.8.2
  @opencode/cli-linux-arm64/bin/opencode   指向下者的相对符号链接
  @opencode/cli/bin/opencode.exe           真实文件（唯一一份 CLI 二进制）
/opt/opencode/bin/                 npm 全局 bin（opencode、openchamber）与 npm 包装脚本
/usr/local/bin/{node,opencode,openchamber,oc-runtime,systemd-run,systemctl}
/usr/bin/{git,rg,curl,python3,jq,...}   Ubuntu noble 包（apt 直接解包进 rootfs）
/etc/ssl/certs/ca-certificates.crt      合并自 /usr/share/ca-certificates
/etc/ld.so.cache                        由宿主 ldconfig -r 生成
/etc/profile.d/10-opencode.sh
/root/workspace/                   agent 默认工作目录（对应 App 的 files/workspace）
/root/storage/                     手机共享存储挂载点（授权后才有内容）
```

### 4.0 运行时内更新

OpenCode 和 OpenChamber 都通过 `npm install -g` 自更新，所以运行时目录必须长得像
一份正常的 npm 全局安装：

* npm 全局 prefix 是 `/opt/opencode`（`/opt/node/etc/npmrc` 与
  `NPM_CONFIG_PREFIX` 双重保证），包在 `lib/node_modules`，可执行文件在 `bin`。
* `@opencode/cli/bin/opencode.exe` 必须是**真实文件**（构建时把平台包里的二进制
  移到这里，平台包里的名字改为相对符号链接，只保留一份，不额外占空间）。
  `opencode upgrade` 从可执行文件的真实路径推断安装方式；若它是指向
  `@opencode/cli-linux-arm64` 的符号链接，会报
  `Could not detect the installation method`。proot 的 `--link2symlink` 会把
  `npm install -g` 时 postinstall 创建的硬链接变成符号链接，因此
  `/opt/opencode/bin/npm` 是一个包装脚本：安装 `@opencode/cli` 时加上
  `--ignore-scripts`，再把 `@opencode/cli-linux-arm64` 里的真实二进制重命名到
  `bin/opencode.exe`（平台包里的名字改为指回它的符号链接，只保留一份 270 MB 文件）。
* OpenChamber 以 `--foreground` 运行时默认拒绝网页自更新（要求有 systemd/launchd）。
  guest 没有 systemd，因此 `oc-runtime` 设置 `INVOCATION_ID`，并提供
  `systemd-run`/`systemctl` 垫片：`systemd-run` 把更新脚本排到
  `/run/openchamber/update-request.sh`，`oc-runtime` 的监督循环在旧服务仍在线时
  执行 `npm install -g`，完成后停掉旧服务并启动新版本（脚本里的 `systemctl restart`
  由垫片接受）。这样更新期间 proot 的根进程始终存活
  （proot 带 `--kill-on-exit`，根进程一退所有子进程都会被清理），WebView 也只需要
  熬过一次短暂重启。
* 监督循环同时负责普通崩溃后的重启。

裁剪策略：只保留 `linux-arm64`（glibc）一份 CLI；删除 musl / windows / darwin 变体、
`@types`、`.map`、npm 包的 `test`/`tests`/`__tests__`、Python 自带的回归测试、
文档、apt 缓存、`dpkg` 文件清单；保留许可证与 copyright。

### 4.1 没有 chroot 时如何装包

构建机是嵌套容器，`chroot` 返回 0 但不会切换根（会落到宿主 `/`，危险）。因此
`build-runtime.sh` 不调用 chroot，而是：

1. `apt-get -o Dir::State::status=<rootfs>/var/lib/dpkg/status -o Dir::Cache=... update`，
   软件源固定到 `snapshot.ubuntu.com` 的日期快照（`UBUNTU_SNAPSHOT`），避免在线
   archive 让同一份代码装出不同版本的包，
2. `apt-get install --download-only`：依赖解析基于 **guest 的** dpkg status，
3. `dpkg-deb --extract` 把每个 `.deb` 展开进 rootfs，
4. `ldconfig -r <rootfs>` 重建 `ld.so.cache`，
5. 手动重建 `ca-certificates.crt`（即 `update-ca-certificates` 的唯一实质产出）。

打包时 `tar` 用 `--sort=name --mtime=@0 --owner=0 --group=0` 固定元数据，`xz` 固定
`-T1`，所以同一套 Ubuntu 24.04 arm64 工具链上的重复构建应得到相同的 sha256；
宿主 `xz`/`ldconfig` 版本不同仍可能改变字节。

`scripts/check-runtime.sh` 会遍历 rootfs 里 900+ 个 ELF，确认每个 `DT_NEEDED`
都能在 rootfs 内找到，并跑 `node/git/rg` 冒烟测试。

CA 证书包里有一个非 ASCII 文件名（匈牙利 NetLock 根证书）。Android 的文件系统编码
固定是 UTF-8，`TarExtractor` 能正常写出；它只在 JVM 宿主（`sun.jnu.encoding=ASCII`）
上会触发 `InvalidPathException`，此时条目被跳过而不是让整次解压失败——这是防御性行为，
真机上不会发生。

### 4.2 不用 Gradle 打 APK

`aapt2` 只有 x86_64 构建，arm64 构建机上跑不了 Android Gradle Plugin，但 AOSP 的
`aapt`（Ubuntu 的 `aapt` 包）可以。`scripts/build-apk.sh` 用它们串出等价流程：

```
aapt -m            -> R.java + resources.arsc
javac              -> R/BuildConfig
kotlinc            -> app classes（JVM 17）
d8 (R8 jar)        -> classes.dex（含 kotlin-stdlib、commons-compress、xz）
aapt -A assets     -> APK（-0 .xz 原样存放运行时）
zip                -> 补 classes.dex 与 lib/arm64-v8a/*.so
zipalign -p 4 / apksigner
```

注意两个坑：

* `commons-compress ≥ 1.26` 依赖 `commons-io`，Android 上不会自动带上；
  本项目固定在 **1.25.0**（自包含）。症状是启动即崩：
  `Failed resolution of: Lorg/apache/commons/io/input/CountingInputStream`。
  `build-apk.sh` 在打包后会检查 `classes.dex` 里是否出现 `Lorg/apache/commons/io`，
  出现就构建失败。升级前请运行 `scripts/check-extractor.sh`（`build-apk.sh` 也会
  自动执行）确认解压器的包含性规则没有回退。
* `aapt` 仍要求 `AndroidManifest.xml` 里有 `package=`，而 AGP 8 不允许源码里写。
  `build-apk.sh` 只在临时副本里注入 `<manifest package="dev.opencode.mobile">`。
* 运行时归档是确定性打包的，但 APK 本身仍会受 zip 条目时间戳与签名影响，**不保证
  逐字节可复现**；发布时以构建产物和 `SHA256SUMS` 为准即可。

## 5. 存储与后台权限

### 5.1 手机存储

targetSdk 固定 28，因此 Android 10+ 上仍走**旧版存储模型**：只要拿到
`READ_EXTERNAL_STORAGE` + `WRITE_EXTERNAL_STORAGE`，普通文件路径
（`/storage/emulated/0/...`）就可用，不需要 SAF，也不需要 `MANAGE_EXTERNAL_STORAGE`
（后者从 API 30 起才有意义）。

启动流程：

1. `MainActivity` 判断 `StorageAccess.hasPermission()`；
2. 未授权且没问过 → 弹说明框 → `requestPermissions(...)`；
   用户拒绝 → 弹「去设置」，或「继续使用」（无 `/sdcard`）；
3. `ProotLauncher.command()` 里若 `StorageAccess.sharedStorage(context)` 非空，
   追加 `-b /storage/emulated/0:/root/storage`，并创建 `files/home/storage` 挂载点；
   未授权时不创建该目录，避免 guest 里出现一个空的 `/sdcard`；
4. guest 入口 `oc-runtime` 检测到 `/root/storage` 后建软链：
   `/sdcard` → `/root/storage`、`/storage/emulated/0` → `/root/storage`；
5. `onResume` 比较 `storageExpected()` 与 `prefs.storageMounted`，权限中途变化时
   `RuntimeService.restart()`，让挂载与系统状态保持一致。

无法访问的是别的 App 的 `Android/data`、`Android/obb`：即使 targetSdk 28，
Android 11+ 也禁止直接遍历，这是系统限制，不做绕过。

### 5.2 后台运行与网络

* `FOREGROUND_SERVICE` + `START_STICKY`：服务被系统杀掉后会被重建；
* 常驻通知带「停止」按钮，避免用户无法结束 node 进程；
* 未加入电池优化白名单时，`MainActivity` 用
  `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（`package:` URI）申请；
  部分 ROM 没有该 Activity，回退到 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`；
* 国产 ROM 的「自启动 / 后台弹出界面 / 省电策略」需要用户手动放行，App 无法申请。

运行时存活期间 `RuntimeService` 额外持有两把锁，并跟随网络变化：

| 措施 | 作用 |
| --- | --- |
| `PARTIAL_WAKE_LOCK`（`dev.opencode.mobile:runtime`） | 息屏后 CPU 不被挂起，模型流式响应和 agent 循环继续跑 |
| `WifiLock(WIFI_MODE_FULL_HIGH_PERF)` | 屏幕关闭时 Wi-Fi 不进入省电态，避免长连接被挂断 |
| `registerDefaultNetworkCallback` → `RuntimeInstaller.refreshNetwork()` | Wi-Fi 与蜂窝切换的瞬间把新的 DNS 写进 guest 的 `/etc/resolv.conf`，下一个请求就能解析 |
| `resolv.conf` 原子替换 + 过滤 `fe80::…%wlan0` | glibc 每次查询都会读这个文件；带 zone 的链路本地地址在 proot 里不可用，写入会导致解析失败 |

锁随服务创建/销毁成对获取释放，`ACTION_RESTART` 期间不会泄漏引用计数。

### 5.3 数据持久化：`/root` 不在 rootfs 里

rootfs 是**可丢弃**的：`.ready` 里的版本号与 APK 内的 `runtime-version.txt` 不一致时，
`RuntimeInstaller.ensure()` 会把整个 `runtime/rootfs` 删掉重新解压。如果用户数据还留在
rootfs 的 `/root` 下，升级应用就会「数据全没了」。

所以 guest 的 `/root` 被移到了 `files/home`，启动时由 `ProotLauncher` 绑定：
`-b files/home:/root`。proot 的绑定按顺序生效、后写的优先，因此后面三条依旧落在它里面：

```
-b files/home:/root
-b files/workspace:/root/workspace
-b /storage/emulated/0:/root/storage
-b <用户目录>:/root/disks/<名称>
```

持久化的内容：`~/.local/share/opencode`（会话、凭据）、`~/.config/opencode`、
`~/.cache`、shell 历史、`/root` 下的其它文件。工作区本来就在 `files/workspace`。

迁移与播种：

| 场景 | 行为 |
| --- | --- |
| 全新安装 | 解压后把镜像里 `/root` 的 dotfiles 合并进 `files/home`（不覆盖已有文件） |
| 从「数据在 rootfs 里」的旧版本升级 | 删除 rootfs **之前**先合并旧 `/root` 到 `files/home`，完成后写 `files/home/.oc-home-migrated` |
| 后续每次启动 | 有标记则跳过合并，避免重复遍历大目录 |

`mergeInto()` 是递归合并：目录对齐、文件只在目标不存在时复制，所以迁移中途失败也能下次续上。

### 5.4 签名与覆盖安装

Android 只允许同签名的 APK 覆盖安装。签名不同会直接失败，唯一出路是卸载重装，
而卸载会删除 `files/`，**数据就真的丢了**。因此：

* `scripts/build-apk.sh` 使用仓库级的 `signing/debug.keystore`（不在 `build/` 里，
  `rm -rf build` 不会换密钥）；密钥缺失时脚本直接失败，只有显式 `ALLOW_NEW_KEY=1`
  才会生成新密钥；
* `signing/` 已加入 `.gitignore`，请离线加密备份；不要在构建机之间换密钥，也不要在发布时换。

## 6. 启动顺序

1. `MainActivity.onCreate` → 权限流程 → `RuntimeService.start()`；
2. 服务 `startForeground`，进入 `INSTALLING`；
3. `RuntimeInstaller.ensure()`：
   * 保证 `files/home` 与挂载点存在，必要时一次性迁移旧 rootfs 里的 `/root`（见 5.3）；
   * 已存在 `.ready` 且内容等于 `assets/runtime-version.txt`（sha256）→ 跳过；
   * 否则流式解压 assets（xz 解压 + tar 提取，路径穿越校验、软/硬链接支持；绝对
     软链接会改写成 rootfs 内的相对链接，清理旧 rootfs 时也不跟随链接）；
   * 用 `ConnectivityManager` 里真实的 DNS 写 `etc/resolv.conf`（每次启动都刷新，
     切换 Wi-Fi/移动网络后 DNS 会变）；
4. 端口若已被占用：先 `GET /health` 判断是不是自己（响应里有 `openchamberVersion`）。
   只有恰好一个遗留 proot 时才复用它并启动存活监控；有多个遗留进程时无法确定谁在
   服务该端口，于是全部结束并换端口重新启动。监控绑定启动代际与端口，重启换端口后
   旧监控自动退出，不会把新实例误报为“已停止”；
5. `ProotLauncher` 启动 proot，`/usr/local/bin/oc-runtime` 执行
   `openchamber serve --foreground --host 127.0.0.1 --port <port>`，UI 密码通过
   `OPENCHAMBER_UI_PASSWORD` 环境变量传入，不出现在命令行；
6. 服务轮询 `127.0.0.1:<port>`，通了就进入 `READY`；
7. Activity 收到 `READY` → 后台线程 `POST /auth/session`，把 `Set-Cookie` 写进
   `CookieManager`（在 UI 线程），再 `loadUrl`；
8. WebView 显示 OpenChamber，终端/文件/会话全部走同一条回环连接。

## 7. 悬浮菜单、应用更新、磁盘映射与退出确认

### 7.1 悬浮菜单

`FloatingMenu` 是加在 Activity 根 `FrameLayout` 里的普通 View，不是系统悬浮窗，
因此**不需要** `SYSTEM_ALERT_WINDOW`，也不会在切换 App 后残留。

* 拖动：`OnTouchListener` 记录 `rawX/rawY`，按位移改 `translationX/Y`；
* 吸边：松手后按球心在屏幕左/右半区，动画到 `-0.45×宽` 或 `屏宽 - 0.55×宽`，透明度降到 0.55；
* 展开：点按时先滑回屏内，再显示菜单；同时插入一层透明 scrim 回收外部点击；
* 位置：菜单按球体在左/右半区决定出现在另一侧，并 clamp 在安全边距内；
* 窗口尺寸变化（输入法、分屏）时 `addOnLayoutChangeListener` 重新 clamp，菜单跟随移动。

菜单项：终端、系统监控、检查更新、磁盘映射、权限、查看日志（读
`files/logs/runtime.log` 末尾 40 000 字符）、重新加载页面、重启运行时、退出。

调试终端（`TerminalPanel`）与 Web UI 完全独立：

* 运行环境模式用 `ProotLauncher.shellCommand()` 启动一次
  `proot … /bin/bash -lc '<命令>'`，命令结尾追加 `$PWD` / 退出码标记，面板据此保留
  `cd` 状态；
* 运行时尚未就绪时退到 `/system/bin/sh`，可在 Web UI 启动前检查文件、查看日志；
* 每次只执行一条命令，可停止；终止调试 proot 时 `--kill-on-exit` 会带走 guest 子进程。
* `RuntimeService.isRuntimeProcess()` 只把命令行里同时出现 rootfs 路径和
  `/usr/local/bin/oc-runtime` 的 proot 当作运行时孤儿，避免重启时误杀调试终端。

### 7.2 应用更新

更新检查只读取 GitHub 的 `releases/latest`，不经过任何中转服务：

* 自动检查在 Web UI 首次绘制后 1.5 s 触发，24 小时内最多一次；失败不提示，
  `Prefs.updateCheckedAt` 也只在成功响应后写入，下次启动还能重试；
* 手动「检查更新」不受 24 小时和「稍后」限制，但同样走后台线程；
* 版本比较使用语义化版本，不能直接按字符串比较；`UpdateChecker` 同时读取
  Release 资产里的 APK 和 `SHA256SUMS`（优先用 GitHub 的 asset digest）；
* 只提示 `versionName` 更高的版本，不自动下载、不自动安装。

下载与断线重连交给系统 `DownloadManager`：

* 目标文件是 App 专属外部目录（`getExternalFilesDir(DIRECTORY_DOWNLOADS)`），
  不需要存储权限，也不会进入公共下载目录；
* `DownloadManager` 负责后台继续、HTTP Range 续传、等待网络和通知栏进度；
  `UpdatePanel` 每 700 ms 查询一次 `downloadId`，关闭卡片不会取消任务；
* `Prefs` 保存 `downloadId`、版本、URL、文件路径、大小和 SHA-256，进程被杀后
  重新打开面板仍能恢复；
* 移动网络先确认，Wi-Fi 直接下载；开始前用 `StatFs` 检查剩余空间；
* 取消下载会同时 `remove(downloadId)` 并删除半成品文件。

安装前由 `UpdateInstaller` 做三重校验：

1. 文件存在且 SHA-256 与 Release 发布值一致（没有 SHA-256 时至少保留后两项）；
2. `getPackageArchiveInfo()` 读出的包名必须是 `dev.opencode.mobile`，签名必须与
   已安装应用一致，避免下载到别的包或换签名包；
3. 安装包的 `versionCode` 必须大于当前版本，禁止降级。

校验通过后用私有 `UpdateFileProvider` 的内容 URI 启动 `ACTION_VIEW`，并加
`FLAG_GRANT_READ_URI_PERMISSION`。这里不使用 `DownloadManager` 返回的 URI：
App 专属外部目录可能得到 `file://`，Android 7+ 会抛 `FileUriExposedException`。
未授权「安装未知应用」时
跳转 `ACTION_MANAGE_UNKNOWN_APP_SOURCES`，用 `Prefs.updateAwaitingInstall`
标记待安装状态；返回后只有权限真的授予才继续，避免在设置页和 App 之间循环。

`AndroidManifest.xml` 因此新增 `REQUEST_INSTALL_PACKAGES`。它只允许本应用发起
系统安装器，不改变 targetSdk 28 的存储与执行策略。

### 7.3 磁盘映射

数据模型 `DiskMount(name, hostPath)`，guest 路径固定为 `/root/disks/<name>`，
名称限制 `[A-Za-z0-9._-]{1,32}`（会进入 proot 命令行）。持久化在
SharedPreferences `mounts`（JSON 数组）。

选择目录用 `ACTION_OPEN_DOCUMENT_TREE`，再用
`DocumentsContract.getTreeDocumentId()` 还原真实路径：

| tree document id | 还原 |
| --- | --- |
| `primary:Download/foo` | `/storage/emulated/0/Download/foo` |
| `home:` | `/storage/emulated/0` |
| `<UUID>:bar` | `/storage/<UUID>/bar` |

`ProotLauncher.command()` 启动前为每个映射在 rootfs 里 `mkdir /root/disks/<name>`，
然后追加 `-b <hostPath>:/root/disks/<name>`。映射变化后需要重启运行时才生效，
所以添加/移除后会弹出「立即重启 / 稍后」。

之所以不直接挂 SAF URI：proot 只接受真实文件系统路径。targetSdk 28 走旧版存储模型，
拿到 `READ/WRITE_EXTERNAL_STORAGE` 后这些路径可以直接访问。

### 7.4 退出确认

`onBackPressed()` 的顺序是：先关更新/监控/终端面板 → 再收菜单 →
`webView.goBack()` → 最后弹确认框：

* **后台运行并退出**：`finishAndRemoveTask()`，服务与 proot 继续跑（`START_STICKY`）；
* **停止并退出**：`RuntimeService.stop()` 后 `finishAndRemoveTask()`，正在执行的命令会中断。

### 7.5 权限面板

菜单 →「权限」逐项显示状态并提供入口：存储（`READ/WRITE_EXTERNAL_STORAGE`）、
电池优化（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）、通知
（Android 13+ 的 `POST_NOTIFICATIONS`，用字符串常量判断以兼容 API 28 编译）。

## 8. 输入法闪烁：根因与取舍

参考应用的注入脚本（反编译可见 `__xermesSyncZoom`）大致是：

```js
window.addEventListener('resize', sync);
visualViewport.addEventListener('resize', sync);
function sync() {
  shell.style.height = visualViewport.height + 'px';
  const compact = visualViewport.height < 360;   // 无迟滞
  shell.dataset.compactKeyboard = compact;
  term.options.fontSize = compact ? 10 : 12;     // 改字号
}
```

问题：

* `resize` 与 `visualViewport.resize` 同时触发，一次键盘动画回调十几次；
* 回调写容器高度 → 触发 `ResizeObserver` → xterm `fit()` → `onResize` → PTY resize
  → 布局再变 → 再次 `resize`，形成闭环；
* 阈值 360 无迟滞，键盘高度在临界点抖动时反复切换 compact；
* 改 `fontSize` 会让 `fit()` 重新计算行列数，进一步放大抖动。

本项目的处理：

* 宿主**完全不注入**布局/字号脚本；
* `android:windowSoftInputMode="adjustResize"`，让系统负责缩小 WebView；
* OpenChamber 2.8.2 内部已经处理 `visualViewport`、`--oc-keyboard-inset` 与
  `.oc-keyboard-open`，且 `dist` 中没有把高度反写进容器；
* 终端 `fit()` 只在真实尺寸变化时跑一次，没有回调环。

### 8.1 黑屏 / 跳屏：六个宿主侧原因

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 启动后整块黑屏，几秒到几十秒后才出现界面 | 宿主在 `onPageCommitVisible` 就撤掉启动遮罩，而 Web 端自己的 `#initial-loading` 是一个**空的深色块**（`dist/index.html` 里只有 `<div id="initial-loading"></div>` 和 `background: #151313`），React 挂载前就是一块近黑色页面 | 遮罩改为等页面**真正画出内容**（离开加载态且有文字/图像，或 React 根节点已挂载）才撤；`about:blank` 与非运行时文档不再触发撤遮罩；60 秒未绘制显示超时与重试 |
| 一直停在加载页，60 秒后显示「界面加载超时」 | 注入语音兼容层时给只有 `frame-ancestors` 的 CSP 补了一条新的 `script-src 'nonce-…'`；原策略本来不限制脚本，补完后 UI 自己的外部模块脚本全部被拦截，React 永远不会挂载 | 只给已有的 `script-src` / `script-src-elem` / `default-src` 追加 nonce；没有脚本指令的策略保持原样 |
| 整块页面变黑，只能杀进程 | WebView 的渲染进程是独立进程，内存压力下会被系统回收；不处理 `onRenderProcessGone` 时视图会永久停留在黑屏 | 重建 WebView 并重新登录加载 |
| 页面白/黑闪一下、滚动位置丢失 | 旋转、字体大小、分屏等配置变化触发 Activity 重建，WebView 被销毁重载 | `configChanges` 补齐 `smallestScreenSize / density / fontScale / keyboard / navigation` |
| 从后台回来、或授权存储后整屏变黑 | 运行时重启时 `RuntimeState` 会重新发 `INSTALLING/STARTING`，旧逻辑每次都盖上全屏黑色遮罩；同时 `onResume` 用「存储是否已挂载」判断是否重启，卷在媒体扫描/开机阶段会抖动，导致反复重启 | 页面显示过后不再盖遮罩（改为静默重启并在 `READY` 时重载）；权限判断只看授权状态 |
| 点某些链接后整页变黑，按返回键才恢复 | 链接把 WebView 导航到一个不属于 UI 的文档（裸 `/api/...`、下载 URL、服务端返回空壳的路径），页面没有 `#root` 内容，只剩宿主黑色背景 | `onPageFinished` 后 4 s 探测 DOM（`#root` 子节点、splash、正文长度、`img/video/canvas`）；判定为空文档时自动 `goBack()`，空壳则 `reload()` 一次（60 s 冷却） |

诊断：每次主文档导航和探测结果都会打到 logcat 标签 `OpenCodeMobile`
（`adb logcat -s OpenCodeMobile`），能直接看到黑屏时停在哪个 URL；首屏还会记录
`first paint at <url> (text=… media=… mounted=…)`，60 秒仍未绘制则记录
`runtime UI never painted`，用来区分「文档没提交」和「文档提交了但 React 没画出内容」。

另外：`WebView` 与窗口背景都固定为黑色（`setBackgroundColor(Color.BLACK)`、主题 `windowBackground`），
避免首帧/换页时闪白；`onReceivedError` 对主文档做 5 次退避重试，服务重启期间
不会停在错误页。

如果将来需要宿主侧介入（例如自定义工具栏），规则是：

1. 用 `requestAnimationFrame` 合并回调，一帧最多处理一次；
2. 只监听 `visualViewport.resize` 和 `orientationchange`，不要同时监听 `window.resize`；
3. compact 判定要有迟滞（例如 < 340 进入、> 380 退出）；
4. 回调里**不要**改 `term.options.fontSize`；
5. 不要用 `visualViewport.height` 反写容器高度（系统已经改了）；
6. PTY resize 去抖 250–300 ms。

## 9. 真机自检清单

首次上机按顺序确认（`adb logcat -s OpenCodeMobile` 或 `adb shell run-as dev.opencode.mobile`）：

- [ ] 安装后 `jniLibs` 是否落地：`ls files/../../lib/arm64`（`nativeLibraryDir`）
- [ ] `files/runtime/.ready` 是否生成，`files/runtime/rootfs/usr/local/bin/oc-runtime` 是否存在
- [ ] `logs/runtime.log` 是否出现 `OpenChamber server listening on 127.0.0.1:<port>`
- [ ] 若报 `proot error: execve(...): No such file or directory`：
      `PROOT_LOADER` 路径错误，或 loader 未随 APK 解压
- [ ] 若报 `permission denied` 执行 `libproot.so`：
      `targetSdk` 被改大，或 `extractNativeLibs` 被关闭
- [ ] 若出现奇怪的 syscall 失败（`ENOSYS` / 直接退出），在 `ProotLauncher.environment`
      里加 `PROOT_NO_SECCOMP=1` 关掉 proot 的 seccomp 加速再试
- [ ] 若卡在 `Starting OpenCode`：检查 `files/workspace` 是否可写、DNS 是否正确
- [ ] guest 终端里 `git --version`、`rg --version`、`python3 --version` 都能跑
      （缺 `git` 会让 opencode 的快照/差异功能退化）
- [ ] `curl -I https://api.github.com` 返回 200（验证 `ca-certificates.crt` 生效）
- [ ] 悬浮球可拖动，松手吸边并半隐藏；点按展开菜单
- [ ] 菜单 →「检查更新」能返回「已是最新版本」，断网时只提示检查失败
- [ ] 下载更新时关闭面板，通知栏继续下载；重新打开面板能恢复进度
- [ ] 下载完成后 SHA-256 / 签名 / `versionCode` 校验失败会删除安装包并提示
- [ ] 添加一个目录映射并重启运行时后，guest 里 `/root/disks/<名称>` 能看到文件
- [ ] 返回键回到底时弹「退出 OpenCode Mobile？」，两个选项行为符合预期
- [ ] 覆盖安装新版 APK 后，之前的 OpenCode 会话、登录凭据仍在
- [ ] 首次启动出现「允许访问手机存储」与「允许后台运行」两个对话框
- [ ] 授权存储后，guest 终端里 `ls /sdcard` 能看到手机文件；`touch /sdcard/x` 成功
- [ ] 撤销存储权限再回到 App，运行时会自动重启且 `/sdcard` 为空
- [ ] 系统设置里本应用处于「不限制电池 / 已忽略电池优化」
- [ ] 打开 OpenChamber 终端不应出现 `groups: cannot find name for group ID …`
- [ ] 横屏弹出输入法，右侧终端不应跳动；若跳动，先确认没有额外的注入脚本

## 10. 真机已知问题与对策

| 现象 | 原因 | 对策 |
| --- | --- | --- |
| 后台约 10–20 分钟后运行时被杀 | Android 12+ 的 phantom process killer 会清理 App 的子进程 | 尽量保持前台服务通知可见；必要时 `adb shell settings put global settings_enable_monitor_phantom_procs false`（部分 ROM 用 `device_config put activity_manager max_phantom_processes 2147483647`） |
| 某些 ROM 上 proot 直接 `Operation not permitted` | 内核禁用了 `ptrace`（部分加固 ROM / 厂商安全中心） | 关闭厂商「应用沙箱/内核加固」，或换用支持 ptrace 的 ROM；这是 proot 的硬前提 |
| 首次启动解压很慢 | Java 版 xz 单线程解码 + 手机闪存 | 属正常，解压一次即可；进度按已读取的压缩字节计算（拿不到资产长度时退回条目计数） |
| 终端里 `git` 报找不到 CA | `ca-certificates.crt` 缺失（自定义构建时） | 重新跑 `scripts/check-runtime.sh` |
| 打开后整块黑屏，重开 App 才恢复 | WebView 渲染进程被内存压力杀掉 | 现已自动重建 WebView 并重新加载；若仍频繁，说明整机内存紧张，减少同时运行的应用 |
| 旋转/分屏/改字号后页面重载、滚动位置丢失 | Activity 因配置变化重建 | `configChanges` 已覆盖常见配置，不再重建 |
| 聊天回复中断，报 `Connection lost while reading the response: ECONNRESET` | 这是 Bun 的 `fetch` 在**读取模型 API 流式响应**时连接被断开（OpenChamber 的本地回环不受影响）：息屏冻结、Wi-Fi/蜂窝切换、运营商 NAT 超时都会触发 | 运行时现在持有 CPU/Wi-Fi 锁并在网络切换时刷新 DNS；偶发时直接重发一次，持续出现就检查是否被省电策略冻结（见下一行） |
| 升级后会话/登录没了 | 覆盖安装时签名变了，或安装前卸载过 | 用 `signing/debug.keystore` 重新出包，再「卸载重装」只能从备份恢复；以后不要更换密钥 |
| 添加映射后 `/root/disks/xxx` 是空的 | 运行时还在用旧命令行，映射在启动时才会 bind | 菜单 →「重启运行时」；仍为空则确认来源目录不是虚拟位置（点击「添加映射」时会被拦截） |
| 悬浮球挡住内容 | 球停在屏幕中间 | 拖到屏幕左右边缘，松手后会自动半隐藏 |
| 授权存储后 `/sdcard` 仍为空 | `/storage/emulated/0` 未挂载或权限未生效 | App 回到前台会自动重启运行时；仍无效则撤销再授予权限，确认系统里是「文件和媒体」 |
| 息屏一段时间后服务停止 | 电池优化把进程冻结；国产 ROM 还有自启动限制 | 允许忽略电池优化，并在 ROM 的省电/自启动设置里放行 |
| 打开终端打印 `groups: cannot find name for group ID 3003 / 9997 / 2xxxx / 5xxxx / 99909997` | Android 给应用进程附加了 `inet`、`everybody`、`<uid>_cache`、`all_<uid>`、`u999_everybody` 等补充组，proot 原样带进 guest，而 Ubuntu 的 `/etc/bash.bashrc` 会执行 `$(groups)` 做 sudo 提示 | `ProotLauncher` 传 `OPENCODE_MOBILE_APP_UID`，`oc-runtime` 启动前把这些 gid 写进 `/etc/group`（`uid % 100000` 生成 `u0_aNN` / `u0_aNN_cache` / `all_aNN`） |

## 11. 与参考应用的差异

| 维度 | 参考应用 | 本项目 |
| --- | --- | --- |
| 运行时 | 私有 qroot + 在线分层下载 | 开源 proot + 全量内置 |
| 首次启动 | 需要联网下载数百 MB | 离线解压 |
| Pro 门控 | 客户端 `canUseModel` 校验 | 无（也不包含任何商业逻辑） |
| 完整性校验 | PairIP + Play Integrity | 无 |
| 遥测 | Crashlytics | 无 |
| 对外服务 | SSH / 文件服务器 / LAN | 全部关闭，仅回环 |
| 明文流量 | 允许 + 信任用户 CA | 仅 127.0.0.1，不信任用户 CA |
| 终端 | 自带 `com.xermes.terminal` | 用 OpenChamber 自带终端 |
| 输入法处理 | 注入脚本（会振荡） | 不注入，交给 Web UI |
