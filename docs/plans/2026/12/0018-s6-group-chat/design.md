# Plan 0018 design：S6 群聊

- Status: **frozen**（2026-12-03；两轴评审 P1=0）
- 前序：ADR-0003、ADR-0006、ADR-0007、ADR-0008、ADR-0010/0011、ADR-0012、ADR-0015、ADR-0016、ADR-0017、**ADR-0018（群成员、角色与收敛）**、**ADR-0019（群消息通道与投递）**
- 来源：`docs/spec/product/group-chat.md` 的 8 条需求；`.scratch/s6-group-chat/spec.md`
- 范围：桌面（Electron + 浏览器）；relay-only；S6-A/B/C 三波；不做手机端、直连、群内文件

## 规模与交付边界

基线（2026-12-03，`0e6abe7`，生产只计 `core store transport files server ui` 的 `*/src`，测试计 `*/test`）：生产 31,020 行、测试 11,903 行、表 25 张（S1–S4 的 17 张 + S5 的 8 张）。

| 维度 | 需求给的 | 本计划产出 | 倍率 |
| --- | --- | --- | --- |
| 需求条数 | 群聊 8 条 + 2 个用例 | 8 条全部采纳（A3 / B4 / C1） | 1× |
| 表数 | 0（现 25） | +7：`groups`、`group_ops`、`group_invites`、`group_blocks`、`group_received`、`group_author_clock`、`group_watermarks`；另给 `messages` 加 3 个可空列 | n/a（基线 0） |
| 组件数 | 0 | +4 个界面区域：群列表与建群、群会话、成员管理、群邀请 | n/a（基线 0） |
| 配置项 | 0 | +3 个常量（不是用户配置）：成员上限 16、op 日志上限 256、邀请有效期 7 天 | n/a（基线 0） |
| 工程师日 | 未给 | A 8–10、B 8–10、C 6–8（估算） | — |
| 发布波次 | 1 | 3（A / B / C） | 3× |

- **波次 3×**：A 落载荷 v5、群实体、建群/邀请/接受与群消息；B 落 op 日志、角色、增删/退出/解散与收敛；C 落拉黑、缺口重发、群名、规模上限与性质/性能门。A 的成员集合在建群后固定可用，B 才开放变更；三波可分别回退。
- **不新建 Mill 模块**：`core` 放 v5 载荷与 `GroupOps` 纯折叠；`store` 放七张表与仓库；`server` 放 `GroupService`、路由与 JSON；`ui` 放群界面。`server` 现 8,504 行、`store` 8,513 行，均超 8,000 行模块上限；本计划把群代码放新文件，并在结项前把 `store` 的群仓库独立为 `GroupRepository.scala`，`server` 的群服务独立为 `GroupService.scala`；模块上限的存量超限在 `impl.md` 记为观测，不借 S6 做无关拆分。
- **行数估算**（观测，不是门）：`core` +500–700（v5、GroupOps、事件字段），`store` +900–1,200（七张表、仓库、v9 迁移），`server` +900–1,200（GroupService、路由、JSON、executor 接线），`ui` +700–1,000（群列表、面板、成员、邀请），`transport` 0。生产合计 +3,000–4,100；测试 +1,500–2,200。结项回填实测。

## 状态与前序

S1–S5 已实现并推送（`b1b5302`）。S6 复用：

- S1 的会话棘轮、先落盘再发、ACK、有界重试、rekey、重启恢复与删除。
- S2b 的 `PeerDeviceList` 与主设备识别：群消息只发给每个成员的主设备。
- S4 的联系人分组与拉黑：全局拉黑复用 `blocked_peers`。
- S5 的 `messages` 扩展方式（列 + 行级仓库 + schema 迁移），不新建第二套消息存储。

## 背景与缺口

1. `DataPayload` 最高 v4，没有群标识、作者序号或控制消息。
2. 没有群实体、成员日志、邀请、角色或群内拉黑。
3. UI 只有一对一会话与联系人分组（本地标签），没有群会话。
4. 群聊 8 条需求在 `requirements.md:174–181` 与 `docs/spec/product/group-chat.md` 中一直是后续阶段；S4/S5 均明确不做。
5. 现有 `server`/`store` 模块已超 8,000 行；群代码必须独立成文件，不扩大既有大类。

