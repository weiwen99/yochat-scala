# Plan 0018 implementation

Status: S6-A/B/C implemented and locally green (2026-12-03). The only red gate is the pre-existing, machine-bound `ThroughputSpec` timing assertion, which fails identically on the baseline commit `0e6abe7` on this host.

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

## Receipts

| Gate | Command | Result |
| --- | --- | --- |
| Core | `./mill core.test` | PASS 145/145; `GroupOpsSpec` (fold, cap, convergence by shuffle, codecs), `DataPayloadSpec` v5 cases |
| Store | `./mill store.test` | PASS 198/198 except `ThroughputSpec`; `GroupStoreSpec` 3/3 for round-trip, dedupe claim and join baselines |
| Transport | `./mill transport.test` | PASS 198/198 |
| Files | `./mill files.test` | PASS 304/304 |
| Server | `./mill server.test` | PASS 452/452; `GroupServiceSpec` 10/10 (validation, roles, dissolve, op cap, block, resend, membership gates) |
| S6 E2E | `./mill server.s6e2e` | PASS 23–25s: `members=3 preJoinHidden=ok block=ok resent=1 removal=ok dissolve=ok leave=ok handshakes=3` |
| UI | `./mill ui.fastLinkJS` + `node --check shell/main.js` | PASS |
| Formatting | `./mill <module>.checkFormat` (core, store, transport, files, server, ui) | PASS |
| Scalafix | `./mill <module>.fix --check` (core, store, server, ui) | PASS |
| Core purity | `check.sh` grep over `core/src` | PASS (no hits) |

`ThroughputSpec` on this host: S6 tree 5.5–14.5 s; baseline `0e6abe7` measured 5.8 s and 8.0 s on the same host with the same command, so the 5 s assertion is environment-bound and not a regression from S6.

## Known limits

- No per-group "delete group history" action. Group rows are excluded from 1:1 search and 1:1 deletion, so group history currently survives until the whole instance is removed.
- Group messages are not indexed by the 1:1 search endpoint; a group-aware search is not in S6.
- Invites expire after 7 days; an expired invite is marked on the accepting side but no timer prunes them in the background.
- A blocked group message is acknowledged, advances the session ratchet (which is persisted) and is never written to `messages` or shown. Because no row records its sequence, a restart rebuilds the conversation without that sequence; the next message from the blocked author is then buffered behind a gap that blocking suppresses. Unblocking clears it: the gap request goes out and the author resends. Eliminating the restart hole needs a persisted per-author `nextSeq` (or a stored tombstone) and is deferred.
- A member re-added after removal keeps the first join baseline; they cannot fetch messages from before the first join, including the gap in between. This matches the "new member sees no history" rule.
- `reconcile()` replays stored control messages once when the service starts; a crash between persisting a control message and applying it is repaired on the next process start, not mid-session.
