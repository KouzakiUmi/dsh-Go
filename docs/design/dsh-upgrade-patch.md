# DSH Go 可复用运行时升级补丁

## 目标

为 DSH Go 的个人 fork（例如 Magpie 补丁版）提供一套可复用的源码级升级流程：从当前内置 DSH 版本升级到指定 npm 版本，保留 App、桥接和 Root 定制，并在冲突时停止而不是盲目覆盖。

这不是 APK 的 `DSHDLT01` 增量下载格式，也不替代设备上的运行时升级器。它管理的是构建前源码、`runtime/patches`、版本 pin 和构建输入。

## 原则

- 默认 `plan` 为 dry-run，只写报告目录，不改源码、锁文件、`pins.json` 或 `runtime/out`。
- 目标 npm 包必须固定版本、tarball 地址和 integrity；安装时禁用 install scripts。
- 真正读取目标 `package.json` 的 `engines.node` 并做 semver 校验，不能只改 `NODE_VERSION`。
- 引擎补丁、Dart 客户端补丁和 Root 补丁按落点分类，不能把一个 Root 大补丁整包当引擎补丁。
- 只有旧块精确匹配的补丁才能自动应用；冲突必须生成 `.rej` 和候选 diff，交由维护者审查。
- `apply` 只恢复计划列出且哈希匹配的文件；禁止用 `git reset` / `git clean` 回滚。
- 设备升级仍是 forward-only；源码回滚不等于会话数据可降级，升级前必须快照 `DSH_HOME`。

## 命令接口

```sh
python3 runtime/tools/dsh_upgrade.py plan \
  --repo . --to 0.2.3-alpha.4 --target android \
  --target-prefix /tmp/dsh-alpha4-test \
  --current-prefix /tmp/dsh-rc1-test \
  --out runtime/.upgrade/alpha4 --dry-run

python3 runtime/tools/dsh_upgrade.py verify \
  --repo . --target-prefix /tmp/dsh-alpha4-test
```

当前脚手架只实现 `plan` 和 `verify`，不会修改源码。`apply` / `rollback`、Root 分层参数和候选 diff 生成是下一阶段设计，尚未实现：

```sh
python3 runtime/tools/dsh_upgrade.py apply \
  --repo . --plan runtime/.upgrade/alpha4/plan.json --approve <plan-sha256>

python3 runtime/tools/dsh_upgrade.py rollback \
  --repo . --plan runtime/.upgrade/alpha4/plan.json
```

## 版本清单

现有 `runtime/patches/pins.json` 是 schema 2，`targetSets` 和 series 是全局的，无法表达“某个补丁在目标版本已被上游吸收或应该删除”。保留旧文件不动，新增：

```text
runtime/patches/versions/<dsh-version>.json
```

清单记录：

- `sourcePackage`：包名、版本、tarball、integrity；
- `nodeEngine`：目标包声明的 Node 范围；
- `series` / `targetSets`：该版本实际启用的补丁顺序；
- `patches`：补丁名 → 目标文件 → `{before, after}`；
- `excluded`：被上游吸收、废弃或阻塞的补丁及证据；
- `planHash`：计划内容哈希，供 `apply` 审批核对。

`patch-dsh` 优先读取版本清单；旧版本继续回退到 legacy `pins.json`。

## 补丁分类

对每个引擎补丁比较三份输入：当前 pristine、当前 patched、目标 pristine。

| 状态 | 含义 | 自动处理 |
|---|---|---|
| `clean` | 旧块在目标文件中精确匹配，应用后哈希符合预期 | 可应用 |
| `upstream-absorbed` | 目标文件已包含等价改动 | 排除并记录证据 |
| `needs-rebase` | 文件存在但上下文变化 | 生成候选 diff，不自动应用 |
| `conflict` | 旧块缺失或多处匹配 | 生成 `.rej`，不自动应用 |
| `obsolete` | 目标包已删除对应文件/包 | 排除并记录原因 |
| `blocked` | Node、ABI、glibc、依赖或协议前置条件不满足 | 停止计划 |

Root 的 `root-port.patch` 必须拆成 per-file/per-hunk：

- Kotlin runtime、原生看护、`runtime/native`、`runtime/session`、`runtime/direct`、guest-apt、`rtbuild.py`/overlay：Root 层；
- `node_modules/@deepseek-ai/dsh-host-directory-picker-browse/...` 等引擎目标：Engine 层；
- `app/lib` / `packages/dsh_client`：Dart client 层。

## 输出

当前 `plan` 在 `--out` 下生成：

- `plan.json`：版本、Node、补丁状态、文件哈希和审批摘要；
- `report.md`：人类可读报告；
- `conflicts.json`：需要人工处理的补丁。

后续阶段计划补充 `engine-rebase.diff`、`dart-client.diff`、`root.diff`、候选锁文件、候选版本清单和构建步骤；`apply` 成功后生成 `transaction.json` 和逐文件备份，`rollback` 只恢复该事务涉及且哈希仍匹配的文件。

## alpha4 重点检查

- Node：`^24.22.3 || >=26.13.1`，host 与 guest 的 `NODE_VERSION`、arm64/x64 pin 必须一起更新。
- 客户端：`session/modelCatalog` → `models/catalog`，`session/initializeDefaultModel` → `models/initializeDefaultModel`，授权动作和错误码同步迁移。
- 会话：`dsh-session` 拆分为 `dsh-session-store` / `dsh-session-data`，检查桥接的 session deletion、companion、恢复与 fork 路径。
- Cordis：`ctx.emit()` 的 `AggregateError` 与异步拒绝日志行为，检查 loader、dispose 和事件监听补丁。
- pi-ai 1.8：模型目录删除/新增、请求默认值、流式 usage、tool call id、Anthropic thinking 与 `ToolExecutionInput.parent` 形状。
- 目录选择器：alpha4 改为常驻 Factory + 自适应 Host 后端，Root 的 `direct-guest-paths.diff` 需要重新适配。
- 构建：先用 `RUNTIME_OUT` 隔离产出，核对 manifest 的 `dshVersion`、`nodeVersion`、`dshPatches`、`runtimeVersion`；基础输入不变时 `baseId` 应保持。

一次性试套结果：Magpie 1.5.0 旧基线的 229 个 Android 补丁为 113 个可精确应用、109 个上下文冲突、7 个目标文件已不存在；适配后的上游 1.7.0 运行时共有 244 个 Android 补丁，结果为 114 个可精确应用、124 个上下文冲突、7 个目标文件已不存在。两组都没有检测到可直接判定为“上游已吸收”的补丁。这说明 alpha4 不能靠改版本号完成，必须先解决冲突并重新审查废弃补丁。

冲突文件最集中的包：`dsh-api-session-controller`（17）、`dsh-plugin-manager`（13）、`dsh-fs-local`（12）、`dsh-llm-pi-ai`（11）、`pi-ai`（10）、`dsh-llm`（10）、`dsh-agent-loop`（8）、`dsh-tools`（8）。优先处理这些包，再清理长尾补丁。

## 最小测试集

当前已覆盖 Node 范围解析与边界版本、补丁分类与冲突报告、计划哈希稳定性。其余为后续阶段：

- apply/rollback 的事务恢复；
- 目标包版本、integrity 和禁用 scripts 的安装参数；
- 版本清单回退到 legacy `pins.json` 的兼容性。
