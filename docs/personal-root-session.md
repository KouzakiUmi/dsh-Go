# 个人 Root 会话（宿主侧）

本副本是 `dsh-Go` 的**独立个人分支**，在原有宿主准备与命令组装之上加一条显式的、由 App 拥有的 root
会话。它不安装 daemon、不开机自启、不自带原生二进制：固定看护必须先由本人按固定路径部署好，
见[原生看护](../../dsh-go-root/runtime/native/README.md)。日常取舍见
[个人方案](../../dsh-go-root/docs/design.md)，导出器细节见
[Plan 导出](../../dsh-go-root/runtime/session/README.md)。

## 1. 组件对应

| 源码 | 职责 |
|---|---|
| [RuntimeLaunchRoute.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeLaunchRoute.kt) | 两行纯函数：默认 owner 与「安全模式永远不 Root」 |
| [RuntimeController.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeController.kt) | 偏好持久化、请求冻结、共用准备、停止态导出、状态输出 |
| [DshProcess.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt) | 一次启动的编排顺序、Plan 组装、root 分支的停止语义 |
| [PersonalRootPlan.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/PersonalRootPlan.kt) | 把宿主 Plan 序列化成私有脚本/JSON，秘密与大小校验 |
| [PersonalRootSession.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/PersonalRootSession.kt) | 活动标记、`su` 命令行、子进程环境、停止与退出判定 |
| [RuntimePlugin.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimePlugin.kt) | MethodChannel `dsh/runtime` 的 `start` / `startPersonalRoot` / `setPersonalRoot` / `exportPersonalRootPlan` |
| [DshService.kt](../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshService.kt) | 前台服务；`ACTION_START` 一次性消费请求 |
| [runtime_bridge.dart](../app/lib/runtime/runtime_bridge.dart)、[runtime_state.dart](../app/lib/runtime/runtime_state.dart)、[direct_engine_settings.dart](../app/lib/ui/settings/direct_engine_settings.dart) | Dart 桥与「默认使用 Root 启动」开关 |

## 2. owner 路由

```kotlin
fun rootEnabled(saved: Boolean?): Boolean = saved ?: true
fun personalRoot(enabled: Boolean, safe: Boolean): Boolean = enabled && !safe
```

- 偏好键 `personalRootEnabled`；**未保存时默认 Root**。显式关闭后仍保留原来的 Direct 设置。
- 安全 profile 固定走 PRoot 救援：`safe == true` 时 `personalRoot(...)` 恒为 false，且偏好值不被改写，
  回到 normal 就重新按偏好启动。
- 主页启动与 App 自动启动走同一个 `RuntimeController.start()`，没有第二套入口。
- `setPersonalRoot` 要求引擎已停（`process == null`、phase 不在 STARTING/RUNNING/STOPPING/INSTALLING、
  未在 reset）且活动标记空闲；它只翻转偏好，不动 Direct 偏好，也不立即启动。
- Root 失败**不**退回普通启动：`DshProcess.start` 里的 `check` 直接抛出，由
  `RuntimeController` 记为启动失败（`startupError`/`publishStartupFailure`），界面显示具体原因。

设置入口在**诊断页**里，不是「设置」首页的直接条目：设置 › 帮助与关于 › 诊断（副标题「运行信息与问题反馈」）
→ 诊断页底部「开发者选项」区（`DiagnosticsPage` 里的 `DirectEngineSettings`；引擎页的「更多 › 诊断」是同一页
的快捷入口）。该区从上到下是：条件出现的「切回兼容启动」、开关「默认使用 Root 启动」
（`ValueKey('personal-root-enabled')`）、开关「直接启动本机引擎」（`ValueKey('ordinary-direct-enabled')`）。
Root 打开时第二个开关不可改，副标题变为「Root 启动优先，下方直接启动选项暂不生效……」；两项都关掉才是普通 PRoot。
当前没有独立的单次 Root 启动按钮。
状态里用 `personalRootEnabled` 表达偏好；实际执行方式沿用既有 `direct`/`proot` 字段，Root 与普通 Direct
在当前状态字段里都显示为 `direct`，区分靠 `personalRootEnabled` 与日志行
`[dsh-app] launching personal root session`。

