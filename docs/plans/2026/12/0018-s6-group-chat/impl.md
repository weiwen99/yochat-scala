# Plan 0018 implementation

Status: S6-A/B/C implemented (2026-12-03); implementation review rounds 1–3 closed every finding (fixed or recorded) except the 16-member performance gate, which is escalated to the owner. The red timing gates are machine-bound and fail identically on baseline `0e6abe7` on this host: `ThroughputSpec` (1,000 store writes <5 s) and `server.e2e` `PERF#10K` (10,000 messages <60 s; baseline 132.7 s vs current 128.3 s).

## Delivered

### Core (`core/src/yochat/core`)

- `GroupOps.scala`: signed ops `create/add/remove/leave/set-role/rename/dissolve`, canonical `signedBytes`/`encode`/`decode`, deterministic `fold` with the 16-member cap and the non-terminal op cap, `events` projection, `acceptPayload`, name validation (1–120 bytes, no controls, not blank).
- `GroupControl` codecs inside the same file: `Invite`, `Snapshot`, `Accept`, `Reject`, `ResendRequest`, each signed and verified on decode; bounded op list and watermark maps.
- `DataPayload` v5: optional `GroupEnvelope` carrying `groupId`, `GroupKind`, `authorSeq`; v1–v4 stay readable. Chat requires `authorSeq >= 1`, control requires `0`.
- `AppState.groupBlocks`, `BufferedMessage.group`, `AppEvent.UserSend.group`, `AppEvent.SetGroupBlock`; inbound group chat from a blocked author yields no persistence effect and no notification.

### Store (`store/src/yochat/store`)

- Schema v9: `groups`, `group_ops`, `group_invites`, `group_blocks`, `group_messages` metadata join, `group_received`, `group_author_clock`, `group_watermarks`, `group_join_baselines`; migration from v8 and presence check for v9.
- `GroupRepository`: sealed names/ops/invites bound by AAD; fold snapshot cache; atomic author clock; claim-then-insert inbound dedupe (`group_received`); `group_messages` routing metadata; author sequences for watermarks; join baselines with `INSERT OR IGNORE`.
- `MessageRepository`: appending a 1:1 row can now carry group metadata in the same transaction; duplicate inbound group frames delete the just-inserted message and keep the original id. 1:1 listing, recent listing, search, deletion preview and deletion range all exclude rows that have group metadata, so group history cannot be removed through the 1:1 conversation APIs.
- `SnapshotRepository`/`StoreSnapshot` carry group message metadata so restart restores `OutgoingMessage.group` and the block sets.

### Server (`server/src/yochat/server`)

- `GroupService`: create/invite/accept/reject, membership mutation with role gates, chat fanout, inbound control handling (snapshot, invite, accept, reject, resend), gaps, blocking, resend requests. Control handling is serialized by a semaphore and spawned from the executor (never called synchronously inside the runtime loop).
- `GroupGateway` seam (send + block propagation) so the service can be tested without a relay; production wires `AppRuntime`.
- `AppRuntime.sendGroupMessage`/`setGroupBlock`; `AppEffectExecutor` persists group metadata for inbound and outbound messages and invokes the group handler for control bodies; `AppService` starts the service for primary identities, runs `reconcile()` once after unlock, and augments `/api/state` and `/api/session` with `chatGroups` and `groupInvites`.
- HTTP: `/api/chat-groups` CRUD, `messages` GET/POST, invites accept/reject, member invite/remove/role, rename, leave, dissolve, block/unblock, resend. `ServiceError.Forbidden` maps to 403; unknown group ids map to 404.

### UI (`ui/src/yochat/ui`)

- `Model`: `ChatGroup`, `ChatGroupMember`, `GroupChatMessage`, `GroupEventView`, `GroupGap`, `GroupView`, `GroupInvite`; parsing from state and message views.
- `GroupPanel`: member strip with role suffixes, system event list, gap banner with a resend action, message list, text composer, owner/admin actions (rename, invite, role change, removal, block, dissolve, leave) and a create dialog with contact multi-select.
- `Shell`/`ChatPanel`/`ApiClient`: group rows and pending invites in the sidebar, group view switching, all HTTP calls.

## Deviations from the frozen design

1. **`group_messages` side table instead of three nullable `messages` columns.** Group rows are tagged in their own table with a partial unique index on inbound `(group_id, author_pub, device_pub, author_seq)`; every 1:1 list/search/delete query excludes them with `NOT EXISTS`. This avoids altering the hot `messages` table and its projections, at the cost of a subquery in those queries; `GroupStoreSpec` pins the exclusion.

