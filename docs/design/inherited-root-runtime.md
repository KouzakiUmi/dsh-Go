# Root 运行时继承迁移方案

## 目标

把当前已安装 DSH Go 的 proot rootfs、`/root/.dsh` 配置、工作区和账号状态迁移到新的 Root App，同时保留旧 App 与旧 rootfs，确保新环境验证失败时可以回退。

本方案迁移的是**当前运行时**，不会自动把 DSH 引擎升级到 alpha4。App UI 版本与引擎版本分开管理。

## 1. 前置条件

- 新 App 使用独立包名（当前为 `io.github.ccch1mneyyy.dsh_app.rootdev`）和独立 UID（当前为 `10466`）。
- KernelSU 已为新 App 授予 Root。
- `/data/adb/dsh-go/root-session` 已安装且 SHA-256 为 `90113d2914ba9ee66331fadc82f656dbb5f1b70ee8369f4294d43cfa01cedbba`。
- 官方 APK 可读取，用于提取 `assets/runtime/manifest.json`、基础 rootfs tar 和 proot JNI 库。
- 旧 App 引擎可以继续运行；新 App 使用独立 `/data/adb/dsh-go/rootdev-engine.lock`，不抢旧锁。

正式迁移必须先停止源 App 引擎和目标 App，确认二者不再写入 rootfs；本次 `.rootdev` 测试是活环境拷贝，只用于验证链路，正式版必须重做停写快照。不要仅凭目录复制完成就标记 `rootfs.version`。

## 2. 准备 APK 运行时资产

```bash
python3 -I tooling/prepare_inherited_runtime.py \
  --apk /path/to/installed-official.apk \
  --abi arm64-v8a
python3 -I tooling/check_runtime_bundle.py arm64
```

生成：

```text
runtime/out/arm64-v8a/
  assets/runtime/manifest.json
  assets/runtime/rootfs-arm64-v8a.tar.xz
  jniLibs/arm64-v8a/libproot.so
  jniLibs/arm64-v8a/libproot-loader.so
  jniLibs/arm64-v8a/libtalloc.so
  jniLibs/arm64-v8a/libandroid-shmem.so
```

基础 tar 必须与 manifest 的字节数和 SHA-256 一致，保证重装或重置后能恢复基础环境。

## 3. 复制用户 rootfs

以 Root shell 执行，源环境只读，目标为新 App 私有目录：

```text
SRC=/data/user/0/io.github.ccch1mneyyy.dsh_app/files/runtime/rootfs
DST=/data/user/0/io.github.ccch1mneyyy.dsh_app.rootdev/files/runtime/rootfs
```

复制真实 rootfs 内容：

- `opt/`、`usr/`、`etc/`、`var/`
- `root/.dsh/`、`root/workspace/` 及其他用户配置
- 根目录普通文件与符号链接

跳过活动挂载和临时数据：

- `proc/`、`sys/`、`dev/`
- `system/`、`apex/`
- `sdcard/`、`storage/`
- `tmp/`（当前环境约 26G，重建为空目录并 `chmod 1777`）

复制后写入：

```text
$DST/../rootfs.version = manifest.runtimeVersion
```

写入前必须核对三方版本一致：源 APK manifest、源 rootfs 的 `etc/dsh-app/runtime.json`、目标 `rootfs.version`。目标目录必须为新 App UID/GID 私有（当前 `10466:10466`、目录 `0700`），SELinux 标签应为该 App 的 `app_data_file`；不得沿用旧 App 标签或把权限放宽给其他 UID。

并把 direct 配置中的旧包路径改写为新包路径：

```text
$DST/opt/dsh-app/direct/config.json
$DST/opt/dsh-app/direct/bin/{guest,sh,bash,node,pnpm,pnpx}
$DST/root/.dsh/profiles/web/.npmrc
$DST/root/.dsh/profiles/web/node_modules/.modules.yaml
$DST/root/.dsh/profiles/web/node_modules/.pnpm-workspace-state-v1.json
$DST/root/.dsh/storages/session_projcache/sessions/*.json
$DST/root/.dsh/storages/dsh-context/overview-cache.v3/*.json
```

