# Plan 0016 test parity

append-only. 旧测试映射以 `docs/spec/` 与旧实现测试为来源；S4 全部为新增能力，S1 的 16 条行为契约不变（清单以 `S1E2E` 注册表为准）。

| 需求 | 旧测试 / 来源 | 新测试 | 状态 |
| --- | --- | --- | --- |
| `T1H63J7F3QD0WBBT` 恢复短语仅创建时展示并确认 | `docs/spec/product/users-and-devices.md` 恢复短语段（旧实现无对应 Scala 测试） | `RecoveryPhraseSpec`、`AppServiceSpec` 确认门；`UnlockView` 手工点 | 新增 |
| `G2S3MXJ3J0HXYXYP` 短语打开本机既有数据 | 同上 | `RecoveryFileSpec` 往返 + `StoreSpec` 短语解锁 | 新增 |
| `VMJVPZMK63123DKH` 无可解开数据时恢复新设备 | 同上 | `RecoveryRestoreSpec`（新 master、新 device key、空库） | 新增（降级：需恢复文件） |
| `E6NXMN0ABVQD7NSN` 真实后果说明 | 同上 | UI 文案快照 + 创建流程手工点 | 新增 |
| `P2MVJR9GAY96T95W` 私钥全部丢失 | 同上 | `AppServiceSpec` keysLost 状态与入口禁用；reset 手工点 | 新增 |
| `PE8XM7D0MPZ2XWTV` 三种删除与预览 | `docs/spec/product/messaging.md` 删除段 | `MessageDeletionSpec`（单条/会话/范围/预览） | 新增 |
| `F9J932YWK907YPY7` 保留标识并覆盖内容 | 同上 | `MessageDeletionSpec`（state=Deleted、搜索不命中、摘录覆盖） | 新增 |
| `Y4W1WTZE4K8TNEYD` 默认传播、可关闭 | 同上 | `DeletionSyncSpec`（sync_seq 与只本机路径） | 新增 |
| `K54NXXBZW1R6415F` 逐设备确认 | 同上 | `CompanionDeletionSpec`（pending/confirm/dismiss/整批） | 新增 |
| `SR68DSXCX4S5TZ3R` 未送达只停本机重传 | 同上 | `DeleteOutgoingSpec`（取消计时器、重启不再发；缺口为已知缺口） | 新增（部分） |
| `CE3T62ZJNE2FKYKE` 分组私有 | `docs/spec/product/contacts.md` 分组段 | `ContactGroupSpec`（密封往返、AAD 绑版本、成员、跨设备） | 新增 |
| `WW7ZXW92D1B6NVH9` 引用回复 | `docs/spec/product/messaging.md` 引用段 | `QuotePayloadSpec`（v3 编解码、v1/v2 兼容、rekey 保留、删除覆盖） | 新增 |

旧实现中与这些功能对应的 Rust 测试只作行为参考；不逐条移植实现细节（ADR-0004 T1 只对 KEEP 功能等价）。未移植项在上表「状态」列注明。
