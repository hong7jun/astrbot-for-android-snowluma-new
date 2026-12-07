# SnowLuma v2.4.2 扩展：Android / PRoot 适配说明

本分支基于原 SnowLuma 分支继续适配新版环境：

- 原 SnowLuma 分支作者：[HZP-BT/astrbot-for-android-snowluma](https://github.com/HZP-BT/astrbot-for-android-snowluma)
- 上游核心项目：[JunWan666/astrbot-for-android](https://github.com/JunWan666/astrbot-for-android)
- 当前适配仓库：[hong7jun/astrbot-for-android-snowluma-new](https://github.com/hong7jun/astrbot-for-android-snowluma-new)
- 当前标签：[v1.3.0-snowluma-9](https://github.com/hong7jun/astrbot-for-android-snowluma-new/releases/tag/v1.3.0-snowluma-9)

当前锁定 Linux QQ `3.2.36-55123` 与 SnowLuma `v2.4.2`。Android/PRoot 不在
SnowLuma 上游的正式可用性保证范围内；本分支记录的是平板真实设备完成消息往来的
适配组合。

## Route A 验证的兼容修复

SnowLuma 2.4.2 会通过 `process_vm_readv` 读取同进程内存，并读取
`/proc/<pid>/environ` 查找运行目录。Android 14 的 PRoot/seccomp 行为使这两个
接口不能按普通 Linux 处理。

- `process_vm_readv` 使用线程本地 pipe shim。有效读取经过内核 pipe 完成；
  无效地址返回 `EFAULT`，不调用被 seccomp 拦截的
  `SYS_process_vm_readv`。
- `guest-compat` 在目标进程构造阶段把完整 environ 保存到
  `/manager/extensions/desktop/processes/environ/<pid>.env`。
- `open("/proc/<pid>/environ", O_RDONLY)` 无论返回 `EACCES`/`EPERM`，还是
  成功打开但随后读到全 `\0`，都会优先返回预清零快照。死亡 PID 仍返回
  `ENOENT`。
- QQ 与 SnowLuma 都设置
  `SNOWLUMA_HOOK_RUNTIME_DIR=/manager/extensions/desktop/qq-runtime`，使
  `mojo.<pid>.control.sock` 与 hook 使用同一运行目录。

平板 Route A 已确认 `processes/environ/<pid>.env` 正确包含 `HOME`、
`XDG_RUNTIME_DIR` 和 `SNOWLUMA_HOOK_RUNTIME_DIR`，消息链路端到端成功。

## 三级安装

QQ 与 SnowLuma 都按以下顺序安装：

1. `/android-share` 离线归档。匹配固定 SHA 的包优先，非固定但显式允许的
   自定义包会记录真实 SHA 和 `customOffline`。
2. 接管已安装的本地程序。QQ 校验 `opt/QQ/qq`、`package.json`、`ldd` 和
   NapCat 隔离条件；SnowLuma 校验 `node`、`index.mjs`、原生 hook 和 Node
   启动检查。成功后写入 `adoptedLocal: true`。
3. 从 GitHub Release 下载。GitHub 302 自动跟随；依次尝试原地址、
   `https://ghfast.top/<原地址>`、`https://gh-proxy.com/<原地址>`。

当前 Release 固定为：

```text
https://github.com/hong7jun/astrbot-for-android-snowluma-new/releases/tag/v1.3.0-snowluma-9
```

设备共享目录：

```text
Android: /sdcard/Android/data/io.astrbot.android/files/shared/
Linux:   /android-share/
```

离线文件：

```text
linuxqq_3.2.36-55123_arm64.deb
SnowLuma-v2.4.2-linux-arm64.tar.gz
```

固定摘要：

```text
QQ       9cb27974987d012d4997f7f86c5dabae0e8393f309c3171913a4eb815f771b25
SnowLuma c4bcff22828fb465d6fbd8caa375e82432fd3af684b297c43f2c428a2de2200c
```

## 使用流程

1. 安装 APK，完成 Ubuntu bootstrap。
2. 在桌面扩展安装依赖。
3. 在原版 QQ 页面安装 QQ。已有可用本地安装时可直接点安装以接管。
4. 在 SnowLuma 页面确认许可并安装。
5. 启动桌面和 QQ，扫码登录。
6. 启动 SnowLuma，打开 `http://127.0.0.1:5099` 配置账号。
7. 添加反向 WebSocket：`ws://127.0.0.1:6199/ws`，角色 `Universal`，
   消息格式 `array`。
8. 启动 AstrBot，用另一 QQ 账号私聊验证消息往返。

## Android 14 退出码 137

长期运行 PRoot/Electron 时，建议通过 ADB 或 Shizuku 调整 phantom process
限制：

```bash
settings put global settings_enable_monitor_phantom_procs false
device_config set_sync_disabled_for_tests persistent
device_config put activity_manager max_phantom_processes 2147483647
device_config get activity_manager max_phantom_processes
```

同时把 App 加入电池优化白名单。部分厂商固件会在重启后恢复默认限制。

## 构建与验收

```bash
./gradlew :app:testBundledDebugUnitTest
./gradlew -PbundledRuntime=true \
  -PappVersionCode=10039 \
  -PappVersionName=1.3.0-snowluma-9 \
  :app:assembleBundledRelease
```

必须验证：

- `guest_compat.c` 与 `test_compat.c` 通过 NDK clang
  `-Wall -Wextra -Werror`。
- APK 的 v1 在 SDK 21–23 有效，v2/v3 在 minSdk 26 有效。
- `aapt2 dump badging` 显示 `io.astrbot.android`、`10039`、
  `1.3.0-snowluma-9`、`arm64-v8a`。
- APK 内两份 `sources.json` 指向
  `hong7jun/astrbot-for-android-snowluma-new` 的
  `v1.3.0-snowluma-9`。

## 许可

SnowLuma 为源码可见非商业许可，原生组件另受上游 EULA 约束。公开分发包含
SnowLuma 组件或自动化部署能力的构建前，应先取得相应书面授权。QQ 客户端及
相关组件版权归腾讯公司所有。