## 目标

- S6-A：从联系人建群、邀请 + 接受；群会话出现在列表；群消息逐成员加密、作者序号去重、乱序可显示、缺口可检测；新成员读不到加入前消息；A2 与设备同步不误显示群正文。
- S6-B：Owner / Admin / Member 三种角色；管理员增删成员；Owner 任免管理员、解散群；成员自行退出；成员变更以签名 op 日志传播、全序折叠、并发收敛；加入/移除/退出以只读事件呈现；移除后其余成员停止发送。
- S6-C：群内拉黑（本群/全局）；缺失消息的请求重发与「无法补齐」说明；群名修改；16 人上限与 256 op 上限的执行与提示；并发性质测试与 16 人群性能观测。

## 非目标与已知约束

- 群头像、公告、二维码、公开群、按链接加群；所有权转让；群内文件、群内引用、群内删除的跨成员语义；已读回执、@、置顶、免打扰。
- 非联系人入群；手机端、直连；Windows/自动更新/安装包矩阵。
- 单用户一台主设备参与群；A2 不显示群（草案中的 A2 只读投影缩窄，写入已知缺口）；发送者其他设备不参与。
- 移除/退出不是瞬时切断；拉黑不补齐；新成员无历史；快照丢失使 `group_watermarks` 基线缺失时，加入前区间与首次缺失不可区分；op 日志 256 条上限后 `create/add/set-role/rename` 停止，`remove/leave/dissolve` 仍可用。
- 中继可推测「这些设备可能同群」，但看不到群名、成员关系与正文。
- 搜索不覆盖群消息；未读数与会话排序不在 S6（群列表按最后消息时间排序，未读仍为 `false`）。

## 设计

### 1. 模块与数据流

```
ui/ ──HTTP/SSE──> server/GroupService ──> store/GroupRepository ──> SQLite
                    │        │
                    │        └── core/GroupOps（签名、折叠）
                    └──> AppRuntime.sendMessage(group=GroupMeta) ──> core/AppStep（v5 编码、会话棘轮）
                                                                  └──> transport（现有 Data 帧）
```

- 群消息与控制消息全部走现有会话与中继；`GroupService` 负责成员集合、邀请、op 折叠、缺口与重发。
- `AppStep` 只增加 v5 载荷、`GroupMeta` 透传与入站拉黑过滤；不保存群成员状态。
- `store` 保存 op 日志、邀请、拉黑、去重索引与作者序号时钟；`groups` 是折叠快照缓存。

### 2. 群实体与 op

见 ADR-0018 §1–§3。`core/GroupOps.scala`：

```scala
enum GroupRole: Owner, Admin, Member
enum GroupOpKind: Create, Add, Remove, Leave, SetRole, Rename, Dissolve

final case class GroupOp(
  groupId: ByteVector, opId: ByteVector, kind: GroupOpKind,
  authorUser: Ed25519Public, authorDevice: Ed25519Public, lamport: Long,
  targetUser: Option[Ed25519Public], role: Option[GroupRole], name: Option[String],
  proof: Option[GroupAddProof], signature: ByteVector
)
final case class GroupAddProof(inviteId: ByteVector, acceptSignature: ByteVector)

final case class GroupState(
  id: ByteVector, name: String, owner: Ed25519Public,
  members: Map[Ed25519Public, GroupRole], dissolved: Boolean
)

object GroupOps:
  def create(groupId, opId, authorUser, authorDevice, lamport, name, privateKey): Either[CoreError, GroupOp]
  def add(...), remove(...), leave(...), setRole(...), rename(...), dissolve(...)
  def encode(op): ByteVector
  def decode(bytes): Either[CoreError, GroupOp]
  def verify(op): Boolean
  def fold(ops: Iterable[GroupOp]): Option[GroupState]   // None = no valid create
  def canonicalOrder(ops): Vector[GroupOp]
```

