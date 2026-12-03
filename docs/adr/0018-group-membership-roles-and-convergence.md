# 群成员、角色与收敛

**状态**: accepted (2026-12-03)。Plan 0018 设计冻结；S6 的成员与权限决定。§7 `group_watermarks` 的缺口下限由 ADR-0020 修订。不改变 S1–S5 的行为契约。

**前序**: ADR-0003（v1 范围）、ADR-0006（加密）、ADR-0007（存储与密钥）、ADR-0010/0011（S2 设备边界）、ADR-0015（S4 删除与分组）、ADR-0016（S5 平台边界）、ADR-0017（文件协议）。

## 背景

`docs/spec/product/group-chat.md` 要求：所有者、管理员、成员三种角色；管理员增删成员；只有所有者任免管理员与解散群；所有者不能被移除；成员可自行退出；成员变更在没有中心协调者时最终收敛；并发成员变更以性质测试验证。现有仓库只有一对一联系人、分组（contact groups）与设备列表，没有群实体、成员日志或群消息通道。

产品规格刻意没有固定并发语义、规模上限与加群流程，要求在该阶段开始时给出有依据的数值（规模上限）与明确结论（并发语义、加群流程）。Plan 0018 的六项建议由 owner 在 2026-12-03 的「按三波次做完」指令中采纳：成员两两互为联系人、上限 16、邀请 + 接受、所有者只能解散不能退出、群内文件/引用不进 S6、群名由所有者与管理员修改。

## 决策

### 1. 群是签名操作日志，不是可变成员表

- 群标识 `groupId` 为 16 字节随机值；成员变更是 `GroupOp` 的序列，每条 op 由发起者的**用户私钥**签名。
- op 固定字段：`version u8=1 | kind u8 | groupId 16 | opId 16 | authorUser 32 | authorDevice 32 | lamport u64 | targetUser 32 | role u8 | nameLen u16 | name | proofLen u16 | proof | signature 64`。签名覆盖签名前的全部字节；`targetUser` 无目标时全零，`name` 由 create 与 rename 使用，其余 op 为空；`proof` 仅 `add` 使用。
- op 类型：`create=1`、`add=2`、`remove=3`、`leave=4`、`set-role=5`、`rename=6`、`dissolve=7`。
- 所有成员保存**全部** op；成员集合、角色与群名由 `fold(ops)` 计算，不存第二份可写的成员表。数据库里的 `groups` 行只是由 op 计算出的快照缓存，用于列表与授权快速判断；冲突时以 op 为准。

为什么不能复用现有机制：

- 联系人分组（S4 `contact_groups`）是本人设备上的本地标签，没有签名、没有跨成员传播、没有并发语义；它不是成员关系。
- 设备列表（S2b）是单用户对自己的设备签名，不能表达多个用户之间的授权。
- 中心协调者不存在，所以必须用可交换、可重放的日志；用「最后写入者赢」的成员表在并发增删下不收敛。

### 2. 折叠规则

折叠输入按 `(lamport, opId 的十六进制字典序)` 全序排列；同一序对所有成员一致。

1. `create`：仅当状态为空时生效。作者成为所有者，成员集合 `{作者: Owner}`，群名取自 op。第二个 `create` 被忽略。
2. `add`：作者须为 Owner 或 Admin；目标不能已是成员；成员数已达上限时忽略；`proof` 必须包含 16 字节 `inviteId` 与 64 字节接受签名，签名由目标用户私钥对 `"yochat-group-accept-v1" | groupId | inviteId | targetUser` 生成，验证失败则忽略。新成员角色为 Member。这样「邀请 + 接受」由折叠强制，而不是只靠客户端自觉。
3. `remove`：Owner 与 Admin 都可移除任何非 Owner 成员（包括其他 Admin）；不能移除 Owner。目标必须在群内。产品规格只禁止移除所有者，未禁止管理员互相移除；把 Admin 的权限额外收紧会超出来源。
4. `leave`：作者是成员且不是 Owner；从成员集合移除。Owner 的离开只能通过 `dissolve` 表达——这是对 REQ_20260918_MGYFJHW22Y328MPW 的有意收窄（owner 2026-12-03 采纳「所有者只能解散」），不是来源推论。
5. `set-role`：仅 Owner 可发起；目标必须是成员且不是 Owner；角色只能是 Admin 或 Member。Owner 固定为创建者，不转让。
6. `rename`：Owner 或 Admin 可发起；名字按 UTF-8 计算 ≤120 字节，非空，不含控制字符。按全序后者覆盖前者。`create` 的名字适用同一条校验；不合法则 `create` 无效。
7. `dissolve`：仅 Owner 可发起；置终态。终态之后的所有 op 都被忽略，但保留日志。

