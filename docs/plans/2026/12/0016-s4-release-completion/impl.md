# Plan 0016 实现记录：S4 发布级完整性

## 状态

- S4-A（恢复短语）、S4-B（消息删除）、S4-C（分组与引用）三波均已实现；实现提交 `3af8abf`，其后按两轮实现评审修复的补丁与本记录同批提交。
- 设计按 `design.md` 冻结稿；存储与协议变更见 ADR-0007 的 2026-12-02 修订与 ADR-0015。
- 实现评审两轴（Standards / Spec）：首轮发现的 P1/P2 已修复并在第二轮复审；第二轮新增项按「第 5 轮起只收 P1」之前收尾，未再开全量轮次。

## 交付范围

| 需求 | 落地 |
| --- | --- |
| `T1H63J7F3QD0WBBT` 恢复短语仅创建时展示并确认 | BIP-39 24 词（256 位熵 + 8 位校验和，词表 vendored）；`recovery.bin` 三层信封（master / 用户密钥 / 短语）；`recovery-ack` 未确认前界面锁在 `RecoverySetupView`；重新生成覆盖未确认的旧文件 |
| `G2S3MXJ3J0HXYXYP` 短语打开本机既有数据 | `KeySource.RecoveryPhrase`；解锁前先做词数与校验和检查，避免无效短语进入 Argon2 |
| `VMJVPZMK63123DKH` 无可解开数据时恢复新设备 | `Store.restore`：要求短语 + 恢复文件；新 master、新 device key、空库；恢复出用户身份（不含历史/联系人/设备列表） |
| `E6NXMN0ABVQD7NSN` 真实后果说明 | 创建页五条后果：可代发/加设备/吊销/邀请与应答、恢复取不到加入前历史、不加入设备列表、不含历史与联系人、旧恢复文件副本仍有效 |
| `P2MVJR9GAY96T95W` 私钥全部丢失 | 解锁页可切「从恢复文件恢复」；`/api/instance/reset` 把 data.db（含 WAL/SHM）、identity、keystore、recovery 移入 `reset-<ms>/`，不擦除；shell 清除钥匙串口令 |
| `PE8XM7D0MPZ2XWTV` 三种删除与预览 | 单条、会话、时间范围（`afterMs`/`beforeMs`，严格日期解析）；预览返回条数与首末时间；范围删除按行逐条盖写 |
| `F9J932YWK907YPY7` 保留标识并覆盖内容 | `MessageState.Deleted`、正文替换为空密文、`message_quotes` 摘录覆盖为「原文已删除」态；搜索不再命中；UI 隐藏已删正文 |
| `Y4W1WTZE4K8TNEYD` 默认传播、可关闭 | 删除时始终提供「同步到我的设备 / 仅本机」；传播路径每行独立递增 `sync_seq`；仅本机路径把该行 `sync_seq` 置 0，不进设备同步 |
| `K54NXXBZW1R6415F` 逐设备确认 | `companion_deletions` 三态（pending/applied/dismissed）；A2 逐条确认/拒绝与整批确认/拒绝；整批确认逐行盖写正文，不再只改状态 |
| `SR68DSXCX4S5TZ3R` 未送达只停本机重传 | `DeleteOutgoing` 取消计时器并从 outbox 移除；对端撤回帧按 ADR-0015 已知约束不实现 |
| `CE3T62ZJNE2FKYKE` 分组私有 | `contact_groups` / `contact_group_members`，组名与成员密封（AAD 绑分组 id 与版本）；版本 CAS + 高水位，墓碑防复活；跨设备同步；组成员增删 UI |
| `WW7ZXW92D1B6NVH9` 引用回复 | `DataPayload` v3 带 `QuoteRef`（作者、设备、seq、摘录）；v1/v2 继续可读；rekey 保留引用；quote 行目标列取被引消息而非回复；AAD 含作者并在 `toString` 中脱敏 |

## 评审后修复（本批补丁）

| 问题 | 修复 |
| --- | --- |
| 引用目标列按回复消息写入 | `AppService.sendMessage` 用 `messageById` 解析被引消息的 author/device/seq；`upsertQuote` 写入被引目标 |
| 范围删除复用同一个 `sync_seq`，超过 256 条后不再同步 | `applyDeletion` 每行调用一次 `Sql.messageSyncSeq`；`propagate=false` 每行置 0 |
| 整批确认只改状态不清正文 | `confirmAllCompanionDeletions` 逐条走 `confirmCompanionDeletion`，每条都盖写正文 |
| 引用 AAD 不含作者、`toString` 泄露摘录 | AAD 增加作者字段；`MessageQuoteRecord.toString` 只留长度 |
| 恢复短语先跑 Argon2 才查校验和 | `unlockInstanceWithPhrase` 先 `RecoveryPhrase.decode`，失败直接 `UnlockFailed` |
| 未确认时可重复生成但界面不再展示 | `createRecovery` 在未 ack 时允许重新生成并覆盖 |
| 恢复中途失败留下半实例 | 恢复先写临时文件，成功后依次 move 到位；失败清理临时与已写文件 |
| 重置漏掉 WAL/SHM | `resetInstance` 一并移动 `data.db-wal`、`data.db-shm` |
| 已删消息仍在 UI 显示正文 | 消息气泡按 `state=deleted` 隐藏正文；引用块显示「原文已删除」 |
| 删除确认缺边界提示与仅本机选项 | 单条/范围/会话删除均提供传播选择，未送达边界按条数提示 |
| 设置页不能再次查看/导出 | `DevicesPanel` 增加恢复小节：口令校验后查看短语、导出恢复文件 |
| 分组缺成员版本与 UI | 成员增删走版本 CAS 与高水位；`ContactsPanel` 增加分组条与增删成员 |