- 签名使用现有 `Ed25519` 原语；`signature` 覆盖 `encodeWithoutSignature`。
- `fold` 是纯函数；服务端在每次读写后调用，不在数据库里维护可写成员表。`add` 的 `proof` 由目标用户的接受签名构成，折叠时验证；没有有效接受的 `add` 在所有成员处被忽略。
- 上限只作用于 `create/add/set-role/rename`；`remove/leave/dissolve` 始终处理，保证日志满后仍能退出、移除与解散。
- 事件投影：`GroupOps.events(ops)` 返回按全序的 `GroupEvent(kind, actor, target, role, name, lamport)`，供群视图显示「X 加入/退出/被移除/角色变更/群名变更/群解散」。

### 3. v5 载荷与 `GroupMeta`

见 ADR-0019 §1–§2。`core/DataPayload.scala` 增加：

```scala
enum GroupKind: Chat, Snapshot, Invite, InviteAccept, InviteReject, ResendRequest
final case class GroupEnvelope(groupId: ByteVector, kind: GroupKind, authorSeq: Long)
final case class DataPayload(..., group: Option[GroupEnvelope] = None)
```

- `DataPayload.encode`：`group.isDefined` → v5；不允许与 quote/file 同用。
- `DataPayload.decode`：v5 必须带 Group；`groupId` 必须 16 字节；chat 的 `authorSeq ≥ 1`，控制消息为 0。
- `BufferedMessage` / `OutgoingMessage` 增加 `group: Option[GroupEnvelope]`；`AppStep` 在 `UserSend` 与 `outboundPayload` 透传；`outboundPayload` 在 `seq == 1` 时照常生成 binding。
- `AppStateRestore` 从 `messages.group_id/group_author_seq/group_kind` 重建 `OutgoingMessage.group`；入站重放不需要群状态。

### 4. 发送路径

`server/GroupService.sendChat(groupId, body)`：

1. 读 `groups` 快照 + `fold(ops)`，要求未解散且自己是成员；正文非空、≤262,144 字节。
2. 独立短事务在 `group_author_clock` 分配 `authorSeq`（先于任何消息写事务）。
3. 对每个其他成员：从该成员签名的 `PeerDeviceList` 取 `role=Primary` 且未吊销的设备（列表缺失时退回联系人记录的主设备），再找 `conversations` 中 `peer_user_pub = member` 且对应会话对端为该设备的记录；没有则记 `unreachable`。有则调用 `runtime.sendMessage(conversationId, body, group = Some(GroupMeta(groupId, Chat, authorSeq)))`，收集 message id；单个失败不影响其余。
4. 返回 `{authorSeq, sent: [...], unreachable: [...]}`；界面显示「已发送给 N/M，M 稍后重试」。

控制消息（邀请、快照、接受、拒绝、重发请求）复用同一 `sendMessage` 路径，`groupKind` 不同，`authorSeq=0`；正文为 `GroupOps`/邀请/请求的规范编码。

### 5. 接收路径

- `AppStep` 解密 v5 后构造 `BufferedMessage(group=...)`；若 `kind=Chat` 且（本群拉黑作者 或 全局拉黑作者）→ 不产生 `PersistInbound`，但会话棘轮与 ACK 照常推进。
- 其他群消息走既有 `PersistInbound`；`AppEffectExecutor` 写 `messages`，聊天再写 `group_received`（`INSERT OR IGNORE`），重复则复用已存在的 message id。
- 持久化成功后，executor 调用 `GroupService.handleInbound(message)`（通过注入的回调）；`GroupService` 处理：
  - `Snapshot`：解码 ops 与作者基线、逐条验签、按 opId 幂等入库、重新折叠、更新 `groups` 快照；若快照包含自己且本地无群则创建群；若自己被移除/群解散则标记本地状态。快照包含每个作者的 `authorSeq` 基线；若自己是新成员，写入 `group_watermarks`，缺口检测从 `baseline+1` 开始。
  - `Invite`：验签邀请者、校验成员关系、写 `group_invites(direction=incoming)`；界面显示待接受邀请。
  - `InviteAccept`：验签接受者、匹配 outgoing invite、过期检查、生成 `add` op、广播快照。
  - `InviteReject`：匹配 outgoing invite 并标记拒绝。
  - `ResendRequest`：验签请求者、校验其仍是成员、校验每个序号严格大于该请求者的 `group_watermarks` 基线（无基线按 0）、从本地任意一份副本取正文、对每个缺失序号重发一份（新会话 seq，同 authorSeq）。低于等于基线的序号拒绝，防止新成员取得加入前历史。