## 3. 一次 Root 启动的真实顺序

顺序是这条链里最重要的事实，改动它要同步 `runtime/tests/direct/root-start-order.test.mjs`。
`DshProcess.start(personalRoot = true)` 按下列步骤执行：

1. `check(process == null)`，然后 `PersonalRootSession.requireIdle(files/runtime)`：活动标记存在就拒绝
   启动、改启动方式、安装/升级与导出；reset 和 UID 清扫经 `reapStrays()` 里的同一检查被拒。
2. `DirectLaunch.select(rootfs, directEngine, safe, directFailed)` 先给一个初始判定。
3. `tidy = selection.fallbackReason == INCOMPATIBLE`：只有 PRoot 的假硬链接挡路时才需要转换。
4. `check(!personalRoot || !safe)`：Root 必须走 normal profile。
5. 决定 owner 先于任何清理动作：Root 分支用完整 `processSnapshot()` + `RuntimeProcessOwnership.owned(...)`
   做**只读观察**，确认没有仍属于本次运行链的负载，否则报
   `an existing runtime must be stopped before a root session`；随后返回 `CleanupResult(true, false)`：
   不走普通的 `reapStrays(...)`、不按 UID 发信号清扫、不删 pidfile。普通分支仍走原来的 `reapStrays(...)`。
6. `if (tidy && cleanup.complete) selection = tidyLinks(binds, personalRoot)`：把旧 PRoot 的 `.l2s`
   假硬链接转成实体文件（`L2sMigration`）。Root 遇空间不足或异常时记
   `Root launch stopped; the next start continues preparation` 并中止，不改成普通启动。
7. 迁移**之后**才要求 `check(!personalRoot || selection.direct)`，失败原因原样带上：
   `personal root direct preparation failed: <fallbackReason|directNotSelected>`。
   这一步的顺序就是 11081121 修掉的问题：旧代码在迁移前就断言 direct，导致带旧 PRoot `.l2s` 数据的
   机器在 Root 首次启动时必然失败。
8. 其余清理断言、`pickPort()`、临时目录、`ProotTempFiles.prune` 与普通启动相同；Root 分支不碰
   `rootfs/tmp/dsh-web.pid`。
9. `prepareBuilder(...)` 组装 argv/环境；direct 时再经 `DirectLaunch.prepare` 得到最终
   `argv/environment/cwd`——宿主仍是唯一生成源。
10. `stopping` 复查（准备期间按下停止就不启动）→ `onLaunchMethod(direct)` →
    `PersonalRootSession.prepare(...)` 写 marker 与 `engine-plan.sh`，返回带私有 stdio 的
    `ProcessBuilder` → `launcher.start()`。spawn 抛异常时调 `notSpawned()`（删 marker：还没请求 root）。
11. 两个 pump 线程读 stdout/stderr；`dsh-wait` 线程等待退出，先等停止线程收尾，Root 时调
    `rootSession.exited(code)` 判定清理是否确认；`dsh-start-deadline` 线程在 180 秒内没看到登录 token
    就以 `no startup token received within 180s` 失败（token→端口另有 90 秒预算，不是设备实测值）。

## 4. Plan 与私有脚本

`PersonalRootPlan` 只序列化，不生成 Plan：

- `write(runtimeDir, rootfs, plan)` → `host-plan.json`（诊断用），`writeScript(...)` → `engine-plan.sh`
  （原生执行用）；两者都先用 `render(...)` 做校验，拒绝的秘密输入不会留下半成品。
- 校验：`argv.size in 12..64` 且 `argv[0]` 是 `<rootfs>/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1`、
  值不含 `\0\r\n`、环境 ≤96 项且键名合法、键名命中秘密正则即拒绝（错误信息不含键与值）、
  脚本 ≤128KiB、JSON ≤256KiB。
- 脚本固定为 `#!/system/bin/sh` + `set -eu` + `cd '<cwd>'` + `exec /system/bin/env -i 'K=V' ... <argv>`
  全单引号引用；并强制写 `NARB_DISABLE_NATIVE_CACHE=1`、`UV_USE_IO_URING=0`。
