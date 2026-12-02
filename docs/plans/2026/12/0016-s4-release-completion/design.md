# Plan 0016 design：S4 发布级完整性

- Status: **revised draft**（2026-12-02；按两轴评审第 1 轮修订，待第 2 轮复审后冻结）
- 前序：ADR-0003（v1=S1）、ADR-0007（存储与密钥，**本计划修订**）、ADR-0008（交付与窗口）、ADR-0010/0011（S2 多设备）、ADR-0013（搜索与十万条）、ADR-0014（技术栈复核）、**ADR-0015（消息删除与引用载荷，本计划新增）**
- 来源：`.scratch/s4-release-completion/spec.md`（Plan 0016 live spec）；需求 ID 见 `docs/references/2026-11-20-yochat-reference-study/requirements.md`
- 取代：`0015-s3-release-mvp/design.md`「延后 18 条」中的 12 条（恢复短语 5、消息删除 5、联系人分组 1、引用回复 1）

## 规模与交付边界

基线（2026-12-02，`df167c7`，只计五个模块 `*/src`）：生产 21,374 行、测试 10,615 行、表 13 张。总量不再是门（ADR-0014）；行数仍是估算，按波次结项回填实测。

| 维度 | 需求给的 | 本计划产出 | 倍率 |
| --- | --- | --- | --- |
| 需求条数 | S3 延后 18 条 | 采纳 12（A5 / B5 / C2）、继续延后 6 | 0.67× |
| 表数 | 0（现 13） | +4：`message_quotes`、`companion_deletions`、`contact_groups`、`contact_group_members` | n/a（基线 0，绝对值 +4，理由见下） |
| 新密封域 | 0（现 6：contact/invitation/session/message/companion-message/device-sync） | +4：`recovery-master/v1`、`recovery-restore/v1`、`recovery-view/v1`、`contact-group/v1` | n/a（绝对值 +4） |
| 组件数 | 0 | +3：恢复短语面板、删除确认（含同伴设备）、分组管理；引用回复复用输入卡 | n/a（绝对值 +3） |
| 配置项 | 0 | +1：删除默认传播（是，且删除时始终提供「仅本机」选项，不可关闭） | n/a（绝对值 +1） |
| 工程师日 | 未给 | A 8–12、B 8–12、C 4–6（估算） | — |
| 发布波次 | 1 | 3（A / B / C） | 3× |

- **波次 3× 的理由**：A 改密钥边界、B 改存储与设备同步、C 改消息载荷与界面；三者依赖不同、可独立回退。
- **表 +4 的理由**：A1 的删除不需要墓碑表（`messages.state=Deleted` 即事实），但 A2 需要保存「待确认/已拒绝」的设备本地状态；引用摘要是可单独覆盖的第二份正文副本；分组名与成员关系各一张表。不新建第二套消息存储。
- **行数估算与模块分配**（估算；模块上限 8,000 行，见 Y3）：
  - server（现 6,696，余量 1,304）：B 的删除端点、恢复端点、分组端点约 +900–1,200 → 贴近上限，**B 实施时把设备同步载荷拆到新文件 `DeletionSync.scala`，不把全部逻辑塞进 `AppService`**；
  - store（现 5,585，余量 2,415）：恢复文件、删除、分组、引用表约 +1,200–1,600；
  - core（现 5,695，余量 2,305）：引用载荷与 `DeleteOutgoing` 约 +300–500；
  - ui（现 2,863，余量 5,137）：约 +800–1,200。
  - 合计生产 +3,200–4,500；测试 +2,000–3,000。生产总量约 24,600–25,900，生产加测试约 37,200–39,500。低于上一版的估算，因为删除了重复的墓碑通道与 A2 引用存储。

## 状态与前序