- `handleInbound` 的失败不阻塞 ACK：控制消息已落盘，下一次解锁或任何新快照会重放；所有处理按 op id / invite id 幂等。
- 解锁后 `GroupService.reconcile()` 扫描 `messages.group_kind != null` 的控制消息，重放未处理的 op/邀请，保证重启后收敛。

### 6. 成员 API 与权限

`GroupService` 在生成 op 前做**即时校验**（给用户可见错误），`fold` 再次校验（收敛与防篡改）：

| 操作 | API | 允许者 |
| --- | --- | --- |
| 建群 | `POST /api/chat-groups` | 任何已解锁用户；成员至少含自己，最多 16 人 |
| 邀请 | `POST /api/chat-groups/<id>/invite` | Owner / Admin |
| 接受/拒绝 | `POST /api/chat-groups/invites/<id>/accept|reject` | 被邀请人 |
| 移除 | `POST /api/chat-groups/<id>/members/remove` | Owner/Admin 移除任意非 Owner（含 Admin） |
| 任免 | `POST /api/chat-groups/<id>/members/role` | Owner |
| 退出 | `POST /api/chat-groups/<id>/leave` | 成员；Owner 只能解散 |
| 改名 | `POST /api/chat-groups/<id>/rename` | Owner / Admin |
| 解散 | `POST /api/chat-groups/<id>/dissolve` | Owner |
| 拉黑/解除 | `POST /api/chat-groups/<id>/block|unblock` | 成员本人，只影响本机 |
| 发消息 | `POST /api/chat-groups/<id>/messages` | 成员 |
| 请求重发 | `POST /api/chat-groups/<id>/resend` | 成员 |

每次成员变更生成一条 op，追加后**广播完整快照**给全部成员（包括新成员）。快照是幂等的，丢失的单条 op 会被下一次快照修复；这也是新成员获得历史的唯一途径（不含聊天历史）。追加后重新折叠并与预期状态比较；若 op 因全序位置或权限被忽略，API 返回 `op-ignored` 并在界面显示，而不是假装成功。

### 7. 存储

Schema v9 新建七张表，见 ADR-0018 §7 与 ADR-0019 §9。`GroupRepository` 提供：

- `createGroup/loadGroup/listGroups/updateGroupSnapshot`
- `appendOp/listOps`
- `createInvite/listInvites/loadInvite/updateInviteState`
- `blockGroupPeer/unblockGroupPeer/listGroupBlocks`
- `recordReceivedGroupMessage`（返回是否新插入）
- `nextAuthorSeq(groupId, userPub)`
- `listGroupMessages(groupId, limit)`、`listGroupEvents(groupId)`、`groupGaps(groupId)`

迁移 v8→v9：新建七张表；`messages` 加三列；建索引 `messages_group(group_id, group_author_seq, id)`、`messages_group_author(group_id, author_pub, group_author_seq)`；`schema_version=9`。旧库自动迁移，不回退。

### 8. 消息查询与展示

- `messagesJson(conversationId)` 与 `listRecentMessages` 加 `group_id IS NULL`，群消息不出现在一对一会话。
- `DeviceSyncService` 跳过 `group_id IS NOT NULL` 的消息，A2 不误显示。
- `GET /api/chat-groups/<id>/messages?limit=200` 返回：
  - `messages`：按 `(created_at, id)` 排序；发送方副本按 `(author_pub, group_author_seq)` 去重；
  - `events`：由 op 日志投影的成员事件；
  - `gaps`：每个作者的缺失序号与数量，下限为 `max(baseline+1, minSeen)`；被本群或全局拉黑的作者不参与；
  - `members`：当前成员、角色、显示名（联系人别名优先）。