- 目录 `files/runtime/root-session/` 设为 0700（拒绝符号链接目录），文件写临时名后原子替换，reject
  时删临时文件。

## 5. 会话进程、输入输出

固定常量写在 `PersonalRootSession`：看护 `/data/adb/dsh-go/root-session`、锁
`/data/adb/dsh-go/engine.lock`、marker `files/runtime/personal-root-session.active`。

- `prepare()`：要求 UID ≥10000，先 `requireIdle`，再 `renderScript`（秘密在这时不落任何文件），
  然后 `createNewFile` 建 marker（0600、写 `active\n`、`fsync`），最后写 `engine-plan.sh`。
- 命令固定为 `su -c "exec <看护> <uid> '<script>' <lock> --app-pipe '<marker>'"`；`ProcessBuilder` 的
  cwd 是 `files/runtime`，环境被清空后只放 `PATH=/system/bin:/system/xbin` 与 `HOME=/`。
  **没有**可配的命令、路径、参数或环境：App 不能借这条通道执行任意 root 命令。
- 看护先校验 stdin/stdout/stderr 都是 FIFO 或 socket，再降权执行脚本；因此 App 与 root 之间只有
  私有管道，root 全程不读脚本内容。
- 输入：stdin 是唯一的停止通道。`requestStop()` 只写 `stop\n` + flush + 关闭 stdin，**绝不
  `destroy()` su 包装**——那不能证明受特权负载已停止。看护侧 EOF 与非法字节同样触发清理。
  停止后等 8 秒，仍未确认就记 `root cleanup unconfirmed; runtime changes remain blocked`。
- 输出：看护的状态 JSON 与引擎输出共用 stdout 私有管道。App 沿用原来的 token/就绪解析，只有
  `rootManaged` 时把行内 `token=...` 替换成 `token=***` 再进普通日志；原始登录输出只留在私有管道，
  不持久化 token。`started` 只表示负载起来了，不代表认证或桥就绪。
- 退出判定（`exited(code)`）：126/127 表示固定 shell 没能执行看护（根本没有 native 负载），直接
  `marker.delete()`；其余情况只有在 `code in {0, 70, 74}` **且** marker 已消失时才认为清理确认——
  退出码单独不算证明，被占住的 marker 永远阻止另一个 owner。

## 6. 服务与请求冻结

`RuntimeController.start()` 在发服务 intent **之前**把 owner、`phoneStorage`、`visualReplies`、env
冻结进 `pending*` 字段、置 `Phase.STARTING` 并置 `awaitingServiceStart`，重复调用不会替换这个
owner/env。`DshService` 的 `ACTION_START` 只通过 `startRequestedProcess()` 消费一次
（`awaitingServiceStart && phase == STARTING` 才成立），服务返回 `START_NOT_STICKY`，null/未知 intent
不会凭空造一次启动。这是「进程死了不会自己再起一条链」的实现依据。

## 7. 停止态导出（诊断）

`exportPersonalRootPlan(port)`（Dart 默认 `port = 3080`，允许 1024–65535）只导出材料，不启动：

1. 前提：runtime 已安装、非安全模式、App 明确空闲（`process == null`、未 reset、`DshService` 未运行、
   phase ∈ {INSTALLED, ERROR}）、marker 空闲；
2. 与真实启动共用 `prepareLaunch(safe = false)`，再走 `DshProcess.prepareDirectPlanForRoot(...)`：
   只用 `DirectLaunch.select(requested = true, ...)` 组合 argv/env/cwd，**不** spawn、不 reap strays、
   不写 pidfile、不 tidy 链接、不 prune 临时目录、不选端口；非 direct 直接报错；
3. 写 `files/runtime/root-session/host-plan.json`，返回 `{path, uid, port, runtimeVersion}`；
4. 只有 `preparedBridge == true`（已经通过空闲/标记门禁、临时准备才开始置位）时，`finally` 才调
   `PhoneControl.onEngineStopped()` 回收这次临时准备；前置条件被拒**不触**运行中的 phone 桥。