上限规则：折叠按全序遍历全部 op；`create/add/set-role/rename` 计入 256 条上限，达到上限后这些 op 被忽略；`remove/leave/dissolve` 不计入上限且始终处理。这样即使日志达到上限，非 Owner 成员仍能退出、管理员仍能移除成员、Owner 仍能解散群；Owner 不能退出是上面的有意收窄。
8. 任一 op 的签名验证失败、`groupId` 不匹配、字段越界、或按上述规则无权限，都在折叠时被忽略；忽略是确定性的，不产生成员间分歧。

`lamport` 由作者在本地 `max(已见 lamport) + 1` 生成。并发 op 可能被排在与其因果意图相反的位置（例如 `add` 之后的 `remove` 排到 `add` 之前，于是 `remove` 因目标不在群内被忽略）；这是全序裁决的确定结果，写入已知约束。

### 3. 上限与历史

- 成员上限 16（含 Owner），邀请与 `add` 同时执行。逐人扇出使每条群消息的加密份数与成员数线性相关；16 人 × 1 台主设备 = 15 份密文/条。上限在折叠与 API 两层执行；超限时 `add` 被忽略、邀请被拒绝并给出可见错误。
- op 日志上限 256 条（只计 `create/add/set-role/rename`）。超过上限后这些 op 在全序中被忽略；`remove/leave/dissolve` 始终处理。快照大小限制在约 128 KiB 以内。
- 新成员通过邀请收到邀请时的完整 op 日志；加入后通过每次成员变更广播的**完整快照**补齐。不做历史消息补发，见 ADR-0019。
- 日志丢失无法从其他成员恢复时，群进入「成员状态不完整」的可见状态：本地显示已知成员与最后一次完整折叠结果，禁止发起新的成员变更，允许继续发消息（接收者集合按本地已知成员计算）。这是已知约束，不假装自愈。

### 4. 邀请与加入

- 建群：创建者只从自己的联系人中选人；`POST /api/chat-groups` 生成 `create` op（只含创建者）并向被选联系人发送邀请。邀请是群控制消息，包含邀请 id、完整 op 快照与邀请者签名。
- 被邀请人接受前，本机检查：邀请者是自己联系人、自己是邀请者联系人（由邀请者发送邀请这一事实与本地联系人双向确认共同保证）、且与快照中的每个现有成员都互为联系人（本机只能核对自己的联系人列表；缺失时明确提示并允许拒绝或暂缓）。检查不通过则拒绝。
- 接受：被邀请人签名 `invite-accept` 控制消息发给邀请者。邀请者校验签名与未过期的待处理邀请后，生成 `add` op 并广播完整快照；被邀请人在收到含自己的快照后才有群状态。
- 拒绝：签名 `invite-reject` 发给邀请者；邀请者本地把该邀请标为已拒绝，群内不产生任何 op。
- 邀请 7 天过期；过期后接受被拒绝，邀请者需重新邀请。
- 管理员与所有者都可邀请；被邀请人加入后的角色为 Member。

### 5. 退出、移除与权限的现实边界

- 成员退出或移除后，其余成员在观察到该 op 之后不再把新群消息发给该成员。观察之前的在途消息仍可能到达并被解开；不承诺「移除即瞬时不可读」，与设备吊销传播同类。
- 被移除成员的本机在观察到移除后不再显示该群，也不再接收新消息；已落盘的历史保留到用户删除。
- 所有者不能被其他人移除；所有者只能解散群。解散后所有成员看到终态，不能再发消息或改成员；已落盘历史保留。
- 角色变更只影响后续操作；已被接受的在途邀请不因邀请者被降级而失效，但 `add` op 会按折叠时的权限重新校验，无效则被忽略。

### 6. 与联系人边界的关系

- 群成员必须两两互为联系人。这是 S6 的硬边界：逐人扇出复用现有会话棘轮，前提是每对成员之间已有会话；否则需要新的「群介绍/无联系人建会话」协议，成本和风险都超出 S6。
- 建群时创建者只能选自己的联系人；被邀请人接受前核对与全部现有成员的联系人关系。两者合起来保证成员两两互为联系人。
- 非联系人入群登记为后续输入，不在 S6 偷跑。

### 7. 存储与锁序

Schema v9 新增八张表：

