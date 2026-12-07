# AstrBot for Android · SnowLuma 适配更新版

<p>
  <a href="https://github.com/hong7jun/astrbot-for-android-snowluma-new/releases/tag/v1.3.0-snowluma-11"><img src="https://img.shields.io/badge/Release-v1.3.0--snowluma--11-3867FF?style=flat-square" alt="Release v1.3.0-snowluma-11" /></a>
  <img src="https://img.shields.io/badge/Linux_QQ-3.2.36--55123-12B7F5?style=flat-square" alt="Linux QQ 3.2.36-55123" />
  <img src="https://img.shields.io/badge/SnowLuma-v2.4.2-0A7E8C?style=flat-square" alt="SnowLuma v2.4.2" />
  <img src="https://img.shields.io/badge/Android-8.0%2B_ARM64-3DDC84?style=flat-square" alt="Android 8.0+ ARM64" />
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-18A978?style=flat-square" alt="MIT License" /></a>
</p>

## 项目说明与参考来源

本仓库是基于以下开源项目制作的**新版 QQ / SnowLuma 适配维护分支**：

- **原 SnowLuma 集成分支**：[HZP-BT/astrbot-for-android-snowluma](https://github.com/HZP-BT/astrbot-for-android-snowluma)
- **上游核心底座**：[JunWan666/astrbot-for-android](https://github.com/JunWan666/astrbot-for-android)

> 本仓库仅记录与维护**本次新版适配改动**。完整的应用功能介绍、界面预览、架构图与通用使用教程，请直接参考原项目仓库或本仓库内的 [docs/使用指南.md](./docs/使用指南.md) 与 [docs/SnowLuma扩展.md](./docs/SnowLuma扩展.md)。

---

## 本分支更新了什么

原分支锁定的 Linux QQ `3.2.34-53644` 与 SnowLuma `v2.2.1` 上游下载链接均已失效（404），且新版 SnowLuma `v2.4.2` 在无 Root Android 14 的 PRoot 环境下存在底层系统调用与 `/proc` 兼容问题。本分支完成了以下适配并已在 **Android 14 无 Root 平板 PRoot** 实测打通 OneBot 消息收发：

### 1. 适配新版 Linux QQ 与 SnowLuma
- 默认目标版本升级为 **Linux QQ `3.2.36-55123`（ARM64）** + **SnowLuma `v2.4.2`（ARM64）**。
- 解除旧版对固定 SHA-256 的 UI 锁死，支持识别离线自定义版本（`customOffline`），不再出现“已安装但按钮仍灰掉 / 显示安装未完成”的问题。

### 2. 修复 Android 14 PRoot 底层兼容（`guest_compat.c`）
- **拦截同进程 `process_vm_readv`**：SnowLuma `v2.4.2` 原生 Hook 依赖 `process_vm_readv` 扫描进程内存，在 Android 14 非 Root 环境下会被 seccomp 拦截。垫片改为在同进程读取时通过线程局部 `pipe2` 执行内核安全拷贝（无效地址返回 `EFAULT` 且不触发 `SIGSEGV`）。
- **修复 `/proc/<pid>/environ` 读取异常**：在进程构造阶段将环境变量原子落盘至 `/manager/extensions/desktop/processes/environ/<pid>.env`；读取 `/proc/<pid>/environ` 时，无论遇到 `EACCES`/`EPERM` 还是被 PRoot 返回全零 `\0` 字节，均透明切换为预清零快照，彻底解决 60 秒首次连接超时与账号识别失败。
- **统一运行时目录**：在 `qq.sh` 与 `start.sh` 显式对齐 `SNOWLUMA_HOOK_RUNTIME_DIR=/manager/extensions/desktop/qq-runtime`。

### 3. 三级安装链路（离线优先 / 本地接管 / GitHub 源回退）
在 App 内点击「安装原版 QQ」或「安装 SnowLuma」时，按以下顺序自动处理：
1. **离线包优先**：自动扫描 `/android-share/`（宿主路径 `/sdcard/Android/data/io.astrbot.android/files/shared/`）中的 `.deb` / `.tar.gz` 并校验安装；
2. **本地已装接管**：若共享目录未放离线包，但容器内已有通过依赖自检的 QQ 或 SnowLuma 程序目录，自动补齐状态标记直接接管，无需重复下载；
3. **本仓 Release 在线下载**：从 [本仓库 Release (`v1.3.0-snowluma-11`)](https://github.com/hong7jun/astrbot-for-android-snowluma-new/releases/tag/v1.3.0-snowluma-11) 拉取，已开启 HTTP 302 重定向，直连失败时依次自动尝试 `ghfast.top` 与 `gh-proxy.com` 镜像。

### 4. `v1.3.0-snowluma-11` 稳定性、保活与诊断增强
- **根治 SnowLuma 退出时的 `write EPIPE` 日志风暴**：新增 Node 预加载管道守卫（`pipe-guard.cjs`，由 `start.sh` 自动注入），在 `stdout`/`stderr` 管道断开后静默控制台输出，彻底阻断 `EPIPE → uncaughtException → log.error` 的自激刷屏循环；`SnowLumaEngine` 的 `start`/`stop`/`close` 增加 `Mutex` 串行保护、调用源与退出码 UTC 日志，以及连续 EPIPE 输出限流兜底；修正重启与切回 NapCat 时的停止顺序。
- **增强息屏 Wi-Fi 保活**：`RuntimeService` 随 `PARTIAL_WAKE_LOCK` 一并持有 `WifiLock`（Android 10+ 低延迟模式），并在服务销毁时安全释放。
- **强化 QQ 掉线诊断与日志留存**：QQ 启动链退出时同步记录 UTC 时间、会话 ID、退出码与电源/网络状态；诊断包新增 UTC 时间戳、时区、`desktop`/`snowluma` 状态、`machine-id` SHA-256 哈希、目录元数据以及脱敏尾日志（`snowluma-program.log`、`qq-launcher.log`、`qq-updater.log`）；日志自动清理扩展至 SnowLuma 程序日志与独立 QQ 的 `.qqxlog`。

---

## 快速使用

1. 前往 [Releases](https://github.com/hong7jun/astrbot-for-android-snowluma-new/releases/tag/v1.3.0-snowluma-11) 下载 `AstrBot-for-Android-v1.3.0-snowluma-11-arm64-v8a.apk`（SHA-256：`98c4dfa84a3314822a52b0a9ac04ce5a8e9f527872b50e9f19c37a6e59386061`）。
2. **升级与迁移注意**：
   - 已安装本仓库 `v1.3.0-snowluma-9` 的用户使用同一签名，**直接覆盖安装即可，无需卸载**，原有 Ubuntu 环境、AstrBot 配置与 QQ 登录态均会保留；
   - 从其他签名旧版迁移时，请先在旧 App 导出**便携备份**（如需保留已登录的 QQ 与 SnowLuma 配置，请一并备份 `qq-home`、`program/config`、`program/data` 及 `/persistent/snowluma`），卸载旧包后再安装本 APK。
3. 初始化 Ubuntu 运行环境后，直接在 App 内依次安装 **Ubuntu 桌面 → 原版 QQ → SnowLuma**：
   - 如网络不便，也可提前把 Release 中的 `linuxqq_3.2.36-55123_arm64.deb` 与 `SnowLuma-v2.4.2-linux-arm64.tar.gz` 放入 `/sdcard/Android/data/io.astrbot.android/files/shared/`，App 会自动走离线安装。
4. 在内置桌面（`127.0.0.1:6081`）扫码登录 QQ，在 SnowLuma 后台（`127.0.0.1:5099`）配置反向 WebSocket 指向 `ws://127.0.0.1:6199/ws` 即可对接 AstrBot。

### Android 14 防后台进程回收（退出码 137）

建议将应用电池优化设为「不限制」，并通过 ADB 或 Shizuku 执行一次以下命令以放宽系统 phantom process 限制：

```bash
adb shell settings put global settings_enable_monitor_phantom_procs false
adb shell device_config set_sync_disabled_for_tests persistent
adb shell device_config put activity_manager max_phantom_processes 2147483647
```

---

## 自行构建

构建完整 APK 需要官方 `v1.3.0` 运行镜像与本地签名配置，详见 [docs/构建指南.md](./docs/构建指南.md) 与 [docs/SnowLuma扩展.md](./docs/SnowLuma扩展.md)：

```bash
./gradlew -PbundledRuntime=true -PappVersionCode=10041 -PappVersionName=1.3.0-snowluma-11 :app:assembleBundledRelease
```

---

## 致谢与许可

- 本项目原创部分沿用 [MIT License](./LICENSE)，所有原有版权与贡献记录完整保留于 [CONTRIBUTORS.md](./CONTRIBUTORS.md) 及 [docs/legal/](./docs/legal/)。
- 衷心感谢上游项目作者 [JunWan666](https://github.com/JunWan666/astrbot-for-android) 与原 SnowLuma 分支作者 [HZP-BT](https://github.com/HZP-BT/astrbot-for-android-snowluma)，以及 AstrBot 与 SnowLuma 项目团队。
- 本项目与腾讯 / QQ 或 SnowLuma 官方无隶属关系，仅供个人学习与技术研究，请遵守相关软件许可协议与当地法律法规。