- S1（ADR-0003）、S2/S2b（ADR-0010/0011）、S3（Plan 0015，已 closed）均已实现并推送。
- 本计划先落两份 ADR：ADR-0007 的 2026-12-02 修订（恢复短语与恢复文件）、ADR-0015（消息删除、引用载荷、分组存储）。两份都在 S4 实现前完成评审。
- 现有测试不放宽：S1 的 16 条行为契约（清单以 `S1E2E` 注册表为准）、S2/S2b E2E、S3 搜索门继续跑。

## 背景与缺口

1. **密钥丢失即数据丢失**：keystore 只有口令一条路，没有恢复路径。
2. **消息只能保留**：没有删除、没有本机跨设备传播与确认。
3. **关系与回复的表达力**：联系人不能分组，消息不能引用回复。

## 目标

- **S4-A**：生成/确认/再次查看 24 词短语；用短语解锁本机既有数据；用「短语 + 恢复文件」在新目录恢复身份；短语与私钥都丢失时禁用相关入口并如实告知。
- **S4-B**：单条 / 会话 / 时间范围三种删除及批量预览；本机删除保留消息标识、覆盖正文；默认传播到本人设备且删除时始终提供「仅本机」；收到指令的设备本地确认或拒绝（可整批）；删除未送达消息停止本机重传并如实说明边界。
- **S4-C**：联系人分组（对联系人不可见、在本人设备间同步）；引用回复（摘录随回复传输并落盘，删除原消息时一并覆盖摘录）。

## 非目标与已知约束

1. **恢复需要两样东西**：短语 + `recovery.bin`（约 200 字节）。只有短语、没有恢复文件时不能在新设备恢复既有身份；界面在创建时要求用户导出恢复文件，并逐条说明。这是对 `VMJVPZMK63123DKH`「干净设备只输入短语」的显式降级。
2. **恢复不加入设备列表**：新设备不签设备条目、不发布加入事件，对端设备列表不会出现它；联系人需重新建立关系。`E6NXMN0ABVQD7NSN` 要求的「加入行为会被其他设备看到」在 S4 不成立，界面文案如实写「不会看到」，不照抄来源。
3. **删除是逻辑删除**：SQLite WAL/free page、备份与已发送密文仍可能保留正文；本机展示与检索用的副本（`messages.body`、`message_quotes.sealed_excerpt`）会被覆盖，已发出的 `wire` 密文原件不改写。界面不承诺物理擦除。
4. **引用是协议版本 3**：只有带引用的消息用 v3；不带引用的仍用 v2。S4 之前的构建无法解码 v3，收到时整帧拒绝并显示失败，不静默丢。自用环境两端同时升级；对外发布前需另立兼容方案。删除未送达消息不发送撤回帧（见 S4-B 的设计与已知缺口）。
5. **分组在本人设备间同步**，但不同步「已删除」的墓碑语义：A2 只合并存在的分组，不接受删除指令（删除分组只在主设备）。
6. **外部密码学评审不设为交付门**：owner 2026-12-02 确认按三波开工，未把外部审计列为门；记在 `meta.md`。内部两轴评审与恢复路径的负向用例仍必须完成。

## 设计

### 全局锁序

沿用 ADR-0007:169 的全局顺序与 ADR-0012:120–128 的既有例外，新增表按同样的例外写法插入：

`invitations` → `contacts` → `contact_groups` → `contact_group_members` → `sessions` → `messages` → `conversations` → `message_order` → `delivery_receipts` → `message_quotes` → `meta`

（`conversations`/`message_order`/`delivery_receipts` 紧随 `messages` 是 ADR-0012 已登记的例外，不在这里反转。）

`companion_deletions` 只在 A2 的单写者事务里使用，与 A1 的表不共事务；A2 内部顺序为 `conversations` → `companion_messages` → `companion_deletions` → `meta`。

### S4-A 恢复短语

**编码**：BIP39 英文词表（2048 词，`store/resources/bip39-english.txt`；来源 BIP-0039 官方列表，2026-12-02 取得，SHA-256 `2f5eed53…dbda`，许可证随 BIP 仓库）。24 词 = 256 位熵 + 8 位 SHA-256 校验。生成用 `SecureRandom`；校验失败返回 `InvalidPhrase`，不进入 KDF。