- 群列表 `GET /api/chat-groups`：每个群的 id、当前名字、角色、成员数、最后聊天时间、待处理邀请数。
- `messages` 的三个新列是明文路由元数据：`group_id` 标识群、`group_author_seq` 用于排序与去重、`group_kind` 区分聊天与控制；正文仍按 ADR-0007 用消息密钥密封，AAD 不变（不把 `group_id` 加入旧行 AAD，否则无法迁移旧库）。`groups.sealed_name`、`group_ops.sealed_op`、`group_invites.sealed_meta` 按 ADR-0018 §7 的 AAD 密封。
- 状态 JSON 增加 `chatGroups` 与 `groupInvites`，UI 首屏即可显示。

### 9. 失败模式与限流

- 发送：每个成员独立；失败记 `unreachable`，不回滚其他成员。
- 邀请/接受：过期、非联系人、群满、非成员、越权都返回明确错误码；界面可见。
- 签名失败、groupId 不匹配、字段越界：静默丢弃该控制消息，不落盘、不回帧。
- op 日志 256 条上限只计 `create/add/set-role/rename`：达到后这些变更返回 `group-ops-full`；`remove/leave/dissolve` 始终可用，已有群继续聊天。
- 删除群历史（只由「删除本群历史」动作触发，解散不触发）：删除该群的 `messages` 行与 `group_received` 行；保留 `group_author_clock`、`group_ops` 与 `group_watermarks`，防止序号回退与成员状态丢失。解散群保留历史，不删除任何行。
- 单条聊天正文上限沿用 `DataPayload.MaxBodyBytes` 262,144 字节；邀请/快照/请求正文上限 200,000 字节。
- 群消息去重表按群删除；删除群历史时一并清理 `group_received` 与 `group_author_clock`？不：clock 保留以防序号回退；`group_received` 在消息删除后保留逻辑键，防止重发被重新显示；两者随群删除清理。

### 10. UI

- 侧栏「通信」列表在联系人会话下方增加「群聊」区：群名、成员数、最后消息时间；顶部「+」可选择「添加联系人」或「建群」。
- 建群对话框：群名、从联系人多选（显示与所有已选成员是否互为联系人），提交后显示「已发送 N 份邀请」。
- 群会话：标题为群名与成员数；消息气泡显示作者名（本人显示「我」）；系统事件行显示加入/退出/移除/角色变更/改名/解散；缺口横幅显示「缺少来自 X 的 N 条消息」与「请求重发」，无法补齐时显示明确说明。
- 成员面板：成员列表与角色；Owner 可任免管理员、移除成员、解散；Admin 可邀请与移除 Member；成员可退出；自己不能移除自己（用退出）。
- 邀请：列表顶部与群列表显示待接受邀请；接受前提示「需要与全部现有成员互为联系人」，缺关系时禁用接受并说明原因。
- 群内拉黑：成员行菜单「在本群拉黑 / 全局拉黑」；解除后提示「拉黑期间的消息不会自动补齐」；拉黑期间不显示该成员的缺口横幅。
- A2（readOnly）不显示群入口。

## 测试规格等价

S6 全部为新增能力，不改 S1 的 16 条行为契约（`server/test/src/yochat/server/e2e/S1E2E.scala`）。旧实现的群聊测试（数量未核）只作行为参考；群聊 8 条在 `docs/plans/2026/11/0001-yochat-rewrite/test-parity.md` 中一直标为未移植，S6 另建 `test-parity.md`，逐条映射到新测试。

每条核心保证至少一条负向用例：

- 加密边界：非成员收不到帧；被移除成员在移除 op 传播后不再收到新消息；新成员没有加入前消息。
- 去重：同一 authorSeq 经不同会话重发只显示一次；重复会话帧不产生第二行。
- 缺口：人为丢弃 2 条 → `gaps` 报告 2 条；请求重发后补齐；作者离线时显示无法补齐。
- 拉黑：本群拉黑后消息不落盘（消息表与 `group_received` 均不增长）、不显示；其他共同群不受影响；全局拉黑跨群生效。
- 权限：Admin 不能移除 Admin/Owner、不能任免；Owner 不能被移除；非成员不能发消息；解散后所有写操作拒绝。
- 收敛：任意并发 op 序列与任意投递顺序，静止后成员集合、角色、群名一致；`dissolve` 终态。
- 邀请：过期、非联系人、群满、重复接受各自拒绝并给出错误码。
- 兼容：v1–v4 载荷解码不变；v5 无 Group 标志、groupId 非 16 字节、chat 序号为 0 均拒绝。