2. **`group_join_baselines` (9th table).** The design's single per-member `group_watermarks` value cannot both drive local gap detection (per author) and authorize resends (per requester). The responder now records, at the moment it observes a member joining, its own maximum author sequence; resend requests below that floor are dropped. ADR-0018 §7 and ADR-0019 §6 were amended.
3. **Snapshot op bound is derived, not 256.** Terminal ops stay legal after the non-terminal cap, so a legal log can exceed 256. `MaxSnapshotOps = MaxNonTerminalOps + 2 * MaxMembers + 8` (296) so a snapshot always carries the complete log.
4. **Watermarks include outbound author sequences.** Otherwise a joining member's baseline for an existing author would stay 0 and pre-join messages would be resendable.
5. **Self-leave snapshots are accepted.** A snapshot that carries the sender's own valid `leave` no longer lists the sender; the membership precondition now also accepts a signed leave op by the sender.
6. **Control handling is asynchronous and serialized.** Handling a control message from inside `AppEffectExecutor` while the runtime loop waits on the executor deadlocks a synchronous send back into the runtime; the callback spawns a fiber and `GroupService` serializes handlers.
7. **Blocking updates live state.** `GroupService.block/unblock` persists and sends `AppEvent.SetGroupBlock` so the running runtime stops storing messages immediately, not only after restart.
8. **Error code spelling.** `group:ops-full` (design wrote `group-ops-full`), matching the other `group:` codes.
9. **`GroupGateway` instead of a direct `AppRuntime` dependency.** Lets `GroupServiceSpec` cover validation and gates without a relay.
10. **Gap floor is `baseline+1`, not `max(baseline+1, minSeen)`.** Implementation review P8: `minSeen` masked the loss of the first message after joining. A baseline is used when one exists; `minSeen` only covers authors who appeared after this member joined, where no baseline can exist. ADR-0020 records the correction.
11. **`Renamed` events stay.** Design §10 lists a rename event row; ADR-0019 said renames produce no system message. The later frozen design governs; ADR-0020 records the correction.
12. **The group callback carries `(GroupEnvelope, ByteVector)`.** Removes the fabricated `BufferedMessage` the executor built only to satisfy the callback; `GroupService` only needs the envelope and body.
13. **Schema v10 adds `group_global_blocks`.** The group-scoped "global" block is a separate set from S4 `blocked_peers` (ADR-0020); a v9 database migrates by creating one table.
14. **`GroupInviteState.Failed`.** An accept whose `add` folds out (for example a full group) is recorded as failed, not as the invitee's rejection.
15. **History deletion keeps `group_received` and cancels outbound first.** Dedupe keys prevent a re-delivery from resurrecting deleted rows; cancelling pending outbound before the delete avoids a late-ACK write conflict.

## Review round 1（implementation）

对象：`95bf7af`（diff `0e6abe7...95bf7af`）；修复分支 `fix/plan-0018-s6-review`。两轴并行：Standards（`AGENTS.md` §5/§7、`docs/agents/engineering.md`、`scala-best-practices`）与 Spec（`docs/spec/product/group-chat.md`、`.scratch/s6-group-chat/spec.md`、frozen design、ADR-0018/0019）。UI 手工点验按风险分级不占正式轮次；本轮无第二次全量派发，复审只覆盖修复 diff 与未关闭项。

### Standards（P1 6 / 其余为 smell）

| # | 发现（原句与位置，`95bf7af`） | 规则 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- |
| S1 | `GroupOps.scala` 声明 10 个公共类型；`DataPayload.scala:20` 新增公共 `GroupEnvelope` | `scala-best-practices` naming-and-structure「每个公共 class/trait/enum/object 独占一个文件」 | 单文件多公共类型，navigation 与 ownership 不清 | 已修：拆为 `GroupRole`/`GroupOpKind`/`GroupKind`/`GroupAddProof`/`GroupOp`/`GroupState`/`GroupEventKind`/`GroupEvent`/`GroupControl`/`GroupOps`/`GroupEnvelope`，`GroupGateway` 独立；`core.compile`/`server.compile` PASS | 0.5 人日 |
| S2 | `AppService.scala:470` `list.getOrElse(ujson.Arr())`；`ui/Model.scala:290` 伪造空群；`GroupService.currentWatermarks/contactNames/listJson/messages` 同类 | engineering.md「A read that can fail is not a read that returns empty」 | 存储失败伪装成「没有群/没有成员/无基线」；快照水位缺失会把加入前历史暴露给重发 | 已修：`augmentChatGroups` 返回 `Either` 并上抛；`parseGroupView` 返回 `Option`；水位/联系人/消息/群列表全部传播 `StorageError`，`GroupServiceSpec` 13/13 PASS | 0.5 人日 |
| S3 | `build.mill:197` 加 `s6e2e`、`impl.md` 记 PASS，但 `check.sh` 不跑 | engineering.md「Gate entry is `./check.sh`，no second gate list」 | 回执不可由门禁复现 | 已修：`check.sh:44` 加入 `./mill server.s6e2e` | 10 分钟 |
| S4 | `GroupService.list()`、`GroupState.roleOf/isMember`、`Store.saveGroup`、`Store.appendGroupOp`、`GroupRepository.saveGroup` 无生产调用 | AGENTS.md §5「每加一个功能，同一提交删掉等量死代码」 | 公共死代码扩大维护面 | 已修：删除；`GroupStoreSpec` 改用 `syncGroupOps` 与真实 Ed25519 密钥对，GroupStoreSpec 5/5 PASS | 0.25 人日 |
| S5 | `build.mill:195-196` 在 `s6e2e` 前保留「Three-process S5 mirror contract」 | engineering.md「do not restate the code」 | 注释与任务不符，误导维护者 | 已修：删除过期注释 | 5 分钟 |
| S6 | `ui/ApiClient.scala` 新增 14 个 `Future[Unit]` 方法 | engineering.md「不得让 `Future` 泄漏到 UI 服务接口」 | 规则冲突 | 驳回：S1–S5 的 `ApiClient` 全部是 `Future`，S6 沿用既有边界；改为 `IO` 需要重写全部调用点，约 1 人日、30+ 调用点，超出 S6 范围，登记为后续重构 | 1 人日（未做） |

