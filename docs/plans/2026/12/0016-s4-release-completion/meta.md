# Plan 0016 metadata

- Status: design frozen (2026-12-02) — owner 2026-12-02 确认「按三波次开工，中间不要停下来等」；设计两轴两轮，P1 全部关闭
- Title: S4 发布级完整性
- Live spec: `.scratch/s4-release-completion/spec.md`
- 三波：S4-A 恢复短语 / S4-B 消息删除 / S4-C 分组与引用
- 前置：ADR-0007 2026-12-02 修订、ADR-0015；外部密码学评审不设为交付门（owner 未要求）
- 设计评审：Round 1 P1 8 / P2 12 / P3 5；Round 2 新 P2 4，全部处置，见 `design-review-findings.md`
- 基线（df167c7）：生产 21,374 行、测试 10,615 行、13 表
- Next: S4-A 实现与实现评审