**恢复文件** `recovery.bin`（0600，新增 `StorePaths.recoveryFile`）：

```
magic "YCRP" | version 1 | kdf=1 | memoryKiB u32 | iterations u32 | parallelism u32 | salt 16
| nonceA 12 | cipherA = seal(KDF(phrase), "recovery-master/v1"||header, master 32)
| nonceR 12 | cipherR = seal(KDF(phrase), "recovery-restore/v1"||header, userPrivate 32 || userPublic 32)
| nonceB 12 | cipherB = seal(identityKey, "recovery-view/v1", UTF-8 phrase)
```

- 头部参数在 KDF 前做与 `KeyFile` 相同的范围校验（16–256 MiB、1–10、1–4），越界返回 `UnlockFailed`，不按头部值分配内存。
- `cipherA` 只服务本机解锁；`cipherR` 只服务新设备恢复（user 密钥），不与 master 绑定，因此恢复可以用新的 master。
- `cipherB` 让解锁后的应用在重新输入本机口令后显示短语；短语不以明文落盘。

**生成/确认**：`POST /api/recovery/create`（已解锁；`recovery.bin` 不存在）生成短语与文件，返回 24 词；`meta["recovery-challenge"]` 存 3 个位置与创建时间（TTL 30 分钟、最多 5 次尝试）。`POST /api/recovery/confirm` 校验位置；成功后写 `meta["recovery-ack"]=1` 并清挑战。未确认时 UI 锁在创建流程；`recovery-ack != 1` 时 `GET /api/session` 返回 `recoveryPending=true`。挑战过期或进程重启后，`create` 允许**重新生成一份新短语并覆盖本机恢复文件**；同一 master 不变，因此**旧恢复文件副本 + 旧短语仍能解锁本实例**——界面如实说明「旧副本仍然有效，请销毁」，不声称旧短语已失效。

**再次查看**：`POST /api/recovery/reveal`，要求已解锁且重新提交本机口令；用口令打开 keystore 验证后解 `cipherB`。失败统一 `unlock-failed`。

**导出/导入恢复文件**：`GET /api/recovery/file`（已解锁 + 口令）返回 base64；`POST /api/recovery/file`（仅实例不存在时）接收 base64 写入目标目录，供新设备恢复前导入。

**本机用短语解锁**：`POST /api/unlock` 接受 `recoveryPhrase`。`Store` 新增 `KeySource.RecoveryPhrase`：三件实例工件齐全且 `recovery.bin` 存在时，解 `cipherA` 得 master，按既有路径加载 `identity.bin`。短语错误 = `UnlockFailed`，不创建文件。

**新设备恢复**：`POST /api/recovery/restore`，请求 `{phrase, newPassphrase, recoveryFile?}`：

1. 准入：`data.db`、`identity.bin`、`keystore.bin` 都不存在；`recovery.bin` 可以由请求体写入（或已存在）。
2. 解 `cipherR` 得 user 密钥；生成**新的 master**、新的设备密钥。
3. 临时目录写全 `identity.bin`（Primary，含恢复的 user 密钥）、`keystore.bin`（新口令包住新 master）、`recovery.bin`（`cipherA` 包新 master、`cipherR` 包 user 密钥、`cipherB` 用新 identityKey），再原子改名为正式目录。
4. 建空库，`meta["restored"]=1`。
5. 不恢复历史、设备列表、联系人或分组；恢复前界面逐条说明。

**私钥与短语都丢失**：`GET /api/session` 增加 `keysLost=true`（实例存在但恢复文件与口令都不可用时由用户显式进入该状态）。该状态下禁用「设备配对/吊销/邀请/发送」入口，显示需求原文要求的说明（无法签发设备条目或吊销声明、无法通过 YoChat 向联系人发可验证声明，只能通过其他渠道告知）。另提供 `POST /api/instance/reset`（锁定状态 + `confirmation="重新开始"`）：把四件工件移入 `reset-<epoch>/`，清除 Electron 保存的口令，返回未初始化；文案写「已从当前实例移出，旧副本仍可用原口令打开；不做物理擦除」。

