# Plan 0018 test parity

产品来源：`docs/spec/product/group-chat.md` 的 8 条需求与 2 个用例。旧实现（`~/projects/yochat-reference`）的群聊测试未核数量，只作行为参考；S6 不复刻旧实现细节，按 T1 映射到新测试。

| 需求 / 用例 | 新测试 | 说明 |
| --- | --- | --- |
| REQ_20260918_78D42FH8SES6P5CE 只有当前成员能解密 | `GroupE2E.memberBoundary`、`GroupCryptoSpec.payloadV5` | 非成员没有密文；v5 解析与拒绝非法组合 |
| REQ_20260918_V4CX98RRRNSPKJ12 新成员读不到加入前消息 | `GroupE2E.joinBoundary`、`GroupServiceSpec.resendFloor` | 加入前消息不补发；低于基线的重发请求被拒绝 |
| REQ_20260918_VKJNMX125CHGGDCY 移除后读不到之后消息 | `GroupE2E.removalBoundary` | 移除 op 传播后不再发送 |
| REQ_20260918_EWJ8QV12FWCSDN8S 角色与权限 | `GroupServiceSpec.roles`、`GroupE2E.roles` | 逐项允许/拒绝 |
| REQ_20260918_MGYFJHW22Y328MPW 成员自行退出 | `GroupServiceSpec.leave`、`GroupE2E.leave` | 退出事件；退出后不再收；日志满后仍可退出 |
| REQ_20260918_SKDZ5T7T2DM4MW4V 群内拉黑 | `GroupServiceSpec.blocks`、`GroupE2E.block` | 不落盘、不呈现、跨群范围；不产生缺口与重发 |
| REQ_20260918_NEQR8SPMDZYM04FY 缺失可检测 | `GroupServiceSpec.gaps`、`GroupE2E.gap` | 缺口、加入后首条丢失可检测、请求重发、无法补齐 |
| REQ_20260918_8WAFG4K1R6TECM4T 成员变更最终收敛 | `GroupPropertySpec.convergence` | N 个成员的独立日志、任意投递/合并顺序、快照幂等、静止后一致 |
| UC_20260918_49YPAZ7HXXTHPA7S 移除后不可读 | `GroupE2E.removalBoundary` | 同上 |
| UC_20260918_F4F9TTFEH9PX60RZ 并发收敛 | `GroupPropertySpec.convergence` | 同上 |
