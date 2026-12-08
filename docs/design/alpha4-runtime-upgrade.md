# Alpha4 测试运行时升级记录

## 当前状态

- 测试包：`.rootdev`，UID 10466，独立 `rootdev-engine.lock`。
- 旧官方 App 与旧 rootfs 未修改。
- rc1 测试引擎已备份到 `files/runtime/alpha4-backup-rc1`（约 5.3G，含 `/opt/dsh`、`/opt/node`、`runtime.json`、启动脚本和 `/root/.dsh`）。
- 候选运行时：DSH `0.2.3-alpha.4`、Node `24.22.3`、Cordis `4.2.0-alpha.3`、pi-ai `1.8.0`。
- alpha4 已在内建最小 web profile 下通过 PRoot 启动，监听 `127.0.0.1:3081`。
- alpha4 Root direct 补丁已移植并在真机 direct-chroot 启动成功；本地 preload/addon smoke 与 12 个 JS 语法检查通过。
- alpha4 bridge 已改用原生 WebServer admission；真机 `/dsh-go/v1/inventory` 认证后 200，匿名 401。
- 已生成可恢复的 alpha4 base bundle：`rootfs-arm64-v8a.tar.xz` 222,167,604 字节，SHA-256 `eb0d0b33fa15576b73110e718046e74f7e9eeb7df9d4c3319a6bdf860eb27621`。
- 最终 debug APK：`DSH-Go-Root-1.7.0-12081519-arm64-debug-alpha4.apk`，SHA-256 `a131cf015cc8b6537785a6d6a16f7ddcd93ec1163878df3cd9ff1fe486eed04c`。
- 最终 APK 已 `pm install -r` 安装到 `.rootdev`（19:18）；真机 direct-chroot 启动、模型列表与旧对话列表均验证通过。
- 旧完整 profile 保留为 `profiles/web.full-rc1`；测试 profile 移除 media/office 与第三方插件，避免首启混入多个不兼容变量。

## 破坏性改动与处理

| 改动 | 影响 | 当前处理 |
|---|---|---|
| Node 要求 `^24.22.3 || >=26.13.1` | 24.22.1 无法启动 alpha4 | 已换 Linux arm64 glibc 24.22.3 |
| 模型 RPC 改名 | 原生模型列表/默认模型初始化失败 | 前端双版本适配已完成；实测旧端点 404，新端点 `models/catalog`、`models/initializeDefaultModel` |
| `account/watch` 包裹形状 | 旧解码器把 snapshot 当裸 AccountView | 前端双形状解码已完成；保留 getState 纠正与 generation 过滤 |
| Office RPC 改名 | 文档预览失败 | `officeToPdf/render` → `officeKit/render`，参数相同；前端双版本适配已完成 |
| Web slot 删除 | 岛页插件设置入口消失 | 仅 `settings.plugins.tab`；未知 slot 已有回退 |
| Connection 授权 API 变化 | 旧 route guard/bridge 不能原样使用 | alpha4 bridge 已改用原生 admission；认证 inventory 200、匿名 401 |
| `tool-executor-native` 移除 | companion/recall 与诊断 preset 引用失效 | 最小 profile 暂不加载；direct 验证时需禁用工具 preset 或重做无工具 registry |
| direct 文件系统/PTY/工作区重构 | 旧 Root direct 补丁大面积冲突 | alpha4 专用补丁已移植并真机 direct-chroot 启动成功 |
| 原生 addon 摘要变化 | direct preload 拒绝旧 inventory | 已按 alpha4 实物重建，6 个 addon 加载验证通过 |
| 会话存储拆分 | 旧 profile 插件可能引用旧包 | alpha4 默认仍读 JSONL；不主动转 SQLite，不清会话 |

## 已实测端点

- `GET /?token=...` 返回 303，后续根页面包含 `globalThis["__DSH_BOOT__"].release.version = "0.2.3-alpha.4"`。
- `session/modelCatalog`、`session/initializeDefaultModel`：HTTP 404。
- `models/catalog`：空 args 成功；`models/initializeDefaultModel`：空 args 到达业务层。
- `officeToPdf/render`：HTTP 404；`officeKit/render`：要求 `workspaceFileScopeId`、`path`、`priority`，与旧参数一致。

## Profile 与鉴权同步状态

- 鉴权数据已同步：`.credentials.yaml`、`.env`、`.openai-codex-auth.json`、`.xai-oauth-models.json` 均存在；alpha4 模型列表可用。
- `dsh-go/ui.json` 与 `dsh-go/ui.status.json` 已同步。
- 当前 active `web` 已切换为完整 alpha4 profile；原最小 profile 备份为 `web.minimal-alpha4`，rc1 原 profile 保留为 `web.full-rc1`。
- 完整 profile 迁移：移除 `@ccch1mneyyy/dsh-media`，将 `@deepseek-ai/dsh-mcp-client` 对齐 alpha4，并显式禁用 alpha4 默认注入的 `office-kit`、`skill-office`、`tool-document`。
- alpha4 的 `tool-document` 位于 standard/PTC preset 的嵌套 `config.plugins`，顶层 disable 无效；已用完整 preset 列表覆盖并仅移除该子项。
- 候选 `--dump-config` 已成功（exit 0）：无 media/tool-document，mcp-context7 保留，office-kit/skill-office 为 disabled。
- 完整 profile 真机 direct-chroot 启动成功；模型列表 56 个、19 组，默认 `stepfun/step-5 (max)`；旧对话列表可读。
- bridge inventory 224 个包：dshmarket、KXYAI、context、volcengine、grok-kit、kiro、google-one、unified-router、local-gpu、patch-edit-plus 均在；media、office-kit、skill-office、tool-document 均不在。

## 前端适配验证

- 模型 catalog/default 与 Office 端点按认证后的 Host release 固定选择，不重发写操作。
- `account/watch` 严格兼容裸 AccountView 与 snapshot/credentials-changed 包裹。
- dsh_client：74/74；dsh_remote：49/49；Flutter 账户/Office：81/81；严格 decoder 追加 25/25。
- alpha4 子代理 prompt/interrupt 在无法维持父授权时明确禁用，保留 rc1 行为。

## 首关隔离原则

1. 先用新 Node + 完整 alpha4 npm 树 + 内建最小 profile + PRoot 验证核心启动。
2. 再移植 Root direct 补丁，用同一 App UID、同一宿主 Plan 验证 direct-chroot。
3. 最后才引入旧 profile 副本，逐项启用插件；office/media 等明确不兼容项保持移除。
4. 任何一步失败都不重置旧 HOME，不删除备份，不打开 alpha4 写过的唯一旧 HOME。

## 回退

- 停止 `.rootdev` 测试实例。
- 保留 alpha4 候选与它产生的数据。
- 将 `alpha4-backup-rc1` 的 `/opt/dsh`、`/opt/node`、`runtime.json`、启动脚本和 `/root/.dsh` 成组恢复。
- 恢复 rc1 的 `rootfs.version`/`inherited-runtime.version` 与 APK manifest。
- 不把旧引擎指向被 alpha4 写过的 HOME。