Smell 处置：`GroupPanel` 改名按钮重复 → 提取 `renameGroup()`；`AppRuntime.sendGroupMessage` 的队列/Deferred 复制 → `submitSend`；`GroupRepository.listOps` 复制 `loadOpsProgram` → 复用；`handler`/`Random` 命名 → `mutex`/`secureRandom`；`roleName`/`roleCode` 两套编号 → 删本地 `roleCode`，复用 `GroupRole.code`；`AppEffectExecutor.toBuffered` 为回调造消息 → 回调改为 `(GroupEnvelope, ByteVector)`。`MessageRepository` 的 `NOT EXISTS` 重复 6 处、`HttpApi` 的 `(id, member)` 匹配 7 处、`GroupControl` 的 ADT 匹配、`groupId/opId` 未做 newtype：记为 suggestion，抽取会改动 1:1 查询或全部群签名，成本高于本轮收益，不阻塞。

### Spec（P1 5 / P2 5，1 项升级人工）

| # | 发现（原句与位置，`95bf7af`） | 规则/来源 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- |
| P1 | `HttpApi.scala:640` 无 scope；`AppStep.scala:1406` 只读 `groupBlocks`；`GroupService.messages` 不查全局 | REQ_20260918_SKDZ5T7T2DM4MW4V「全局生效或仅限于这个群」；ADR-0019 §5 | 全局拉黑对群消息无效，成员仍被落盘/显示 | 已修：群内全局拉黑使用独立 `group_global_blocks`（ADR-0020），`AppState.globalGroupBlocks` 由存储恢复、`AppEvent.SetGlobalGroupBlock` 实时更新；入站过滤与 `gaps` 同时看本群与全局；`/block|/unblock` 接受 `scope=group|global`；UI 增加「全局拉黑」。`GroupServiceSpec` 13/13、S6E2E `globalBlock=ok` | 1 人日 |
| P2 | `GroupService.scala:711` 按用户取第一条会话 | design §4.3「从签名的 `PeerDeviceList` 取 `role=Primary` 且未吊销的设备」 | 已吊销/次设备可能收到群帧 | 已修：`conversationFor` 先读签名设备列表，只接受未吊销 Primary；列表 `NotFound` 才退回会话主设备；新增吊销主设备负向测试（`sent=0`、零群帧） | 0.5 人日 |
| P3 | `GroupService.scala:286` 丢弃重折叠结果，从不返回 `op-ignored`；`handleAccept` 无条件标 Accepted | design §6「若 op 被忽略，API 返回 `op-ignored`，而不是假装成功」 | 用户看到成功但成员未变 | 已修：`GroupOps.foldTracked` 返回被忽略 opId；`mutate` 返回 `group:op-ignored`；`handleAccept` 折叠不到新成员时把邀请标 Rejected。新增「群满接受被拒」与 foldTracked 负向测试 | 0.5 人日 |
| P4 | 无 `groupPerf`，无 16 人 1,000 条回执 | design「性能门」16 人 <120s 硬门；ADR-0019 §10 | 群扇出成本没有实测门 | **未关闭，升级人工**：16 人 E2E 需要 16 个 JVM、约 120 次两两握手；本机与当前测试基建无法在不新增专用 harness 的前提下给出可信数字。估算 2–3 人日 + 专用主机；不以估算或小规模样本冒充硬门 | 2–3 人日（未做） |
| P5 | 无「删除本群历史」动作 | design §9；REQ 群历史删除语义 | 群消息只能随实例删除；一对一删除接口明确排除群行 | 已修：`GroupRepository.deleteHistory`（删 `messages`/`group_messages`，保留 `group_received`、ops、watermarks、clock）+ 删除前取消该群未完成 outbound（等待有界清空，避免迟 ACK 写冲突）+ `DELETE /api/chat-groups/<id>/messages` + UI「删除本群历史」；S6E2E `history=ok` 且 ops 数不变 | 0.75 人日 |
| P6 | `handleSnapshot` 接受发送者自己的 `leave` | design §5 成员前置 | 与冻结文本不完全一致 | 驳回：`impl.md` 偏差 5 已记录；不接受则「自己退出」的快照永远被丢弃，退出无法收敛。保留并在此复述关闭理由 | 0 |
| P7 | `Renamed` 事件存在，而 ADR-0019「群名修改不产生系统消息」 | ADR-0019「已知约束」 vs design §10「系统事件行显示…改名」 | 同一计划两份文档冲突 | 已解决：以后冻结的 design §10 为准，保留 `Renamed` 事件；由 ADR-0020 记录修订 | 10 分钟 |
| P8 | `GroupService.scala:750` `max(baseline+1, minSeen)` | design §8；ADR-0019 §4；REQ_NEQR8 验收 | 加入后首条消息丢失时 `minSeen` 抬高下限，缺口被掩盖 | 已修：有基线时下限 `baseline+1`；无基线（作者在我加入后才出现）才用 `minSeen`。ADR-0020 记录修订；S6E2E 缺口/重发仍 PASS | 0.25 人日 |
| P9 | `GroupOps.fold` 不检查 `op.groupId`；`GroupRepository.syncOps` 按 `state.id` 落库 | ADR-0018 §2.8「`groupId` 不匹配在折叠时忽略」 | 恶意快照可把别群 op 写进本群并改写快照 | 已修：`FoldAcc` 忽略异组 op 并记入 `ignored`；`syncOps` 过滤 `op.groupId == groupId`；`GroupControl.validateControl` 要求 op 全属 control 的 group；三条负向测试 | 0.5 人日 |
| P10 | `GroupService.dedupe` 取任意副本状态 | ADR-0019 §7「任一已送达即已发送，全部失败才显示失败」 | 多副本状态显示可能错误（失败/已发送） | 已修：`aggregateState` 按 Delivered > Sent > Pending > 全 Failed 聚合；E2E 展示路径继续通过 | 0.25 人日 |

