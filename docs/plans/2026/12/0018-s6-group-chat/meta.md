# Plan 0018 metadata

- Status: design frozen (2026-12-03; two-axis review P1=0); implementation delivered 2026-12-03; implementation review rounds 1–5 closed (P1=0), including the 16-member performance gate (ADR-0021): harness implemented, `server.groupPerf` PASS on m1 baseline three times (min 58,887 / median 59,158 / max 61,414 ms against 120,000 ms), receipts in `impl.md`; functional gates green; the host-bound `ThroughputSpec` and `server.e2e PERF#10K` timing gates fail identically on baseline `0e6abe7` and are unchanged; see `impl.md`
- Title: S6 群聊：成员、角色与群消息
- Live spec: `.scratch/s6-group-chat/spec.md`
- 三波：S6-A 群会话与群消息（3）/ S6-B 成员与角色（4）/ S6-C 群治理与恢复（1 + 加固）
- 前序：ADR-0016（S5 平台与传输边界）、ADR-0017（文件协议与存储）、ADR-0018（群成员、角色与收敛）、ADR-0019（群消息通道与投递）
- 基线（0e6abe7）：生产 31,020 行、测试 11,903 行、17 表；实现后 schema v10 共 35 表（+10 群表：设计 7 张 + `group_messages`、`group_join_baselines` 与 `group_global_blocks`）
- 设计评审：Round 1 Standards P1 4 / P2 5 / P3 2；Spec P1 3 / P2 5 / P3 3；Argument P1 2 / P2 3 / P3 2；全部处置，见 `design-review-findings.md`；P1=0 后冻结
- Owner 决定：2026-12-03「按三波次做完」采纳 spec 的六项建议（两两互为联系人、16 人、邀请+接受、Owner 只能解散、群内文件/引用不进 S6、群名 Owner/Admin 可改）
