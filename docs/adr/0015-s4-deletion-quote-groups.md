# S4：消息删除、引用载荷与联系人分组的存储与同步

**状态**: accepted (2026-12-02)

**前序**: ADR-0003（v1 范围）、ADR-0006（加密）、ADR-0007（存储与密钥，2026-12-02 修订）、ADR-0008（交付与窗口）、ADR-0010/0011（S2 多设备与 GBNV）、ADR-0012（S3 存储扩展）、ADR-0013（搜索）、ADR-0014（技术栈复核）。本 ADR 是 Plan 0016（S4）的存储与协议决定；不改变 S1 的 16 条行为契约。

## 背景

S3 的延后清单里有消息删除 5 条、联系人分组 1 条、引用回复 1 条。三者的共同点是：都不改内容加密，但都要新的存储事实，且删除与分组还要跨本人设备传播。ADR-0012 明确要求这些「另立 ADR」。

## 决策

### 1. 消息删除是逻辑删除

- `MessageState` 新增 `Deleted`（code 6）。`messages.state` 是整数列，不新增列、不改 AAD。
- 删除时在同一事务覆盖 `messages.body` 为密封空字节（AAD 不变），`state=Deleted`，并递增 `sync_seq`；`MessageRepository` 的列表、搜索、设备同步把 `Deleted` 当墓碑，不展示正文。
- `message_quotes` 中指向被删消息的 `sealed_excerpt` 一并覆盖为空串（引用摘要是正文的第二份副本）。
- `AppStateRestore.outgoingFromRecord` 跳过 `Deleted`，防止重启后以旧 `wire` 重发。
- 删除分三种范围：单条、会话级、时间范围；执行前有预览（条数与时间范围）。删除时始终提供「仅本机」选项（`propagate=false` 时不递增 `sync_seq`，不进入设备同步）。
- **不承诺物理擦除**：WAL/free page、备份与已发出的 `wire` 密文仍可能保留正文。
- **已知缺口**：不实现同序号撤回帧。删除未送达消息只停止本机重传；对端若尚未收到且之后还有消息发出，可能因缺口等待。原因：同序号二次投递会撞 `UNIQUE(session_id, device_pub, seq)`，正确做法需要 wire 级撤回语义与棘轮序号规则，另立协议 ADR。

### 2. 删除随现有 device-sync 消息记录传播

- `DeviceSyncService` 的消息记录增加 `"deleted": true|false`；`deleted=true` 时省略 `body`。
- 不新增删除游标：`sync_seq` 本身覆盖删除状态变化，A2 的 checkpoint 继续承担进度。
- `CompanionSyncService` 读到 `deleted=true` 时**不覆盖** `companion_messages.body`（覆盖发生在 `CompanionMessageRepository.upsert` 的 SQL 里，必须在那里加保护），只在 `companion_deletions` 插入/保留 `state='pending'`；已 `dismissed` 的不降级。
- A2 的确认/拒绝是设备本地动作。为此 `CompanionHttpApi` 增加写入路由（`GET /api/deletions/pending`、`POST /api/deletions/confirm|dismiss`，支持单条与全部）。这是对 ADR-0010「A2 只读面」的一处例外，**只限删除确认**，不开放发送、邀请或设备管理。
- A1 不回读 A2 的确认状态；两侧短暂不一致是已知约束。`device_sync` 的 ACK 只表示消息同步到 checkpoint，**不表示删除已被确认**。

### 3. 引用回复是 DataPayload v3