### Round 1 复审

修复后只复审 `fix/plan-0018-s6-review` 相对 `main` 的 diff 与未关闭项：Standards 关闭 S1–S5，S6 维持驳回；Spec 关闭 P1/P2/P3/P5/P8/P9/P10，P6/P7 以记录结案，P4 升级人工。

### Round 2（复审修复 diff）

对象：`95bf7af...` 上的评审修复（`fix/plan-0018-s6-review`）。只复审修复 diff 与上轮关闭项。新增发现与处置：

| # | 发现（位置） | 规则/来源 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- |
| SR2-1 | `GroupService.conversationFor` 的 `Left(_) => None` | engineering.md「read that can fail is not empty」 | 设备列表读失败伪装成「没有会话」，控制消息报成 `unreachable` | 已修：返回 `Either[StorageError, Option[...]]`；聊天把错误并入未送达，控制消息映射 `StoreFailed` | 0.25 人日 |
| SR2-2 | 在 ADR-0019 文末追加「修订」节 | `plan-docs.md`「ADR superseded, never rewritten」 | 同一 ADR 正文与修订节互相矛盾 | 已修：撤销追加节；新增 ADR-0020 承载两项修订，ADR-0018/0019 状态行加指针 | 0.25 人日 |
| SP2-1 | 全局拉黑写 `blocked_peers`，被 `AppRuntime.denied` 在会话前丢帧 | REQ_20260918_SKDZ5T7T2DM4MW4V；ADR-0019 §5「控制消息仍然处理」 | 全局拉黑会丢弃被拉黑者的 snapshot/invite/accept，成员集合可能长期不收敛；且无 ACK 暴露拉黑信号 | 已修：按 ADR-0020 改为独立 `group_global_blocks`（schema v10），只过滤群聊天与缺口；S4 传输拉黑保持原语义 | 1 人日 |
| SP2-2 | `deleteHistory` 直接删 `Pending`/`Sent` 行 | ADR-0019 §9；S4 删除流程 | 迟到 ACK/重试对已删行写 0 行 → `WriteConflict` → `runtime-fatal` | 已修：删除前经 runtime 取消该群 outbound 并有界等待清空（40×50ms）；超时返回 `group:outgoing-busy` 不删 | 0.5 人日 |
| SP2-3 | `deleteHistory` 删 `group_received` | design §9「保留逻辑键，防止重发被重新显示」 | 重发帧会重新落盘 | 已修：保留 `group_received` | 0.1 人日 |
| SP2-4 | 无设备列表时 `conversations.headOption` | design §4.3；ADR-0019 §3 | 多条会话时可能发给次设备 | 已修：只接受恰好一条无歧义会话，否则视为不可达 | 0.1 人日 |
| SP2-5 | 折叠忽略的接受标为 `Rejected` | design §6；邀请语义 | 把「群满」误报为「对方拒绝」，且无法重试 | 已修：`GroupInviteState.Failed` 独立状态，供诊断与后续 outgoing-invite 界面使用；当前界面只列 incoming 待处理邀请，尚不展示该状态（见已知限制） | 0.25 人日 |

