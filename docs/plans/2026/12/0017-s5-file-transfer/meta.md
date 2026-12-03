# Plan 0017 metadata

- Status: implemented and pushed (2026-12-03) at `b1b5302`; design frozen after four rounds, P1=0; ADR-0016/0017 accepted
- Title: S5 文件传输：发送、共享与多源取回
- Live spec: `.scratch/s5-file-transfer/spec.md`
- 三波：S5-A 发送与取回（6）/ S5-B 共享与浏览（5）/ S5-C 多源与运营面（4）
- 前序：ADR-0016（平台与传输边界：不做手机端、不做直连）、ADR-0017（文件协议与存储）
- 设计评审：Round 1 P1 6 / P2 15 / P3 12（Standards）+ P1 7 / P2 13 / P3 8（Spec）+ 3 P1（Argument）；Round 2 新 P1 1 / P2 9 / P3 5；Round 3 新 P1 1 / P2 2 / P3 4；Round 4 新 P1 0 / P2 2（残句）。全部处置，见 `design-review-findings.md`
- 基线（9edca14）：生产 24,669 行、测试 11,081 行、17 表
- Next: S5 follow-ups recorded in `impl.md` (device-level browse, record filters, sharer symlink feedback, handle cap, multi-mirror selection, range-delete lifecycle). Known host constraint: `store.ThroughputSpec.G13-partial` and S1 1K/10K perf fail on this host on baseline too.