历史日志不需要改写。不要全库替换历史日志中的旧路径。

## 4. Root daemon 适配

- `PersonalRootSession.LOCK` 使用 `/data/adb/dsh-go/rootdev-engine.lock`。
- guardian `action.sh`/`service.sh` 的 `PKG` 改为 `.rootdev`，`APP_UID` 改为 `10466`。
- marker 清理只检查新 App 的 lock，不能因为旧 App 的 `root-session` 仍运行而拒绝清理新 App 的遗留 marker。
- 新 App 必须在 KernelSU Manager 的超级用户列表中获得 `ROOT`。

## 5. 密钥与 SIWC

- personal Root 的 plan/script 不写 secret 环境变量；`RuntimeController` 使用 `PersonalRootPlan.nonSecretEnvironment()` 过滤 `SECRET/TOKEN/PASSWORD/COOKIE/CREDENTIAL/AUTHORIZATION/KEY`。
- 普通 DeepSeek API key 从 guest 的 `/root/.dsh/.credentials.yaml` 或 `.env` 读取。
- SIWC 使用 Android Keystore + `noBackupFilesDir`，不能随 rootfs 复制；Root/export 路径不创建 SIWC listener，明确记录 `OpenAI SIWC secure storage not mounted`。
- 如需 SIWC，只能在普通非 Root 模式的新 App 内重新授权；Root 模式下重授权无效，不能从旧 App 继承 grant。

## 6. 验证清单

### 自动检查

```bash
dart analyze
flutter test --no-pub test/runtime/runtime_controller_test.dart test/settings/direct_engine_settings_test.dart
node --test runtime/tests/direct/root-start-order.test.mjs runtime/tests/direct/phone-relay.test.mjs
DSH_GO_DIRECT_ROOTFS=<installed-rootfs> node --import <installed-rootfs>/opt/dsh-go/direct/preload.mjs --test runtime/tests/direct/paths.test.mjs
python3 -m unittest runtime/tests/dsh_upgrade_test.py
python3 app/tool/l10n_merge.py --check
python3 app/tool/guide_sync.py --check
python3 -I tooling/check_runtime_bundle.py arm64
./gradlew :app:testArm64DebugUnitTest ...
```

### 设备检查

1. 新 App 显示 `运行中 · 127.0.0.1:<port>`。
2. 日志出现 `{"event":"started","reason":"uidAllowed"}`。
3. 网页版可打开，工作区、账号、模型额度与旧环境一致。
4. 旧 App 与旧 rootfs 仍可运行，未被删除或改写。
5. 停止/启动新 App 后 marker 能正常清理；不执行重置测试。
6. 如需模型调用验证，只发送一条最短测试消息，不导出 token。

## 7. 回退

- 不删除旧 App、旧 rootfs 或旧 KernelSU module 备份。
- 新 App 失败时，直接回到旧 App；旧环境仍持有原 `/data/adb/dsh-go/engine.lock`，不受新 App 独立锁影响。
- guardian 模块更新前保留 `*.pre-rootdev` 备份。
- `dsh-go-guardian` 是同一模块 ID，rootdev 模块会替换旧模块，不是两套清理器共存；回退旧 App 时必须恢复旧模块包，不能只回退 APK。
- APK 保留在 `/sdcard/Download/DSH-Go/`，不要只保留 `/data/local/tmp` 副本。

## 8. 正式版前额外处理

- 决定正式包名：继续 `.rootdev`，或恢复官方包名并用原 WSL keystore 签名。
- 在复制出的 rootfs 上单独执行 alpha4 运行时升级；先通过 Node 版本、补丁分类、模型/会话/Cordis/pi-ai 兼容预检。
- 重建 release runtime、companion pack 和 tawcroot。
- 用原签名 keystore 出包，versionCode 高于设备当前版本。
- 先在测试包验证通过，再制作正式包；保留旧环境直到正式包验收完成。
- 独立锁常量当前对同包 release 也生效；正式包若恢复官方包名/UID 10461，必须改回 `/data/adb/dsh-go/engine.lock` 并使用官方包对应的 guardian 脚本，不能直接沿用 rootdev 锁。