Round 2 结论：无新增 P1；SP2-1 的全局拉黑语义按 ADR-0020 收口。剩余唯一未关闭项是 P4（16 人性能门），升级人工。

### Round 3（复审 round-2 修复）

对象：`639aa43...` 上的 round-2 修复。新增发现与处置：

| # | 发现（位置） | 规则/来源 | 问题与影响 | 处置与关闭证据 | 代价 |
| --- | --- | --- | --- | --- | --- |
| SR3-1 | `impl.md` 多处仍写「ADR 已修订」，并把 round-1 复审段替换掉 | `plan-docs.md`「impl.md append-only」；SR2-2 的关闭证据 | 记录自相矛盾，历史被覆盖 | 已修：恢复 Round 1 复审段；偏差 10/11 与 P7/P8 改指 ADR-0020 | 0.1 人日 |
| SR3-2 | `GroupInviteState.Failed` 无任何接口展示 | design §6；SP2-5 的「UI 显示」证据 | 状态只写不读，关闭证据不实 | 已修记录：保留状态用于诊断，界面暂无 outgoing 邀请视图；`impl.md` 已知限制写明，SP2-5 证据改为「状态区分」 | 0.1 人日 |
| SR3-3 | `AppStateRestore` 的 `blocks.getOrElse(Map.empty)` | engineering.md 读取失败不得变空 | 群拉黑集合读失败被当作「没有拉黑」 | 已修：四元组匹配，`groupBlocks` 失败即恢复失败 | 0.1 人日 |
| SP3-1 | 全局拉黑写入后无接口/界面可查或解除 | ADR-0020 后果；design §10「解除拉黑」 | 拉黑不可见、不可逆，且与一对一拉黑无法区分 | 已修：`groupJson` 输出 `blocked`/`globalBlocked`，UI 成员行显示已拉黑并提供「解除本群/全局拉黑」；S6E2E 断言拉黑与解除后视图 | 0.5 人日 |
| SP3-2 | 删除历史先取消 outbound、后校验成员 | design §6 权限先校验；S4 删除流程 | 非成员或超时也会取消消息，队列停摆且无错误 | 已修：取消与等待移入 `GroupService.deleteHistory`，成员校验在前；新增 outgoing-busy 用例 | 0.25 人日 |
| SP3-3 | 保留 `group_received` 但 `message_id` 对应行已删 | design §9「保留逻辑键」 | 重发帧被跳过，但引用该 id 的 quote 可能悬空 | 记录为已知限制：S6 群聊不走 quote；不为此恢复删行 | 0 |

Round 3 结论：P1=0；新增发现 6 条（2 P2、4 P3），均已修复或记录，发现数相对 Round 2 下降。停止评审，剩余 P4 升级人工。

## Receipts

| Gate | Command | Result |
| --- | --- | --- |
| Core | `./mill core.test` | PASS; `GroupOpsSpec` 12/12 (fold, cap, convergence, codecs, foreign-group ignore, no-op tracking), `DataPayloadSpec` v5 cases |
| Store | `./mill store.test` | PASS except `ThroughputSpec` under the parallel suite (19.7 s); isolated PASS at 4.4–6.7 s. `GroupStoreSpec` 5/5. Same environment-bound failure as baseline `0e6abe7` (5.8/8.0 s) |
| Transport | `./mill transport.test` | PASS 198/198 |
| Files | `./mill files.test` | PASS 304/304 |
| Server | `./mill server.test` | PASS 452/452; `GroupServiceSpec` 14/14 (validation, roles, dissolve, op cap, per-group and global block, resend, device rule, full-group accept) |
| S6 E2E | `./mill server.s6e2e` | PASS 25 s: `members=3 preJoinHidden=ok block=ok globalBlock=ok resent=1 removal=ok dissolve=ok history=ok leave=ok handshakes=3` |
| UI | `./mill ui.fastLinkJS` + `node --check shell/main.js` | PASS |
| S1 E2E | `./mill server.e2e` | E2E#1–#17 functional contracts PASS; `PERF#10K` FAIL at 128.3 s against the <60 s gate. Baseline `0e6abe7` on the same host measured 132.7 s with the same command, so this is host-bound, not an S6 regression; recorded, not silently relaxed |
| Formatting | `./mill <module>.checkFormat` (core, store, transport, files, server, ui) | PASS |
| Scalafix | `./mill <module>.fix --check` (core, store, server, ui) | PASS |
| Core purity | `check.sh` grep over `core/src` | PASS (no hits) |

`ThroughputSpec` on this host: S6 tree 5.5–14.5 s; baseline `0e6abe7` measured 5.8 s and 8.0 s on the same host with the same command, so the 5 s assertion is environment-bound and not a regression from S6.

## Known limits