| 表 | 列 | 说明 |
| --- | --- | --- |
| `groups` | `id` PK、`owner_pub`、`sealed_name`、`version`、`dissolved`、`created_at`、`updated_at` | 折叠结果的快照缓存；`sealed_name` AAD = `"yochat-store/group-name/v1" \| group_id` |
| `group_ops` | `group_id`、`op_id`、`author_pub`、`lamport`、`sealed_op`、`created_at`，PK `(group_id, op_id)` | `sealed_op` AAD = `"yochat-store/group-op/v1" \| group_id \| op_id`；索引 `(group_id, lamport, op_id)` |
| `group_invites` | `invite_id` PK、`group_id`、`direction`、`peer_user_pub`、`state`、`sealed_meta`、`created_at`、`updated_at` | `sealed_meta` 含 op 快照与显示名；AAD = `"yochat-store/group-invite/v1" \| invite_id \| direction`；索引 `(group_id, direction)`、`(peer_user_pub, state)` |
| `group_blocks` | `group_id`、`user_pub`、`created_at`，PK `(group_id, user_pub)` | 本群拉黑，只在本机 |
| `group_messages` | `message_id` PK、`group_id`、`author_pub`、`device_pub`、`author_seq`、`kind`、`direction`、`created_at` | 群消息的明文路由元数据（替代 `messages` 上的三列）：`direction = 1` 的部分唯一索引保证入站逻辑键唯一；1:1 列表、搜索与删除以 `NOT EXISTS` 排除 |
| `group_received` | `group_id`、`author_pub`、`device_pub`、`author_seq`、`message_id`、`received_at`，PK 四元组 | 入站群消息逻辑去重 |
| `group_author_clock` | `group_id`、`user_pub`、`next_seq`，PK `(group_id, user_pub)` | 作者序号原子分配；先分配后逐成员写消息 |
| `group_watermarks` | `group_id`、`user_pub`、`baseline_seq`，PK `(group_id, user_pub)` | 新成员加入时各作者的当前序号基线（含各作者已发出的最大 `authorSeq`，不分收发方向）；缺口检测下限 = `max(baseline+1, minSeen)` |
| `group_join_baselines` | `group_id`、`member_pub`、`self_seq`，PK `(group_id, member_pub)` | 本实例观测到某成员加入时，自己已发出的最大 `authorSeq`。重发请求的下限以此为准；`INSERT OR IGNORE` 保留最早一次加入的基线 |

锁序（写事务，接 ADR-0017）：
`invitations → contacts → sessions → group_author_clock → messages → message_order → delivery_receipts → companion_messages → conversations → message_quotes → contact_groups → contact_group_members → groups → group_ops → group_invites → group_blocks → group_received → group_watermarks → group_join_baselines → file_sends → … → meta`。`group_author_clock` 先于 `messages`：分配在独立短事务完成，随后逐成员写消息；不与消息写事务交叉持有。

- 群控制消息与群聊消息都先写 `messages`，同一事务再写 `group_messages`（路由元数据）；入站聊天再写 `group_received`（逻辑去重与补发基线）。采用独立元数据表而不是在 `messages` 上加三列：避免改热表的全部投影与索引，且能在 `direction = 1` 上建部分唯一索引；代价是所有 1:1 查询必须显式排除群行。
- 成员变更在同一事务里先写 `groups` 快照、再写 `group_ops`、最后更新 `group_invites` 状态。
- 群消息发送先在独立短事务取 `group_author_clock` 行（`INSERT … ON CONFLICT … RETURNING`），再逐收件人写消息；两者不在同一事务。序号已分配但发送全失败时该序号作废，不重发同一序号；接收方把它当作缺口，由缺口语义处理。

### 8. 已知约束

- 不做所有权转让；所有者离开 = 解散。
- 不做群头像、公告、二维码、公开群、按链接加群、已读回执、@ 提及、置顶、免打扰、管理员审计日志。
- 不做群内文件、群内引用、群内删除的跨成员语义；删除仍只作用于本人设备。
- 不保证移除/退出的瞬时不可读。
- 不保证并发 op 的因果意图；只保证全序折叠的确定性收敛。
- 日志上限 256 条；达到上限后成员变更停止，需另立计划做压缩。
- 单用户只支持一台主设备参与群；A2 不参与群消息收发（见 ADR-0019）。

## 后果

- 成员集合与角色在通道静止后收敛，由 `GroupPropertySpec` 以任意并发 op 序列与任意投递顺序验证。
- 每次成员变更广播完整快照，带宽随 op 日志增长；上限 256 把最坏情况限制在约 128 KiB/次。
- 群名与成员公钥在本地加密存储；中继只看到逐成员的普通加密帧，不知道群的存在。

## 取代的旧文档

本 ADR 与 ADR-0019 一起处理 `docs/spec/product/group-chat.md`「待确认事项」的八项：规模上限、长期离线成员追赶、加群流程、群内解除拉黑、缺失检测机制、群元数据、角色变更并发语义、恢复策略。前七项给出结论；第八项（恢复策略）在 ADR-0019 §已知约束中给出：群没有群密钥，每个成员是一条独立的一对一会话，恢复单位是「该成员的棘轮与消息重试」，不存在需要整体重建的群通道；因此不套用一对一之外的恢复方案。产品规格本身仍是只读需求快照。