### S4-B 消息删除

**枚举**：`MessageState` 新增 `Deleted`（code 6；`messages.state` 是整数列，不需要改表）。`AppStateRestore.outgoingFromRecord` 跳过 `Deleted`；`MessageRepository` 的列表/搜索/同步只把 `Deleted` 当墓碑，不读正文。

**删除 API**：

- `GET /api/conversations/{id}/messages/delete-preview?before=<ms>&after=<ms>` → `{count, firstAt, lastAt}`（按 `created_at` 范围；会话级为不带时间的全范围）。
- `POST /api/conversations/{id}/messages/delete`：`{messageId? | afterMs?, beforeMs?, propagate: bool}`；`messageId` 与范围二选一。返回 `{deleted, boundary}`，`boundary` 为 `none` / `undelivered` / `undelivered-with-range`。
- 单条删除对**收到的消息**同样适用；范围删除只针对本会话。

**事务**（A1）：按锁序 `messages` → `conversations` → `message_quotes` → `meta`：

1. 选出目标行；`body` 覆盖为密封空字节（AAD 保持 `messageAad`），`state=Deleted`，`sync_seq` 递增（让设备同步把这行作为 `deleted:true` 下发）；
2. `message_quotes` 中 `quoted_conversation_id/device_pub/seq` 指向被删消息的行，`sealed_excerpt` 覆盖为密封空串；
3. 未送达判定：`messages.state ∈ {Pending, Sent}` **且** core 的 `OutgoingState` 为非终态时，向 core 发 `DeleteOutgoing(messageId, sendTombstone = attempts > 0)`；
4. `propagate=false` 时**不递增** `sync_seq`，该删除不进入设备同步。

**未送达边界与缺口**：`DeleteOutgoing` 移除内存消息、取消计时器，不发送任何帧。返回 `boundary=undelivered`，文案为「本机已停止重传；对方是否收到无法确认；若对方尚未收到且你之后又发出消息，对方可能因缺口等待；其余尚未同意删除的本机设备仍可能提供它」。**已知缺口**：不实现同序号撤回帧；「删除后对端不进入缺口等待」这一子句在 S4 不满足。原因：同序号二次投递会撞 `UNIQUE(session_id, device_pub, seq)`，正确做法需要 wire 级撤回语义与棘轮序号规则，属于独立协议 ADR，不在 S4 内假装完成。

**传播到本人设备**：沿用现有 `device_sync` 消息记录游标，不新增删除通道：

- `DeviceSyncService.messageJson` 增加 `"deleted": true|false`；`deleted=true` 时省略 `"body"`；
- `CompanionSyncService.applyMessage` 读到 `deleted=true`：不覆盖 `companion_messages.body`，在 `companion_deletions` 插入/保留 `state='pending'`（已 `dismissed` 的不降级）；
- `DeviceSyncProtocol` 版本保持 1；旧版本同伴收到 `deleted` 字段会忽略它并只更新状态，因此不声称已确认删除——A1 的 ACK 只表示消息同步到 checkpoint，界面不把 ACK 当删除确认。

**A2 确认**：`CompanionHttpApi` 增加（这是对 ADR-0010「只读面」的修订，记入 ADR-0015）：

- `GET /api/deletions/pending`；
- `POST /api/deletions/confirm`（单条或全部）、`POST /api/deletions/dismiss`（单条或全部）。

确认：按 `LogicalKey` 找 `companion_messages`，覆盖 `body` 为密封空串、`state=Deleted`，`companion_deletions.state='applied'`；拒绝：`state='dismissed'`，正文不动，且后续同步不再把它降回 `pending`。A1 不回读 A2 的确认（现有 ACK 不带该状态），两侧短暂不一致属已知约束。