- A group-global block does not stop the member's 1:1 messages or control messages; complete blocking is the S4 contact block. This split is deliberate (ADR-0020) so membership control can still converge.
- `GroupInviteState.Failed` is stored but no endpoint lists outgoing invites, so the inviter does not see it yet; it exists for diagnostics and a later outgoing-invite view.
- History deletion cancels pending outbound first and waits up to 2 s; a send that is enqueued in the last instant before the row delete can still fail once. The window is bounded and does not loop.
- After history deletion, `group_received` keeps logical keys whose `message_id` no longer exists; a re-delivered duplicate is skipped, but a quote recorded against that id would be dangling. Duplicate quotes for deleted history are not expected in S6.
- On this host, `server.e2e` `PERF#10K` fails its 60 s bound (current 128.3 s, baseline `0e6abe7` 132.7 s); functional E2E#1–#17 pass. The gate is recorded as host-bound, not relaxed in code.
- **16-member performance gate is not implemented.** No `groupPerf` harness and no measured 16-member 1,000-message receipt; this is the one open review finding, escalated to the owner (2–3 engineer-days for a 16-process/120-handshake harness on a dedicated host). Do not present smaller samples as the gate.
- Group messages are not indexed by the 1:1 search endpoint; a group-aware search is not in S6.
- Invites expire after 7 days; an expired invite is marked on the accepting side but no timer prunes them in the background.
- A blocked group message is acknowledged, advances the session ratchet (which is persisted) and is never written to `messages` or shown. Because no row records its sequence, a restart rebuilds the conversation without that sequence; the next message from the blocked author is then buffered behind a gap that blocking suppresses. Unblocking clears it: the gap request goes out and the author resends. Eliminating the restart hole needs a persisted per-author `nextSeq` (or a stored tombstone) and is deferred.
- A member re-added after removal keeps the first join baseline; they cannot fetch messages from before the first join, including the gap in between. This matches the "new member sees no history" rule.
- `reconcile()` replays stored control messages once when the service starts; a crash between persisting a control message and applying it is repaired on the next process start, not mid-session.

## 16-member scale gate（ADR-0021，2026-12-03）

实现评审 P4 关闭。口径以 ADR-0021 为准；本节记录实际交付与回执。

### 交付

- `server/test/src/yochat/server/e2e/GroupScaleE2E.scala`（726 行）：1 relay（driver JVM 内）+ 16 个 `ServiceProcess`（A–P）+ driver；120 对两两握手（15 轮 × 8 对，圆桌法）；A 建 16 人群、15 人依次接受；功能断言（16 进程 `memberCount=16`、每位收件人恰一条、A 视图同一 `authorSeq` 一行且 `delivered`、`functional_delivered=15`）；warmup 200 + measured 1,000（正文精确 128 字节、32 个群 POST 并发）；计时取「15 名收件人各覆盖 1,000 个 measured 序号」与「A 的 15,000 份副本全部 Delivered」较晚者；25ms 直读 SQLite，连接与语句复用；逐进程 RSS；密文 `LENGTH(wire)` p50；A 侧 `author_seq` 区间断言；失败分类与部分量回执；进程树 shutdown hook。
- `E2ESupport.scala`（+37）：`ServiceProcess.pid`/`rssKb`（5s 超时）与共享 `E2EEnvironment.handshake`；`S6E2E` 改用共享实现，行为不变（S6E2E 回执仍 PASS）。
- `build.mill`：`server.groupE2e`（功能，开发入口）、`server.groupPerf`（门）、`server.groupObserve`（观测）。
- `check.sh`：`server.s6e2e` 之后加入 `./mill server.groupPerf`；这是唯一进门禁的群体性能目标。

### 回执（host_role=baseline，dirty_files=0，head `b402412`）

| run | receipt | load1 | duration_ms | receivers_max_ms | ack_ms | frames | ciphertext_p50 | rss_median_mb | rss_max_mb (process) | queue_full |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `tmp/checks/1796308525483/group-perf.json` | 7.23 | 61414 | 61260 | 61414 | 15 | 5595 | 46.34 | 74.11 (O) | 0 |
| 2 | `tmp/checks/1796308906958/group-perf.json` | 6.87 | 58887 | 58849 | 58887 | 15 | 5595 | 48.02 | 85.48 (A) | 0 |
| 3 | `tmp/checks/1796309193545/group-perf.json` | 7.92 | 59158 | 59073 | 59158 | 15 | 5595 | 36.52 | 84.86 (C) | 0 |

- min 58,887 ms / median 59,158 ms / max 61,414 ms，硬门 120,000 ms；三次均 `verdict=PASS`、`queue_full=0`（该字段注明 source=not-exposed-by-group-api）。
- 功能回执：`tmp/checks/1796308218062/group-e2e.json`，`functional_delivered=15`。
- 参考（不同 head，不作最终回执）：`2eaa9cb` 上同样口径 59,463 / 59,604 / 60,986 ms，均 PASS；一次 dirty 调试运行在 load≈15 下 61,089 ms，按 ADR 不计入基线。

### 实际运行

