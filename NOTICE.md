# 第三方组件与许可

本项目在 APK 中随附以下组件。分发 APK 时请保留本文件。

## 运行时（打包在 `assets/runtime-arm64.tar.xz`）

| 组件 | 版本 | 许可 | 源码 |
| --- | --- | --- | --- |
| Ubuntu Base | 24.04.4 (arm64) | Ubuntu 许可（含 GPL/LGPL 等自由软件） | https://cdimage.ubuntu.com/ubuntu-base/ |
| Node.js | v24.23.0 | MIT | https://github.com/nodejs/node |
| OpenCode CLI (`@opencode/cli`) | 2.4.3 | MIT | https://github.com/anomalyco/opencode |
| OpenChamber (`@openchamber/web`) | 2.8.2 | MIT | https://github.com/openchamber |
| 其余 npm 依赖 | 见 `node_modules/*/package.json` | 各自许可（MIT/Apache-2.0/ISC 等） | npm registry |

Ubuntu 根文件系统中的软件按各自的自由软件许可分发。其中 **GPL** 组件有：

| 组件 | 版本 | 许可 | 源码 |
| --- | --- | --- | --- |
| `git`（及 `git-man`、`liberror-perl`） | 2.43.0 | GPL-2.0 | https://github.com/git/git |
| `bash`、`coreutils`、`sed`、`grep`、`tar`、`gzip`、`findutils`、`diffutils` | Ubuntu 24.04 打包版 | GPL-2.0/3.0 | https://archive.ubuntu.com/ubuntu/ （`apt-get source <包名>`） |
| `less`、`nano`、`procps`、`psmisc`、`zip`/`unzip`（Info-ZIP） | 同上 | GPL/LGPL/其它自由许可 | 同上 |
| `python3` | 3.12 | PSF-2.0 | https://www.python.org/ |
| `ripgrep` | 14.1 | MIT / Unlicense | https://github.com/BurntSushi/ripgrep |
| `curl` / `libcurl` | 8.5 | MIT-like (curl) | https://curl.se/ |
| `jq` | 1.7 | MIT | https://github.com/jqlang/jq |
| `make` | 4.3 | GPL-3.0 | https://www.gnu.org/software/make/ |
| `openssh-client` | 9.6 | BSD / 部分 GPL | https://www.openssh.com/ |

这些二进制未经修改，直接取自 Ubuntu noble 归档。分发 APK 时请提供对应源码，或提供
有效期不少于三年的书面要约（GPL-2.0 / GPL-3.0 第 3 条）。APK 内保留了各软件包的
`/usr/share/doc/*/copyright`，以及 `/usr/share/common-licenses/` 下的 GPL/LGPL 等完整
许可文本。

## 原生库（`jniLibs/arm64-v8a`）

| 文件 | 组件 | 版本 | 许可 | 源码 |
| --- | --- | --- | --- | --- |
| `libproot.so`, `libproot-loader.so` | proot | 5.1.107.102（Termux 构建） | **GPL-2.0** | https://github.com/termux/proot |
| `libtalloc.so` | talloc (Samba) | 2.5.0 | LGPL-3.0-or-later | https://git.samba.org/?p=samba.git |
| `libandroid-shmem.so` | libandroid-shmem | 0.7 | BSD-2-Clause | https://github.com/termux/libandroid-shmem |

### GPL-2.0 合规说明

`libproot.so` 与 `libproot-loader.so` 是 **GPLv2** 程序的二进制形式，由
`scripts/fetch-proot.sh` 从 Termux 官方仓库下载后仅做如下修改：

1. 用 `patchelf --replace-needed libtalloc.so.2 libtalloc.so`；
2. 用 `patchelf --set-rpath '$ORIGIN'`；
3. 重命名为 `lib*.so` 以便随 APK 安装。

分发包含这两个文件的 APK 时，你必须同时提供对应的完整源码（含上述修改脚本），
或提供有效期不少于三年的书面要约。源码地址：
<https://github.com/termux/proot>（对应 Termux 打包版本 5.1.107.102）。

## 本项目自身

MIT License。见 `LICENSE`。