**引用摘要覆盖**：`message_quotes` 的存在使「删除原消息后摘录仍可检索」不成立；本机搜索只扫 `messages.body`，摘录不参与搜索，但删除时仍覆盖摘录，避免 UI 二次展示与将来索引。

### S4-C 联系人分组与引用回复

**分组表**（schema v7）：

```sql
CREATE TABLE contact_groups (
  id BLOB PRIMARY KEY NOT NULL,      -- 32 字节随机
  sealed BLOB NOT NULL,
  version INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE TABLE contact_group_members (
  group_id BLOB NOT NULL,
  user_pub BLOB NOT NULL,
  PRIMARY KEY (group_id, user_pub)
);
CREATE INDEX contact_group_members_user ON contact_group_members(user_pub);
```

- `sealed` 的 AAD = `contact-group/v1` + id(32) + version(i64)，封 `{"name": "..."}`。
- 回滚保护：`meta["contact-group-version/<hex id>"]` 高水位，行版本必须等于高水位。删除分组用墓碑：`sealed` 改封 `{"name":"","deleted":true}`、`version+1`、保留高水位键；读取时过滤 `deleted`。不删行、不删高水位，避免旧记录重新同步把已删分组复活（与 `contacts` 的墓碑同模式）。
- API：`GET /api/groups`、`POST /api/groups`、`POST /api/groups/{id}/rename`、`POST /api/groups/{id}/members`、`POST /api/groups/{id}/remove-member`、`POST /api/groups/{id}/delete`。
- **设备同步**：`DeviceSyncService` 的 records 增加 `groups: [{id, sealed, version, memberPubs: [...]}]`；A2 合并同 id、版本更高者胜，不处理删除（删除只在主设备）。分组内容对联系人不可见：不出现在任何出站 wire 帧（负向断言）。

**引用回复**：

- `DataPayload` 升到 `Version = 3`，`FlagsQuote = 4`；引用块在 order 之后、binding 之前：`authorPub 32 | devicePub 32 | seq u64 | excerpt（string，≤512 字节，按 UTF-8 字符边界截断）`。
- 只有带引用的消息用 v3；不带引用保持 v2。
- **编码在 core**：`AppEvent.UserSend` 增加 `quote: Option[QuoteRef]`；`OutgoingMessage` 增加 `quote`；`AppStep.outboundPayload` 负责编码；`RebindOutgoing` 重编码时带上原 quote，测试断言 rekey 前后 quote 不变。
- **落盘**：`message_quotes(reply_message_id INTEGER PRIMARY KEY, quoted_conversation_id BLOB, quoted_device_pub BLOB, quoted_seq INTEGER, sealed_excerpt BLOB, created_at INTEGER)`，AAD = `message-quote/v1` + reply_message_id；索引 `(quoted_conversation_id, quoted_device_pub, quoted_seq)`。出站消息在 persist 时写；入站消息在应用层解码 payload 后写。重启重建 outgoing 时从该表读回 quote。
- 界面：消息操作「引用」，输入卡显示引用条；渲染只读 `message_quotes`，不回溯原消息（原消息删除后显示「原文已删除」）。

## 失败模式

| 场景 | 行为 |
| --- | --- |
| 短语词数/校验错 | `InvalidPhrase`，不跑 KDF、不读写文件 |
| `recovery.bin` 缺失但请求短语解锁 | `unlock-failed`（不判断短语对错），界面提示先导出/导入恢复文件 |
| 恢复文件头参数越界 | `unlock-failed`，不分配内存 |
| 恢复文件损坏 | `unlock-failed`（失败关闭） |
| 恢复时 `data.db`/`identity.bin`/`keystore.bin` 任一存在 | `bad-request:instance-exists` |
| 恢复中途崩溃 | 临时目录未改名，正式目录仍不存在；重试可继续 |
| 删除事务失败 | 回滚，正文、状态、引用摘要都不变 |
| 删除未送达且尝试过 | 发送 tombstone 帧，推进对端序号 |
| 删除未送达且从未尝试 | 不发帧；返回边界说明 |
| A2 已拒绝后再同步 | `dismissed` 不降级为 `pending` |
| 引用块解码失败 | 整帧 `InvalidEncoding`，不进应用层 |
| 分组名解密失败 | 该分组不可读，其余分组不受影响 |
| 分组高水位不匹配 | 打开实例失败关闭（`StaleGeneration`） |

