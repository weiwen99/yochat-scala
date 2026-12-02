# Plan 0016 test parity

append-only。旧测试映射以 `docs/spec/` 与旧实现测试为来源；S4 全部为新增能力，S1 的 16 条行为契约不变（清单以 `S1E2E` 注册表为准）。本表按实际存在的测试类与用例名填写（2026-12-02 实现收尾时核对）。

| 需求 | 旧测试 / 来源 | 新测试 | 状态 |
| --- | --- | --- | --- |
| `T1H63J7F3QD0WBBT` 恢复短语仅创建时展示并确认 | `docs/spec/product/users-and-devices.md` 恢复短语段（旧实现无对应 Scala 测试） | `RecoverySpec`（BIP-39 向量与校验和、文件解锁/展示/恢复、header 边界）、`HttpApiSpec`「recovery phrase is created once, confirmed, and unlocks the instance」；UI 确认门在 `RecoverySetupView`，手工点 | 新增 |
| `G2S3MXJ3J0HXYXYP` 短语打开本机既有数据 | 同上 | `RecoverySpec`「store opens with a recovery phrase」；`HttpApiSpec` 用短语重新解锁 | 新增 |
| `VMJVPZMK63123DKH` 无可解开数据时恢复新设备 | 同上 | `RecoverySpec`「restore mints a new device key and a new master」（同用户、新设备、空库） | 新增（降级：需恢复文件） |
| `E6NXMN0ABVQD7NSN` 真实后果说明 | 同上 | `RecoverySetupView` 五条后果与「恢复不加入设备列表」文案；无自动化快照，手工点 | 新增（手工） |
| `P2MVJR9GAY96T95W` 私钥全部丢失 | 同上 | `Store.resetInstance` 由 `RecoverySpec`「reset moves artifacts aside instead of deleting them」覆盖；`/api/instance/reset` 无 UI 入口，手工验证 | 新增（部分，手工） |
| `PE8XM7D0MPZ2XWTV` 三种删除与预览 | `docs/spec/product/messaging.md` 删除段 | `MessageDeletionSpec`（单条、幂等、范围预览、300 条范围删除、仅本机删除）、`OutboxSpec`「DeleteOutgoing removes the message and cancels its timers」 | 新增 |
| `F9J932YWK907YPY7` 保留标识并覆盖内容 | 同上 | `MessageDeletionSpec`（state=Deleted、正文清空、搜索不命中；引用摘录被覆盖） | 新增 |
| `Y4W1WTZE4K8TNEYD` 默认传播、可关闭 | 同上 | `MessageDeletionSpec`「a range delete over more than 256 rows stamps a distinct sync seq on every row」「a local-only delete keeps the row out of device sync」；A1→A2 `deleted` 帧的端到端同步未自动化，登记为已知缺口 | 新增（部分） |
| `K54NXXBZW1R6415F` 逐设备确认 | 同上 | `S2StoreSpec`「confirming all pending companion deletions wipes every projected body」（pending 两条、整批 applied、逐行正文清空） | 新增 |
| `SR68DSXCX4S5TZ3R` 未送达只停本机重传 | 同上 | `OutboxSpec`（取消计时器、重启不再发）；撤回帧缺口按 ADR-0015 已知约束 | 新增（部分） |
| `CE3T62ZJNE2FKYKE` 分组私有 | `docs/spec/product/contacts.md` 分组段 | `ContactGroupSpec`（密封、AAD 绑版本、成员、删除后不复活、版本合并） | 新增 |
| `WW7ZXW92D1B6NVH9` 引用回复 | `docs/spec/product/messaging.md` 引用段 | `DataPayloadSpec`（v3 编解码、v1/v2 兼容、超长摘录拒绝、`toString` 不含正文）、`MessageDeletionSpec`（引用目标列按被引消息写入、删除后摘录清空） | 新增 |

旧实现中与这些功能对应的 Rust 测试只作行为参考；不逐条移植实现细节（ADR-0004 T1 只对 KEEP 功能等价）。未自动化项已在上表「状态」列注明。