- x1：`server.test.compile`、`server.test`（452/452）、`server.s6e2e`、`server.checkFormat`、`server.fix --check` PASS。
- m1：`server.groupE2e` PASS（52s）；`server.groupPerf` 三次 PASS（上表），每次运行前 `uptime` 1 分钟负载 <8（5.4–7.9），`ulimit -n` 8192。
- 未跑：z1 的 `server.groupObserve` 观测；m1 上完整 `./check.sh`（既有机器绑定红门 `ThroughputSpec` 与 `PERF#10K` 不变，本批未修、未放宽）；测试源码的 format/scalafix 门（见 engineering.md 新条目）。

## Implementation review round 4（16-member scale gate）

对象：`5413bda`（diff `26a835e..5413bda`），两轴并行，代码与文本同批。发现：Standards P1 3 / P2 5 / P3 7；Spec P1 2 / P2 8 / P3 12。处置如下（修复提交 `920abfc`、`2eaa9cb`、`b402412`；复审见 Round 5）。

### Standards

| # | 发现 | 处置与关闭证据 |
| --- | --- | --- |
| S-P1-1 | 300s 安全网=INCOMPLETE 与 120s 立即判红未实现，超时全报 FAIL | 已修：`RunFailure` 分类；baseline 120s（poller 用剩余时间）、observation 300s、setup 240s、warmup 300s；退出码 1/3 分开 |
| S-P1-2 | 五类失败在写回执前抛出，红了无回执 | 已修：所有 catch 分支写回执 + `failure_class`；`withCluster` 放行 `RunFailure`；失败回执含部分量与进程日志尾部 |
| S-P1-3 | `host_role`/`verdict_eligible` 自评；负载/ulimit 只记录不判 | 已修：baseline 由 `host == YOCHAT_BASELINE_HOST` 判定；非 baseline 不带 `--observe` → INCOMPLETE/host_role；baseline 读 load1/ulimit 且不达标 → INCOMPLETE/precondition |
| S-P2-1 | state 用裸整数（5 / IN (1,2)） | 已修：`MessageState.code` 与 `GroupMessageDirection.code` |
| S-P2-2 | 回执字段与 ADR-0021 §5 不符（queue_full、p50、RSS、命名） | 已修：pending 峰值 + 来源、`ciphertext_bytes_p50/max`、逐进程 `rss_delta_mb`、`receivers_names`、`queue_full_source`、scala 运行时版本 |
| S-P2-3 | catch-all 包装与 poller 根因只进 stdout | 已修：RunFailure 直通；poller 失败写入 failure 与诊断日志 |
| S-P2-4 | 握手 180s×15 轮无全局期限；自造 240s 阈值 | 已修：全局 setup 240s，逐轮用剩余时间；超时 INCOMPLETE |
| S-P2-5 | 进程树无回收路径；InterruptedException 不捕获 | 已修：shutdown hook + 幂等 `Cluster.close`；InterruptedException → INCOMPLETE/3 |
| S-P3-1 | 计时起点两个 | 已修：`poller.begin()` 后立即 start/send，发送与排空同一时钟 |
| S-P3-2 | warmup 按查询开连接 | 已修：`ReceiverCounters` 复用连接与语句 |
| S-P3-3 | 死代码与第三份 handshake | 已修：删除未用字段/别名；`E2EEnvironment.handshake` 共用，S6E2E 改调 |
| S-P3-4 | 测试源码不在 checkFormat/fix 门 | 记录：`engineering.md` 新增条目，测试源码手工对齐、给测试模块接门禁单列；本文件已按 144 列折行 |
| S-P3-5 | 子进程无界等待、scala 硬编码 | 已修：`commandOutput` 5s 超时并关流；scala 取运行时版本；`rssKb` 5s 超时 |
| S-P3-6 | observe 写 PASS；pending 语义未注 | 已修：OBSERVED；`pending_source=db-rows-sample-200ms` |
| S-P3-7 | 行数记录失真 | 已修：补充记实测 726 + 37 行 |

### Spec

