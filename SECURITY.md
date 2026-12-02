# 安全策略

## 报告漏洞

请不要在公开 issue 里披露未修复的安全问题。优先使用 GitHub 的
[私密漏洞报告](https://github.com/siazeyu/opencode-mobile/security/advisories/new)；
如果不可用，请发邮件到仓库维护者（见 GitHub 个人资料），并附上：

- 受影响版本（`v0.1.x`）与设备/Android 版本；
- 复现步骤与影响（能否读取文件、执行代码、提权或泄露凭据）；
- 如果可能，给出最小 PoC。

我会在 7 天内确认收到，并在修复后与你协调披露时间。

## 支持范围

| 版本 | 安全更新 |
| --- | --- |
| 最新 release | ✅ |
| 更早的 release | ❌（请先升级） |

## 威胁模型

这个应用有意在 Android 应用私有目录里运行 Linux 二进制（proot + Ubuntu rootfs），
因此它的安全边界与普通 App 不同：

- **本地优先**：OpenChamber 只监听 `127.0.0.1`，端口随机，密码每次安装随机生成；
- **不可调试的发布包**：官方 APK 为 `android:debuggable="false"`，避免 `run-as` 读取
  UI 密码与模型 API Key；`--debug` 包只用于排障，不要分发；
- **不信任用户 CA**：`network_security_config` 只为本机回环放行明文；
- **运行时归档的包含性**：解压器拒绝 `..` 与越界硬链接，把绝对软链接改写成 rootfs
  内的相对链接；升级时清理旧 rootfs 的遍历不会跟随软链接，避免归档条目删除用户存储；
- **发布版本可升级**：发布工作流要求 `versionCode` 相对上一个 Release 严格递增，
  并核对 APK 与 `version.properties` 一致；
- **targetSdk 28**：这是 proot 能执行私有目录文件的前提，不是疏忽；代价是无法上架
  Google Play，并且新系统的部分存储/后台限制会更宽松；
- **信任边界**：一旦攻击者已经能在设备上执行任意代码（root、adb 调试、恶意无障碍服务），
  应用内的隔离不再成立。本应用不承诺抵御已提权的本地攻击者。

## 凭据与签名

- 模型 API Key、会话与工作区保存在 `files/home`，不会上传到本项目；
- 官方签名密钥不随仓库分发。丢失签名密钥会导致所有已安装用户无法覆盖升级，
  只能卸载重装（会删除全部应用数据）。请维护者离线加密备份 `signing/debug.keystore`；
- 构建脚本在密钥缺失时默认失败，只有显式 `ALLOW_NEW_KEY=1` 才生成新密钥。

## 依赖与供应链

- 运行时依赖树由 `scripts/runtime/package-lock.json` 固定，使用 `npm ci` 构建；
- Android 构建工具（Kotlin、R8、platform zip、commons-compress、xz）在下载时校验 SHA256；
- Ubuntu Base 与 Node.js 的压缩包同样固定 SHA256；
- 发现依赖漏洞时，请同时说明它是否真的进入 APK（很多 npm 包只包含类型声明或文档）。
