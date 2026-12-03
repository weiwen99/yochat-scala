# Plan 0018 test parity

产品来源：`docs/spec/product/group-chat.md` 的 8 条需求与 2 个用例。旧实现（`~/projects/yochat-reference`）的群聊测试未核数量，只作行为参考；S6 不复刻旧实现细节，按 T1 映射到新测试。测试名为实际存在的套件与用例；实现记录见 `impl.md`。

| 需求 / 用例 | 新测试 | 说明 |
| --- | --- | --- |
| REQ_20260918_78D42FH8SES6P5CE 只有当前成员能解密 | `GroupServiceSpec.messages and invites are gated by membership`、`GroupServiceSpec.fanout skips a revoked primary device…`、`GroupOpsSpec.v5 group payload round-trips and rejects invalid group fields`、`S6E2E`（join / removal 段） | 非成员读群视图得 403；v5 载荷只对会话对端可见；E2E 中移除后的 C 不再收到任何帧 |
| REQ_20260918_V4CX98RRRNSPKJ12 新成员读不到加入前消息 | `S6E2E`（`preJoinHidden=ok`，含低于水位的重发请求）、`GroupStoreSpec.join baselines keep the earliest observation…` | C 加入前 A 发的消息 C 收不到；C 请求 seq 1 的重发被基线拒绝，`group_received` 行数不变 |
| REQ_20260918_VKJNMX125CHGGDCY 移除后读不到之后消息 | `S6E2E`（`removal=ok`）、`GroupServiceSpec.role gates…` | 被移除后 C 发送得 403，A 的后续消息不再进入 C 的库 |
| REQ_20260918_EWJ8QV12FWCSDN8S 角色与权限 | `GroupServiceSpec.role gates…`、`GroupServiceSpec.an accept that folds out…`、`GroupOpsSpec.foldTracked reports a no-op leave…`、`GroupOpsSpec.only the owner can appoint admins…`、`S6E2E`（promote / remove / dissolve） | Owner/Admin/Member 的允许与拒绝逐项覆盖；Owner 只能解散不能退出 |
| REQ_20260918_MGYFJHW22Y328MPW 成员自行退出 | `S6E2E`（`leave=ok`）、`GroupServiceSpec.the owner can only dissolve…`、`GroupOpsSpec.the 256-op cap still allows leave, remove and dissolve` | B 在第二个群退出；A 的成员数回到 1；op 上限后退出仍可用 |
| REQ_20260918_SKDZ5T7T2DM4MW4V 群内拉黑 | `S6E2E`（`block=ok` / `globalBlock=ok`，含拉黑与解除后的视图断言）、`GroupServiceSpec.blocking and unblocking are per group…`、`GroupServiceSpec.a global group block is separate…` | 本群与全局拉黑的落盘/显示/缺口过滤；拉黑状态在群视图可见并可解除；全局群拉黑不阻断控制消息（ADR-0020） |
| REQ_20260918_NEQR8SPMDZYM04FY 缺失可检测 | `S6E2E`（`resent=1`）、`GroupServiceSpec.requestResend is member-only…` | 删除 B 的本地行制造缺口；缺口上报、请求重发、缺口关闭；仅成员可请求，低于基线拒绝 |
| REQ_20260918_8WAFG4K1R6TECM4T 成员变更最终收敛 | `GroupOpsSpec.any merge order of the same ops converges…`、`GroupOpsSpec.duplicated ops are folded once…`、`GroupStoreSpec.re-syncing the same op set is idempotent` | 同一 op 集合任意顺序折叠一致；op 重复与快照重放幂等 |
| UC_20260918_49YPAZ7HXXTHPA7S 移除后不可读 | `S6E2E`（`removal=ok`）、`GroupServiceSpec.role gates…` | 同上 |
| UC_20260918_F4F9TTFEH9PX60RZ 并发收敛 | `GroupOpsSpec.any merge order of the same ops converges…`、`GroupOpsSpec.the 256-op cap…` | 50 次随机打乱折叠结果一致；上限后终态 op 仍收敛 |

## 未覆盖

- 16 人满员的端到端投递由 `GroupScaleE2E` 覆盖：`server.groupE2e`（功能，开发入口）与 `server.groupPerf`（性能门，`check.sh`）跑 120 对握手、16 人建群、15 份扇出与 1,000 条计时；口径与判据主机见 ADR-0021。`GroupServiceSpec` 的成员上限校验与 `GroupOpsSpec` 的第 17 人拒绝继续保留。
- 多作者并发、16 人以上、跨主机群扇出不在门内（ADR-0021 非目标）；群内文件与引用按设计不进入 S6，因此没有对应测试。