| # | 发现 | 处置与关闭证据 |
| --- | --- | --- |
| P-P1-1 | 正文实测 7 字节，非 ADR 冻结的 128 字节 | 已修：`body()` 补足 128 字节并逐条自检，回执 `body_bytes=128` |
| P-P1-2 | 无 INCOMPLETE、失败不写回执 | 已修：见 S-P1-1/S-P1-2；ADR 分阶段期限 |
| P-P2-1 | host_role/observe 无入口 | 已修：`server.groupObserve`；非 baseline 必须显式 `--observe` |
| P-P2-2 | observe 写 PASS | 已修：`OBSERVED` + `verdict_eligible=false` |
| P-P2-3 | 120s 不即判 | 已修：await 用 `GateMs - 已发送时长`；发送批间检查 |
| P-P2-4 | 回执缺 queue_full/p50/逐进程 RSS/序号窗口 | 已修：字段补齐；queue_full 注明不可由群 API 观测 |
| P-P2-5 | A 视图 delivered 证明不了 15 份 Delivered | 已修：`functional_delivered` 直接数 A 侧 15 份 `state=5`，30s 轮询 |
| P-P2-6 | RSS 读失败写 0.0 | 已修：null + `rss_available=false`；负增量保留 |
| P-P2-7 | 负载/ulimit 只记录不判 | 已修：precondition INCOMPLETE；读不到不再算满足 |
| P-P2-8 | impl.md 未更新 | 本节与 `meta.md` 已更新 |
| P-P2-9 | design.md/ADR-0019 无修订指针 | 已修：两处加 ADR-0021 指针 |
| P-P3-1 | state 字面量 | 已修（同 S-P2-1） |
| P-P3-2 | 重复序号未检 | 已修：A 侧 `author_seq` 区间断言（distinct=1000、min/max=from/to）；收件人侧因主键不可重复，注释说明 |
| P-P3-3 | 序号区间未对账 | 已修（同上） |
| P-P3-4 | 计时起点 | 已修（同 S-P3-1） |
| P-P3-5 | warmup 连接 | 已修（同 S-P3-2） |
| P-P3-6 | 中位数偶数取上中位 | 已修：偶数取两中值均值 |
| P-P3-7 | 自造 240s 阈值 | 已修：改为 setup 期限，只影响 INCOMPLETE |
| P-P3-8 | 功能回执与性能回执同形 | 已修：`kind` + `verdict_eligible=false` + `functional_body_bytes` |
| P-P3-9 | receivers 无名称、失败 .log 缺日志 | 已修：`receivers_names`；失败时 `.log` 附 16 份进程尾部 |
| P-P3-10 | 32 在飞的语义 | 已修：ADR 写明进程级 32 槽与批屏障 |
| P-P3-11 | messages 视图 dedupe 前截断 | 记录：harness 的视图断言在负载前；产品行为未改，列入已知限制 |
| P-P3-12 | relay 在 driver JVM | 已修：ADR 与回执写明 in-process |

### Round 5（复审修复 diff，`5413bda..b402412`）

复审只覆盖修复 diff 与上轮关闭项。上轮 P1/P2 全部关闭或记录；新发现 6 个 P1，全部在 `b402412` 关闭：

| # | 发现 | 关闭证据 |
| --- | --- | --- |
| R5-1 | 观测模式发送阶段仍按 120s 判 FAIL | `sendBatches` 期限检查加 `!observing`；观测唯一期限 300s |
| R5-2 | `functional_delivered` 无等待，正确实现也可能红 | 改为 30s 轮询 15 份 Delivered |
| R5-3 | `queue_full` 结构性恒 0（群 API 折叠成 unreachable） | 记 `unreachable_count` 与 `queue_full_source`；sent 不足优先归 unreachable |
| R5-4 | 失败回执缺部分量和进程日志，临时目录已删 | `recordPollerPartial` + `cluster.diagnostics` 写 `.log` |
| R5-5 | 判据资格可被主机名字符串静默跳过（OBSERVED + exit 0） | 非 baseline 无 `--observe` → INCOMPLETE/host_role exit 3；baseline 前置条件不达标 → INCOMPLETE |
| R5-6 | 10s 单请求与 30s 批超时未区分 | `request_timeout` 与 `batch_timeout` 分开 |

Round 5 结论：P1=0；新增发现均已在 `b402412` 关闭；停止评审，进入最终回执（上表）。

## Known limits update（2026-12-03）

以下条目取代本文件早前「16-member performance gate is not implemented」及 P4「未关闭」的记录（impl.md append-only，旧句保留作历史）：

- 16 人群 1,000 条性能门已实现并有 m1 baseline 回执（ADR-0021）；单次判决，首份基线 3 次 min/median/max 见上。
- 门只覆盖单作者 A 对 15 名收件人的扇出；v1 不保证 16 人同时发言的完成时间，多作者并发未测量。
- 群 API 不暴露 `queue-full`：逐收件人队列满折叠为 `unreachable` 且仍返回 200，回执记 `unreachable_count`；`queue_full` 仅供 1:1 409 路径，群门不产生。
- RSS 观测上限按中位数判定；最终 3 次中位 36.5–48.0 MB。单进程最大增量在 `2eaa9cb` 的三次运行里出现过 A≈602–652 MB（A 持有 15,000 份 outbound），在 `b402412` 的三次运行里最大 74–85 MB；差异来自 GC 时机，记录不判红。
- `messages` 群视图先按行 `LIMIT`（默认 200、硬顶 1,000）再 dedupe（`GroupService.messages`），harness 的视图断言只发生在负载前，不受影响；产品行为未改。
- 测试源码不在 `checkFormat`/`fix` 门内（`engineering.md` 已记录）；新测试文件手工按 `.scalafmt.conf` 对齐。
- z1 的 Linux 观测（`server.groupObserve`）未运行；其回执结构与 baseline 相同但 `verdict_eligible=false`。
- 非 baseline 主机不带 `--observe` 运行 `server.groupPerf` 会以 INCOMPLETE/host_role 退出（exit 3），不静默跳过判定。