## 文件变更

| 文件 | 变化 |
| --- | --- |
| `core/src/yochat/core/DataPayload.scala` | v3 引用载荷、v1/v2 兼容、超长摘录拒绝（本批仅格式化） |
| `store/src/yochat/store/RecoveryPhrase.scala` | BIP-39 词表、生成/规范化/编解码、校验和 |
| `store/src/yochat/store/RecoveryFile.scala` | `recovery.bin` 构帧、参数边界、解锁/展示/恢复密钥 |
| `store/src/yochat/store/Store.scala` | 恢复创建/确认/展示/导出/restore/reset；按短语解锁；分组 API；companion 删除整批；恢复临时文件原子落位 |
| `store/src/yochat/store/MessageRepository.scala` | `Deleted` 状态、单条/范围删除、逐行 sync seq、引用摘录覆盖 |
| `store/src/yochat/store/MessageQuoteRepository.scala` | 引用行密封、目标反查、删除覆盖 |
| `store/src/yochat/store/CompanionDeletionRepository.scala` | pending/applied/dismissed 状态机 |
| `store/src/yochat/store/ContactGroupRepository.scala` | 分组密封、版本 CAS、高水位、墓碑、成员 |
| `store/src/yochat/store/Records.scala` | `ContactGroupRecord`、`MessageQuoteRecord` 等 |
| `server/src/yochat/server/AppService.scala` | 恢复 API、删除 API（含预览）、分组 API、引用解析、`rows` 复用（原重复查询修正） |
| `server/src/yochat/server/AppEffectExecutor.scala` | 出站/入站引用落盘 |
| `ui/src/yochat/ui/ApiClient.scala` | 恢复、删除、分组、引用 API |
| `ui/src/yochat/ui/RecoverySetupView.scala` | 创建确认门、五条后果、查看/导出、重置 |
| `ui/src/yochat/ui/UnlockView.scala` | 短语解锁与恢复入口、错误码文案 |
| `ui/src/yochat/ui/ChatPanel.scala` | 删除菜单与预览、引用选择、已删态渲染 |
| `ui/src/yochat/ui/ContactsPanel.scala` | 分组条、成员增删 |
| `ui/src/yochat/ui/DevicesPanel.scala` | 恢复小节（查看/导出） |
| `server/resources/public/unlock.css` | 删除条、引用块、分组条、恢复设置样式 |
| `store/test/src/yochat/store/MessageDeletionSpec.scala` | 单条/幂等/预览/引用覆盖；新增 300 条范围删除逐行 sync seq、仅本机删除不进同步 |
| `store/test/src/yochat/store/S2StoreSpec.scala` | 新增整批同伴删除确认逐行盖写 |
| `store/test/src/yochat/store/RecoverySpec.scala` | 短语向量、文件、边界、打开与恢复、reset |
| `store/test/src/yochat/store/ContactGroupSpec.scala` | 分组密封/版本/墓碑 |
| `server/test/src/yochat/server/HttpApiSpec.scala` | 恢复创建/确认/解锁往返 |

## 验证（2026-12-02，m1 工作树 `worktrees/s4-release`）

| 命令 | 结果 |
| --- | --- |
| `./mill core.test` | 145/145 SUCCESS |
| `./mill store.test` | 198/198 完成，1 FAILED：`ThroughputSpec` 1,000 写读 15.5 s（门限 5 s，宿主负载敏感；同轮 `RecoverySpec` 5/5、`MessageDeletionSpec` 6/6、`S2StoreSpec` 10/10） |
| `./mill server.test` | 399/399 SUCCESS |
| `./mill server.s2e2e` | PASS，51 s（A2 配对、加入后同步、直连、离线、重启、并发、吊销） |
| `./mill server.s3e2e` | PASS，22.8 s |
| `./mill server.e2e` | 15 条功能契约 PASS（E2E#1–#7、#9–#15、#17）；E2E#8 1,000 条 15.4 s（门限 5 s）、PERF#10K 10,000 条 151 s（门限 60 s），与已知宿主负载敏感一致；本轮未跑完 PERF#RATE |
| `./mill core|store|server|ui.checkFormat`、`core|store|server|ui.fix --check` | 全绿 |
| `./mill ui.fastLinkJS` | SUCCESS |
| `./mill store.searchbench` | PASS（首屏 p95 28 ms、搜索 p95 112 ms，上一轮同工作树） |

未在本轮重跑：`./check.sh` 全量（含 Electron/desktop gate、s2perf/s2bperf、打包）、`server.s2perf`、`server.s2bperf`、`desktop-gate.sh`。S1 的 1K/10K 性能门在宿主负载下长期不达标（历史同值），按已知环境约束记录，不作为本计划回归。

## 已知缺口

- A1→A2 的 `deleted` 帧端到端同步没有自动化契约；目前由 store 级 sync seq 测试与 `S2StoreSpec` 整批确认测试覆盖，端到端留待后续。
- 撤回帧未实现（ADR-0015 已知约束），对端不会立即停止重传。
- `/api/instance/reset` 没有 UI 入口，只有 API 与 `RecoverySpec`；界面上的「放弃」路径为锁定退出 + 解锁页恢复。
- `reset` 只移动工件，不擦除旧副本；文案已如实说明。