这条路径不抢锁、不建 marker、不改 owner。它和[命令行导出器](../../dsh-go-root/runtime/session/README.md)
产出同构材料，区别是后者在 node 进程里重新做逐位校验。

## 8. 日常使用

- 偏好未保存时缺省就是开的：装好包、看护就位后，主页直接启动 / 打开 App 自动启动即走 Root。只有要
  改这项或切回普通链时，才进「诊断 › 开发者选项」，且必须先停引擎。
- 前置条件（App 不代做）：看护已按 `/data/adb/dsh-go/root-session` 部署，文件属主 root、其他用户不可写；
  native 只要求锁目录属主 root 且非 group/other 可写（本机现状是 `/data/adb/dsh-go` 为 `0:0:0755`、
  看护 `root:root 0700`，不是硬性接口）；原引擎已有序停止。
- 需要回普通链：停止引擎 → 关闭「默认使用 Root 启动」，原来的 Direct/PRoot 设置照旧生效。
- 安全模式仍是 PRoot 救援，不是 Root 失败后的自动回退；恢复 normal 才重新应用 Root 或普通设置。
- 看到 `root session cleanup requires review before starting or changing the runtime` 时**不要**手动
  删 marker 或清数据：先去确认上次负载是否真的没了，再处理（这是 native 保留 marker 的设计意图）。
- Root 退出不走兼容/安全/自动重启路径；启动失败照常给错误卡片和具体 reason。

## 9. 边界与缺口

- **App-owned**：主 App 进程死亡 → 私有管道 EOF → 看护清理进程组并回收 marker，然后会话结束。
  这不是保活，也没有冷开接回、独立常驻或开机入口。
- 没有原生安装流程：固定看护必须由本人另行部署/更新，App 不下载、不校验、不安装它。
- 清理只覆盖看护自己建立的进程组；自行 `setsid()` 或脱离的后代不在范围内。
- `startPersonalRoot` 这个桥方法仍在（强制 `personalRoot = true`、`mode = normal`），但当前界面没有
  绑定它的按钮：日常入口是「默认使用 Root 启动」开关 + 主页/自动启动。要强制单次 Root，只能在 Dart
  层调用 `RuntimeState.startPersonalRoot()`。
- 没有查询/列出/接管会话的接口，也不能给 root 传任意命令；`su -c` 的命令行形状是硬编码的。
- 活动标记存在期间，启动、改启动方式、安装/升级、reset、导出都会拒绝；回收失败要人工复核。

## 10. 测试与证据

本副本内的定向回归入口（下面括号里的项数是文件内用例数，不是本次执行结果；本次文档修订只读源码，
没有重跑这些套件）：

- [root-start-order.test.mjs](../runtime/tests/direct/root-start-order.test.mjs)：3 项源码顺序断言
  （迁移早于最终 direct 要求、normal/idle 早于迁移、失败保住 reason 且到不了 spawn）。
- [L2sMigrationTest.kt](../app/android/app/src/test/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/L2sMigrationTest.kt)：
  20 个用例（实际临时文件转换）。首启修正记录里的「21 项」是它加 1 项兼容选择回归的历史结果，见
  [首启修正](../../dsh-go-root/docs/root-first-start-links-fix.md)。
- [PersonalRootPlanTest.kt](../app/android/app/src/test/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/PersonalRootPlanTest.kt)：
  4 项（序列化保留宿主 Plan 并补 direct 标志、秘密错误不泄露、私有原子写、符号链接目录拒绝）。
- [RuntimeLaunchRouteTest.kt](../app/android/app/src/test/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeLaunchRouteTest.kt)：
  4 项（未保存用 Root、显式普通保留、安全 profile 不改偏好、新旧安全 profile 沿用既有安全策略）。
- [personal_root_plan_test.dart](../app/test/runtime/personal_root_plan_test.dart)：8 项 Dart 桥限制
  （不擅自 start/stop、端口校验、空闲拒绝、无秘密环境）。

当前个人 release 11081121 已原地安装，手机首启结果以实际使用为准；本文件记录的是源码契约与既有回归
入口，不把它写成已完成的真机验收。