## 测试规格等价

S4 全部是新增能力，S1 的 16 条行为契约不变。新建 `docs/plans/2026/12/0016-s4-release-completion/test-parity.md`，逐条映射旧测试（`docs/spec/` 中的恢复短语、删除、分组、引用用例）到新测试；没有旧测试的写新契约并说明失败路径。至少包含：

- 恢复：生成/校验往返、错误校验和拒绝、错误短语不落文件、恢复后 user key 相同而 device key 不同、新 master 与旧 `data.db` 不兼容、头参数越界不分配、reset 后旧文件在 `reset-<epoch>/`、短语不出现在日志/通知/崩溃报告（隐私断言）；
- 删除：单条/会话/时间范围与预览条数、墓碑幂等、正文与摘录覆盖后搜索不命中、未送达取消重传且尝试过时发 tombstone、删除后重启不再发送、A2 确认前不删除、拒绝后不再 pending、v6→v7 迁移在填充夹具上通过；
- 分组：密封往返、AAD 绑定版本（改版本解不开）、成员增删、跨重启与跨设备保留、出站帧不含分组名；
- 引用：v3 编解码、v1/v2 仍可解码、摘录超长按字符边界截断、rekey 重编码保留引用、引用目标删除后摘录为空。

## 性能门

不新增阈值：1,000 条两进程 <5s、10,000 条协议回放 <50s、10,000 条两进程 <60s、空闲内存 ≤800MB、十万条搜索门（ADR-0013）全部复用。新增索引与查询同提交：

- `message_quotes(quoted_conversation_id, quoted_device_pub, quoted_seq)`；
- `companion_deletions(state)`；
- `contact_group_members(user_pub)`。

删除预览、墓碑列表、待确认列表各自给 `EXPLAIN QUERY PLAN` 断言，不允许全表扫描。恢复的 Argon2id 参数与口令路径一致。

## 取代的旧文档

取代 `docs/plans/2026/11/0015-s3-release-mvp/design.md`「延后 18 条」中的 12 条；其余 6 条继续延后。ADR-0015 取代 ADR-0010 §3「A2 只读」的绝对表述（仅限删除确认这一处）；ADR-0007 的 2026-12-02 修订取代其「不做恢复短语」的排除项。

## 验收

1. **恢复**：创建实例 → 生成短语 → 抄写确认（不确认不能进主界面）→ 导出恢复文件 → 锁定 → 短语解锁 → 联系人与历史可见；错误短语失败且文件不变；新目录导入恢复文件 + 短语恢复后 user 公钥相同、device 公钥不同、库为空；reset 后旧文件在 `reset-<epoch>/` 且口令不再被记住。
2. **删除**：单条删除已送达消息 → A2 待确认出现一条 → 确认后 A2 正文不可读、搜索不到；拒绝后正文保留且不再出现；会话级与时间范围删除前显示条数与范围；删除未送达消息后不再重试，并按已知缺口如实提示「对方可能因缺口等待」，不声称已解决。
3. **分组**：创建/改名/加成员/按分组筛选、重启后保留、第二台设备出现同名同成员分组；对端任何帧不含分组名。
4. **引用**：引用发送，双方看到摘录与正文；rekey 后仍带引用；删除原消息后摘录显示「原文已删除」且不可检索。

命令：`./mill core.test store.test server.test ui.fastLinkJS`，再跑 `server.e2e`、`server.s2e2e`、`server.s3e2e`、`store.searchbench`；全量 `./check.sh` 交付前跑一次。
