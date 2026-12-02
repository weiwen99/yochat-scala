# Plan 0016 design review findings

append-only。对象：`design.md` 未提交稿（base `02e4f2a`），第 1 轮两轴（Standards / Spec）并行审读，第 2 轮只复审修订与关闭项。

## Round 1

审读对象与版本：`docs/plans/2026/12/0016-s4-release-completion/design.md`，工作树 `feat/plan-0016-s4-release`，base `02e4f2a`，未提交。两轴覆盖：Standards 读 `AGENTS.md`、`DESIGN-DISCIPLINE.md`、`plan-docs.md`、ADR-0007/0008/0010/0011/0012/0013 与相关代码；Spec 读 `.scratch/s4-release-completion/spec.md` 与 `docs/spec/product/{users-and-devices,messaging,contacts}.md` 的 12 条验收原文。未覆盖：UI 视觉细节、未运行的 E2E。

| # | 级别 | 原句与位置 | 规则 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- | --- |
| D-01 | P1 | 设计 v1「`state` 属于 `Persisting/Queued/InFlight`」 | ADR-0008 §3；R5 | 这些是 `OutgoingState`，持久列是 `MessageState`（Pending/Sent/…），判定恒假，未送达删除不生效 | fix：改为 `MessageState ∈ {Pending, Sent}` + core `OutgoingState` 非终态，并加「删除后不再 SendWire」用例 | 0.5 人日 |
| D-02 | P1 | 设计 v1「墓碑主键 `(session_id, device_pub, seq)`，与 GBNV 的 MessageKey 一致」 | D2；ADR-0010 §2–3；ADR-0011 §2 | A2 只有 `companion_messages`，无 session 列；GBNV 身份是 `LogicalKey(conversationId, devicePub, seq)`；A2 无写入面 | fix：删除改为随 `device_sync` 消息记录的 `deleted` 标志传播；A2 用 `LogicalKey` 定位并在 `companion_deletions` 记状态；CompanionHttpApi 增加确认/拒绝路由（ADR-0015 记录这是对「只读」的例外） | 1 表 + 1 路由面 |
| D-03 | P1 | 设计 v1「`body` 覆盖…墓碑」+「A2 不立即删除」 | ADR-0010 §5；本计划的确认目标 | `setState` 递增 `sync_seq` 会把空 body 再同步给 A2，`applyMessage` 无条件覆盖 body，绕过确认 | fix：同步记录 `deleted=true` 时省略 body；A2 读到 `deleted` 只建 pending、不覆盖 body；`dismissed` 不降级 | 0.5 人日 |
| D-04 | P1 | 设计 v1 restore「用同一 master」 | ADR-0007 §2、:195；GLOSSARY「恢复短语」 | 同一 master 派生出相同 databaseKey，旧 `data.db` 副本无需口令即可解；与「不恢复历史」的说明矛盾 | fix：`cipherA` 只包 master 供本机解锁；`cipherR` 只包 user 密钥；restore 生成新 master、新 device key，当前实例与旧库不共享密钥 | 0.5 人日 |
| D-05 | P2 | 设计 v1 只引 ADR-0007 为前序 | AGENTS §4；ADR-0007:18/270；ADR-0012:19–20；0015 design:108 | 恢复短语、墓碑、新密封域、v3 载荷都没有 ADR 承接，等于静默覆盖 | fix：新增 ADR-0015；ADR-0007 追加 2026-12-02 修订；`meta.md` 记录 owner 未把外部审计设为门 | 2 份 ADR |
| D-06 | P2 | 设计 v1 锁序 `meta → sessions → … → contacts` | D7；ADR-0007:169；ADR-0012:128 | 与既有全局锁序相反且漏 `invitations` | fix：改为 ADR-0007 顺序，新表按例外写法插入 | 0 |
| D-07 | P2 | 设计 v1「全量墓碑列表补齐」「单批 256」 | ADR-0010 §5；R5 | 没有删除游标/ACK，无法分页与确认；旧同伴会静默 ACK | fix：删除不再单独建通道，改用消息 `sync_seq` 游标（`Deleted` 状态本身递增）；不声称 ACK 等于删除确认 | 0 |
| D-08 | P2 | 设计 v1「覆盖后正文不可恢复」「界面与搜索都不读 wire」 | ADR-0007:54/174；`MessageRepository.decode` | 逻辑删除不承诺物理擦除；`wire` 是密文原件且参与 AAD；原句两处错误 | fix：改写为「逻辑删除；WAL/备份/密文仍可能保留」；`MessageState.Deleted` 让行不依赖正文解码；删除「都不读它」 | 0.5 人日 |
| D-09 | P1 | 设计 v1「AppRuntime 在编码前写入引用」 | AGENTS §5 | `DataPayload.encode` 在纯 core 的 `AppStep` 内；`OutgoingMessage` 无 quote，rekey 重编码会丢引用 | fix：quote 进 `AppEvent.UserSend`、`OutgoingMessage`、`outboundPayload`；`message_quotes` 落盘；rekey 测试 | 0.5 人日 |
| D-10 | P2 | 设计 v1「DataPayload 升 v3」未写范围 | D2；D6 | 全部消息升 v3 会让旧对端全部失败；quote 无能力协商 | fix：只有带引用的消息用 v3，其余保持 v2；旧对端失败时可见，不静默；列为已知约束 4 | 0 |
| D-11 | P2 | 设计 v1 分组表 `id TEXT`、AAD 不含 version | ADR-0007:120/126 | 变长 AAD、版本不参与认证、无回滚保护 | fix：id BLOB 32、AAD 绑 version、`meta` 高水位 | 0.5 人日 |
| D-12 | P2 | 设计 v1 确认挑战只存 `recovery-ack` | AGENTS §5；R5 | 重启后无法确认，create 又拒绝重发 | fix：`meta["recovery-challenge"]`（位置 + TTL + 尝试上限）；过期允许重生成新短语并明确旧短语失效 | 0.5 人日 |
| D-13 | P2 | 设计 v1「KDF 与 KeyFile 相同」 | ADR-0007 §2 | 未写头参数越界先拒绝，可能按恶意头分配内存 | fix：明确 KDF 前做 16–256 MiB / 1–10 / 1–4 校验 | 0.1 人日 |
| D-14 | P2 | 设计 v1 restore「三件工件」/reset 移动四件 | ADR-0007:104 | 工件计数不一致；`recovery.bin` 不在 `StorePaths`；钥匙串口令未处理；中途崩溃锁死 | fix：`StorePaths` 增加 recoveryFile，`artifactState` 纳入；restore 准入 = db/identity/keystore 不存在（恢复文件可作输入）；临时目录 + 原子改名；reset 提示并清除 Electron 口令 | 1 人日 |
| D-15 | P2 | D1 表三行 `n/a` 与 `—` | D1；plan-docs §1；Y3 | 无法适用 3× 规则；漏「新密封域」；未按模块分配，server 余量不足 | fix：补绝对值 + 新密封域行 + 按模块分配（见设计「规模」节） | 0.2 人日 |
| D-16 | P3 | 性能节引用不存在的 `deleted_at` 索引 | AGENTS §5；ADR-0007 §5 | 声明与 DDL 不符；缺 v6→v7 迁移测试 | fix：列出实际索引与 EXPLAIN 断言；测试含填充夹具迁移 | 0.2 人日 |
| D-17 | P3 | 「短语正确但 recovery.bin 缺失」 | R5 | 无密文时无法判断短语正确 | fix：改为「缺失 → unlock-failed，不判断短语」 | 0 |
| D-18 | P3 | 词表路径 `store/src/resources/…` | AGENTS §9 定例 | 路径不存在；未记来源/许可 | fix：`store/resources/bip39-english.txt`，记来源、SHA-256、许可 | 0 |
| S-01 | P1 | 设计 v1 删除只做单条 | `messaging.md` PE8 验收 | 缺会话级、时间范围、批量预览 | fix：三种删除 + `delete-preview` 返回条数与范围 | 0.3 人日 |
| S-02 | P1 | 设计 v1「引用目标删除后摘录仍在」 | `messaging.md` F9 验收 | 与来源要求相反；摘录是第二份正文副本 | fix：`message_quotes` 独立落盘并在删除时覆盖；测试改为「删除后摘录不可检索」 | 0.3 人日 |
| S-03 | P1 | 设计 v1 只取消内存 outgoing | F9/SR68 验收 | `Sent` 未覆盖；重启 `AppStateRestore` 会把非终态行重建为 Queued 并重发 | fix：`MessageState.Deleted`，重建跳过；`DeleteOutgoing` 覆盖全部非终态；加「重启不再发」用例 | 0.3 人日 |
| S-04 | P1 | 设计 v1 未提应用游标 | F9 验收 | 删除未送达消息会让对端等待缺口 | fix：尝试过发送时在同一 seq 发 tombstone 帧；从未发送不发帧 | 0.5 人日 |
| S-05 | P1 | 设计 v1「干净设备只输入短语」 | VMJV 验收 | `cipherR` 在 `recovery.bin` 里，干净设备没有该文件 | fix（降级）：恢复需要短语 + 恢复文件导入；界面与已知约束 1 写明；导出/导入 API 补齐 | 0.3 人日 |
| S-06 | P1 | 设计 v1 未写 E6 后果说明 | E6 验收 | 创建流程没有逐条说明；`加入行为会被其他设备看到` 在 S4 不成立 | fix：创建页逐条文案 + 明确「不加入设备列表、其他设备不会看到」；不照抄来源 | 0 |
| S-07 | P1 | 设计 v1 分组「不同步」 | CE3 验收 | 来源要求本人设备间同步；设计用一句「不参与协议」把两件事一起否掉 | fix：records 增加 groups（密封）；A2 合并；删除只在主设备 | 0.3 人日 |
| S-08 | P1 | 设计 v1 quote 无落盘 | WW7 验收 | 重启/重编码丢引用 | fix：同 D-09（`message_quotes` + OutgoingMessage.quote） | 0 |
| S-09 | P2 | 设计 v1 边界文案少第三句 | SR68 验收 | 缺「其他未同意设备仍可能提供它」与条数 | fix：文案三段 + 范围条数 | 0 |
| S-10 | P2 | 设计 v1 只有逐条确认 | K54 验收 | 缺整批；拒绝后全量同步会重新 pending | fix：批量端点 + `dismissed` 终态 | 0.2 人日 |
| S-11 | P2 | 设计 v1 `recovery-ack` 无人读 | T1H63 验收 | 未确认也能进主界面 | fix：`GET /api/session` 返回 `recoveryPending`，UI 锁在创建流程 | 0.2 人日 |
| S-12 | P2 | 设计 v1 配置含「是否允许仅本机删除」 | Y4W1 验收 | 选项是必须提供的，不是可关闭配置；且挤掉了「设置中再次查看」 | fix：删除该配置；「仅本机」始终提供；配置只留删除默认传播 | 0 |
| S-13 | P2 | DDL 注释 `applied|pending` vs 正文四态 | Y4W1/K54 | 状态域自相矛盾 | fix：四态机（pending/applied/dismissed）写进设计；`local-only` 由「不递增 sync_seq」表达，不入表 | 0 |
| S-14 | P2 | 设计 v1 锁序 | 同 D-06 | 同 D-06 | fix：同 D-06 | 0 |
| S-15 | P2 | 设计 v1 未列前置 ADR | spec「先改 ADR-0007 / 先写墓碑 ADR」 | 绕过签字门 | fix：同 D-05 | 0 |
| S-16 | P2 | restore 同 master | ADR-0007:81/110/195 | 同 D-04；并缺「短语可解旧库」的披露 | fix：同 D-04；已知约束 1 写明新实例与旧库不共享密钥 | 0 |
| S-17 | P2 | restore/reset 工件计数 | ADR-0007:104 | 同 D-14 | fix：同 D-14 | 0 |
| S-18 | P2 | P2MVJR 只做 reset | P2MVJR 验收 | 缺「入口不可用 + 说明」；reset 未要求凭证 | fix：`keysLost` 状态禁用入口 + 原文说明；reset 为独立路径、要求字面确认并提示旧副本仍可打开 | 0.3 人日 |
| S-19 | P2 | 墓碑索引缺失 | 设计自己的性能门 | 热查询全表扫描 | fix：索引列在性能门；`companion_deletions(state)`、`message_quotes` 反查索引 | 0.2 人日 |
| S-20 | P2 | 「分页」不可实现 | ADR-0010 §5 | 无删除水位 | fix：同 D-07（用消息 sync_seq） | 0 |
| S-21 | P3 | 发明 `/api/instance/reset` | Y1/范围 | 不在 12 条内 | 保留但降级：它是 P2MVJR「私钥全丢」路径的显式动作，不是自动销毁；文案与测试按已知约束 | 0 |
| S-22 | P3 | spec 验收「恢复后联系人与历史可见」与 VMJV 冲突 | AGENTS §9 冲突并列 | 两处验收互斥 | fix：设计验收按「新设备库为空」；本 findings 记录该冲突，spec 下一次修订时改正 | 0 |
| S-23 | P3 | 隐私断言「短语不出现在日志/通知/崩溃报告」被删 | 865PCSHV | 安全不变量不能丢 | fix：测试清单与验收补回 | 0 |
| S-24 | P3 | 「16 条契约」无清单 | S-7 既有 | 沿用不可核对表述 | fix：改为「以 S1E2E 注册表为准」，并新建本计划 `test-parity.md` | 0 |
| S-25 | P3 | 词表来源 | 同 D-18 | 同 D-18 | fix：同 D-18 | 0 |