- `DataPayload.Version = 3`，新增 `FlagsQuote = 4`；引用块在 order 之后、binding 之前：`authorPub 32 | devicePub 32 | seq u64 | excerpt（string，≤512 字节，按 UTF-8 字符边界截断）`。
- 只有带引用的消息用 v3；其余保持 v2。S4 之前的构建无法解码 v3，收到时整帧拒绝并显示失败，不静默丢。
- 编码在纯 core（`AppStep.outboundPayload`）；`AppEvent.UserSend` 与 `OutgoingMessage` 带 quote，rekey 的 `RebindOutgoing` 重编码保留 quote。
- 落盘到 `message_quotes(reply_message_id, quoted_conversation_id, quoted_device_pub, quoted_seq, sealed_excerpt, created_at)`，AAD = `"message-quote/v1"` + reply_message_id；索引 `(quoted_conversation_id, quoted_device_pub, quoted_seq)`。删除原消息时覆盖摘录。
- A2 的镜像不保存引用摘录（它不参与「双方看到引用」的承诺）；这是已知约束，不伪造。

### 4. 联系人分组只在本机与本人设备之间

- 表 `contact_groups(id BLOB 32, sealed, version, created_at, updated_at)` 与 `contact_group_members(group_id, user_pub)`。
- `sealed` 的 AAD = `"contact-group/v1"` + id(32) + version(i64)，封 `{"name": ...}`；`meta["contact-group-version/<hex id>"]` 是回滚高水位。
- 删除分组用墓碑（`sealed` 改封 `deleted:true`、`version+1`、保留高水位），不删行，避免旧记录重新同步复活。
- 分组随 device-sync 记录下发（`groups: [{id, sealed, version, memberPubs}]`），A2 合并同 id 的更高版本；删除只在主设备发起，A2 不处理删除。
- 分组内容对联系人不可见：不出现在任何出站 wire 帧。

### 5. Schema v7

新增 `message_quotes`、`companion_deletions`、`contact_groups`、`contact_group_members` 四张表与对应索引；迁移只建新表与索引，不改旧表。填充夹具的 v6→v7 迁移测试是完成条件。

## 后果

- 删除、引用、分组都有独立的存储事实，不新建第二套消息存储或第二套同步通道。
- 删除的可见范围仍是「本机 + 已确认的本人设备」；对端与备份不在承诺内。
- 引用使 `DataPayload` 出现 v3；两端需同时升级，对外发布前另立兼容方案。
- 分组的删除是墓碑语义；A2 只能合并存在项，不能替主设备删除。

## 2026-12-02 修订（实现评审后）

本修订只收紧实现细节，不改变上文的范围与已知缺口。

1. **引用摘录的 AAD 与列**：落盘列为
   `message_quotes(reply_message_id, quoted_conversation_id, quoted_author_pub, quoted_device_pub, quoted_seq, sealed_excerpt, created_at)`；
   AAD 改为 `"yochat-store/message-quote/v2"` + reply_message_id + conversation + quoted_author_pub + quoted_device_pub + quoted_seq。
   加入作者是因为同一被引消息在两端设备上可能有不同作者视图；删除覆盖时必须用行内保存的作者重新封。
   第 3 节写的 v1 AAD 与缺作者列作废。S4 未发布，已存在的 v1 引用行不做迁移，打开失败按 `UnlockFailed` 处理。
   反查索引仍是 `(quoted_conversation_id, quoted_device_pub, quoted_seq)`；覆盖时逐行读出 `quoted_author_pub` 参与 AAD。
2. **删除的同步序号是逐行事实**：`sync_seq` 在每条被删消息上独立递增，不是一次删除共用一个号。
   `propagate=false` 的「仅本机」把该行 `sync_seq` 置 0（不进入设备同步），而不是保持旧号。
   范围删除超过 256 条时，每一行都必须拿到自己的新号，否则 A2 的 checkpoint 会漏掉剩余行。
3. **A2 整批确认逐行执行**：整批确认必须复用单条确认路径，对每条 pending 都覆盖 `companion_messages.body` 并置 `Deleted`；
   只把 `companion_deletions.state` 批量改成 `applied` 会留下可读正文，不符合第 2 节的承诺。
4. **引用目标来自被引消息**：发送引用时，`authorPub`/`devicePub`/`seq` 必须解析自被引消息记录，不能取回复自身的字段。