## 协议模型

Q1–Q6 不变。v5 是现有 `DataPayload` 的载荷扩展，不改变 `MessageKind`、中继载荷或 S1 的发送/ACK/缺口状态机；成员 op 折叠、作者序号去重与缺口检测由 Scala 属性测试与状态机测试覆盖，不新增 Quint 模型。理由是群语义落在应用层日志折叠，不在传输协议状态机内；若 owner 要求模型级证明，另立一轮并签字。

## 性能门

本节的测量口径（判据主机、拓扑、回执字段、功能入口与门的关系）由 ADR-0021 修订；阈值不变。

- 现有门不变：1,000 条两进程 <5s、10,000 条协议回放 <50s、10,000 条两进程 <60s、空闲内存 ≤800MB、S5 文件门不回归。
- 新增 `server.groupE2E`（功能）与 `server.groupPerf`（观测）：
  - 16 人群、1,000 条消息的端到端完成时间 <120s（硬门；本机中继口径，单条消息 15 份密文）；
  - 发送 1 条消息的加密份数与字节数（应等于 15 份，不含自己）；
  - 进程 RSS 增量；
  - 进程 RSS 增量中位 ≤400 MiB；记录数值到 `tmp/checks/`。若 16 人门无法在本机达标，按 R2/R6 降级为观测并在 `impl.md` 写明，不静默放宽。
- 1k/10k 一对一门必须复跑通过；群门单独跑，不与一对一混算。

## 取代的旧文档

本计划与 ADR-0018/0019 取代 `docs/spec/product/group-chat.md` 中「实现阶段开始前再澄清」的六项待确认，并取代 `docs/references/2026-11-20-yochat-reference-study/requirements.md` 的 D 批群聊 8 条作为待办的地位。产品规格仍是只读需求快照；S1–S5 的行为契约与 ADR 不变。

## 验收

1. A、B、C 三人两两互为联系人；A 建群并邀请 B、C；B、C 接受后群成员为 3 人，各自看到群会话与系统事件。
2. A 发 3 条群消息，B、C 各收到 3 条且显示作者；重启任一进程后消息与成员仍在；乱序投递不改变最终显示。
3. 人为丢弃 B 的 1 条消息，B 的群视图显示缺口；点「请求重发」后补齐；A 离线时显示「稍后重试」。
4. 管理员 B 邀请 D；D 与全部成员互为联系人时接受成功；D 看不到加入前的消息；D 加入后 A 发的消息 D 能收到。
5. B 移除 C；C 在观察到移除后不能再发；A 在观察到移除后不再向 C 发送；移除前的在途消息仍可能到达（记录为已知约束）。
6. B 任免 D 为管理员被拒绝（只有 Owner 可以）；A 任免 B 成功；B 移除另一管理员 C 成功（规格未禁止）；A 不能被 B 移除。
7. C 自行退出；其余成员看到退出事件；C 之后收不到新消息。
8. D 在本群拉黑 B：B 的消息到达本机但不落盘、不显示；D 在共同群 E 中仍能看到 B 的消息；改为全局拉黑后 E 中也看不到。
9. A 改名，B、C、D 收敛到新名字；A 解散群，所有成员看到终态，发送与成员操作被拒绝。
10. 并发 op 性质测试通过；16 人群 1,000 条消息的 `groupE2E` 与 `groupPerf` 回执存在；`./check.sh` 全绿。

## 工单拆分

S6-A：v5 载荷与 GroupMeta（1）、schema v9 与群仓库（2）、GroupOps 创建/邀请/接受（3）、群消息发送/接收/去重（4）、群 API 与 UI 列表/会话（5）、A/B/C 建群与群消息 E2E（6）。

S6-B：op 日志折叠与角色（1）、快照广播与成员 API（2）、移除/退出/解散边界（3）、成员 UI 与系统事件（4）、并发性质测试（5）。

S6-C：群内/全局拉黑（1）、缺口检测与重发（2）、群名与上限（3）、16 人群性能观测（4）、完整 E2E 与门回执（5）。