## Round 1 裁决摘要

- **fix**：D-01…D-18、S-01…S-20、S-22…S-25 全部按上表修订进 design v2。
- **defer**：S-21 的「销毁式 reset」保留为 P2MVJR 的显式路径，界面要求字面确认并说明旧副本可打开；不作为「私钥丢失」的默认动作。
- **reject**：无。两轴均未提出与现有测试/契约直接冲突且不应修的项。

## Round 2

对象：`design.md` v2（修订稿）相对 v1 的 diff + Round 1 关闭项。审读范围：只复审修订与关闭证据，不全文重审。结果见下方追加节。

### Round 2 结果

关闭：D-01…D-18、S-01…S-25 除下列四项外全部确认关闭（复审逐条引用了 v2 原文）。新发现 4 条 P2：

| # | 级别 | 原句与位置 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- |
| N-01 | P2 | v2 锁序把 `conversations` 排在 `messages` 前却声称沿用 ADR-0012 | 与 ADR-0012:120–128 登记的顺序相反 | fix：改为 `sessions → messages → conversations → message_order → delivery_receipts → message_quotes → meta`，并注明这正是不变式 | 0 |
| N-02 | P2 | 「删除分组同时删高水位键」 | 旧记录重新同步可复活已删分组 | fix：分组删除改墓碑（`deleted:true`、version+1、保留高水位） | 0.2 人日 |
| N-03 | P2 | 「旧短语立即失效」 | 同一 master 不变，旧恢复文件副本 + 旧短语仍可解锁 | fix：改为如实说明「旧副本仍然有效，请销毁」 | 0 |
| N-04 | P2 | 「同 seq 发 tombstone 帧，对端当作撤回消费」 | 二次投递撞 `UNIQUE(session_id, device_pub, seq)`；且与「只有引用用 v3」冲突 | fix：删除撤回帧方案；登记为已知缺口（需要独立协议 ADR），验收不再声称对端不等待 | 0（省去 1–2 人日） |

Round 2 复审结论：P1=0；新 P2 全部处置；连续两轮新增 P1 为 0，设计冻结。S-23（隐私断言）在 v2 测试清单补回后关闭；D-05 的两份 ADR 与本记录同批落盘。
