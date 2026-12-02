# 文件传输：消息描述符、设备级取回协议与存储

**状态**: accepted (2026-12-03)。三轴（Standards / Spec / Argument）四轮评审完成；Plan 0017 设计冻结。S5 的协议与存储决定；不改变 S1–S4 的行为契约。

**前序**: ADR-0003（v1 范围）、ADR-0006（加密）、ADR-0007（存储与密钥）、ADR-0010/0011（S2 设备列表与扇出）、ADR-0012（S3 存储）、ADR-0015（S4 删除与分组）、ADR-0016（S5 不做手机端与直连）。

## 背景

`docs/spec/product/file-transfer.md` 的 15 条需求要求：发送到会话、可选副本、源变化如实呈现、共享文件或目录、按设备组织、浏览对方共享的目录树、按分组可见、只暴露显示名与相对路径、符号链接不越界、撤销、分块校验、多源并发、提供方可见进行中传输、持久记录、速率与并发上限。现有消息协议只有文本 `DataPayload` v3；中继有 8 种载荷（`transport/src/yochat/transport/RelayWire.scala:10–19`），没有文件控制与分块；存储没有文件表。

## 决策

### 1. 文件发送是一条会话消息

- `DataPayload` 升到 v4，新增 `FlagsFile = 8`。布局为 `version=4 | flags | [order] | [quote] | [file] | [binding] | body`；这与现有 v3 的 quote → binding 顺序一致。文件块在 quote 之后、binding 之前。
- 文件块：`sendId 16 | contentId 32 | size u64 | chunkSize u32 | chunkCount u32 | chunkRoot 32 | expiresAt u64 | sourceDevicePub 32 | fileFlags u8 | displayName string`。`fileFlags` bit0 = 独立副本。
- 正文 `body` 仍是可选说明文字；文件消息可以没有正文。文件字节不进消息帧。
- v1/v2/v3 继续可读；v4 只用于文件消息。旧构建对 v4 整帧拒绝，不会静默接受；当前失败分支不产生可见提示，S5 不承诺旧构建会显示失败。
- 发送与接收都把描述符写入 `file_sends`，以 `message_id` 关联；`ApiJson.messageJson` 增加 `file` 字段。设备同步的消息记录带描述符，A2 才能显示文件卡片；A2 只显示，不取回、不共享、不应答 `FileControl`/`FileChunk`。A2 的 `file_sends.message_id` 填 `companion_messages.source_id`，视图按这个本地投影 id 关联。
- 删除文件消息时，若删除是传播删除，同时撤销该发送；若用户选「仅本机」，发送保持有效，只是本机消息不可见。两者都在同一事务里写 `messages` 与 `file_sends`。

### 2. 取回是设备级协议，不走会话棘轮

为什么不能复用现有机制：

- 会话棘轮按消息消耗密钥与序号；一个 1 GiB 文件按 256 KiB 分块是 4,096 条消息，会占满发送窗口、触发 Gap/ACK 洪泛，并打乱聊天的同作者顺序。
- 共享浏览没有会话：联系人可以浏览未发送过任何消息的共享。
- 续传必须跨 rekey 与应用重启继续；会话密钥会随 rekey 更换，历史分块无法用旧密钥补取。
- ADR-0010 的配对握手形状（一次性 X25519 + 设备签名 + HKDF + 密封帧）可以复用，但配对是设备加入，不是每次取回；本协议复用其原语，不复用其状态。

新增两种中继载荷：`FileControl`（JSON，握手阶段明文签名，握手后全部 AEAD 密封；生命周期帧是例外，见下）与 `FileChunk`（二进制，AEAD 密封）。

握手：

1. 请求方 → 提供方：`hello`，含 `transferId`（16 字节随机）、请求方设备公钥、一次性 X25519 公钥、时间戳与设备签名。不含要取什么内容。
2. 提供方在回帧**之前**校验：请求方用户是有效联系人且未拉黑，请求方设备是会话对端主设备或在对方签名的 `PeerDeviceList` 内。不匹配就静默丢弃，不回 `hello-ack`、不落盘。这是 ADR-0003「无匹配/未授权不落盘、不回应用层响应」的直接适用。
3. 提供方 → 请求方：`hello-ack`，含提供方一次性 X25519 公钥、时间戳与设备签名。
4. 双方用 X25519 共享秘密 + HKDF 派生 `controlKey` 与 `chunkKey`；共享秘密全零则拒绝。域分离字符串为 `yochat-file-control-v1` 与 `yochat-file-chunk-v1`；盐含 `transferId` 与双方设备公钥。
5. 请求方发密封的 `open`：`sendId`、`(shareId, relativePath, expectedContentId?)`、或镜像的 `(contentId, sourceDevicePub, lease)`，以及 `downloadId`（16 字节）与已收块位图。
6. 提供方校验授权、可见范围、有效期、源文件状态，回密封的 `accept`（`contentId`、`size`、`chunkSize`、`chunkCount`、`chunkRoot`、`displayName`、`expiresAt`、`sourceDevicePub`、`mirrors`）或 `reject`。

授权：

- 请求方用户必须是提供方的有效联系人且未拉黑；请求方设备必须在对方签名的 `PeerDeviceList` 内（主设备例外，按会话对端识别）。
- 提供方设备必须在请求方持有的、由提供方用户签名的设备列表内；用户必须是对应联系人。
- 共享另按可见范围判定（全部联系人 / 分组 / 单个联系人）；发送按收件人判定。
- 每次 `open` 都重新判定，不缓存授权。设备吊销在提供方收到新的签名设备列表后生效；未收到前，旧列表内的设备仍可能取回，这是已知约束。

错误码（单一枚举）：`unavailable`、`expired`、`revoked`、`changed`、`integrity`、`unauthorized`、`busy`、`outside-root`、`storage`。`hello` 阶段的非联系人**没有**错误码：无回帧。`open` 阶段未授权回 `reject(unauthorized)`。块哈希或 Merkle 证明不符回 `integrity`；源变化回 `changed`；共享路径越界回 `outside-root`；磁盘写失败回 `storage`。

分块：

- `chunk-request`：密封的索引列表（最多 32 个），同一 `downloadId` 内索引只增不减。
- `chunk`：明文为 `index u32 | leafHash 32 | proofCount u8 | proof hashes | chunkBytes`；AEAD 密钥 `chunkKey`，AAD = `transferId | index | chunkRoot`。nonce 由索引确定（`0u32 | index u64`），单方向、每传输一把键、重复索引拒绝。这是对 ADR-0006「每 key 只用一次 + 随机 nonce」的明确偏离：这里一把键按索引加密多个块，安全性依赖唯一索引与唯一传输键，不依赖随机 nonce。
- 分块 256 KiB；`chunkRoot` 是块 SHA-256 叶子的二进制 Merkle 根（奇数节点原样上提，不复制）。证明顺序由叶索引与该层节点数决定：自叶层向上，若当前索引为偶数且存在 `i+1` 则兄弟在右，否则在左；该层节点数为奇数且当前为末位时原样上提、不消耗哈希。8 GiB / 256 KiB = 32,768 个叶子，树高 15，单块证明最多 15 个哈希。
- 叶子来源：发送路径来自 `file_sends.sealed_chunk_hashes`；共享路径在 `open` 时现算并在内存中保持到传输结束；镜像使用其本地已完成的下载副本，在 `open` 时现算。提供方读取后重新计算块哈希，必须等于对应叶子；不等回 `changed` 并中止。
- 接收方用 `leafHash` 与 `proof` 验证每块到 `chunkRoot`；拼装完成后整文件 SHA-256 必须等于 `contentId`。任一不符：删除临时文件、回 `integrity`、记录失败。
- `complete`：请求方签名确认，带 `downloadId`；提供方按逻辑下载记录成功。`abort` 任一方可发。

续传：

- 接收方把临时文件与已校验块位图写入 `transfer_progress`；应用重启后按位图继续请求缺失块；临时文件永不作为最终文件暴露。
- 提供方不保存传输会话；重启后靠新的 `hello` 与 `open` 重建。

生命周期帧：

- `revoke` / `expire-update` 是**免会话的自签名 `FileControl` 子类型**，不建 X25519 握手、不加密；消息含 `sendId`、`sourceDevicePub`、`action`、`revision`（单调递增）、`expiresAt`、时间戳与源设备 Ed25519 签名。收件人校验签名者等于描述符的 `sourceDevicePub`；`revision` 不大于本机记录则忽略。撤销是单调终态，不能被后续 `expire-update` 复活。`file_sends.revision` 保存高水位。
- 发送方最多重试 3 次（约 15 秒）；离线收件人错过帧时，下一次 `open` 会得到 `revoked` / `expired`；界面在此之前可能显示旧状态，这是已知约束。
- 「仅本机」删除不发 `revoke`；「传播」删除才发。A2 不处理生命周期帧（没有文件面）。

### 3. 共享与浏览

- 共享属于主力设备：`file_shares` 的 `device_pub` 是提供设备。S5 只有主力设备参与文件面；A2 不注册共享、不应答浏览。
- 共享根在注册时解析为真实路径并以 AEAD 密封保存（`sealed_meta` 含绝对路径；只在本机，永不出帧）。每次列目录或取文件时重新 `toRealPath`，按路径分量比较（`Path.startsWith`，不是字符串前缀），必须仍以共享根的真实路径为前缀；`..`、绝对路径与越界符号链接一律拒绝并记录原因。
- 浏览协议：密封的 `shares`（无参数）→ `shares-result`（可见共享的 `shareId`、显示名、是否目录、文件大小、有效期）；密封的 `list`（`shareId`、相对路径、游标、上限 ≤200）→ `list-result`（条目名、是否目录、文件大小、下一页游标）。只返回显示名、大小与相对路径；不返回绝对路径、用户名、inode、权限位、mtime、内容哈希。
- 文件条目取回复用第 2 节的 `open`，把 `sendId` 换成 `(shareId, relativePath, expectedContentId?)`；提供方在打开时重新核对可见范围与路径边界，并计算 `contentId` 与 Merkle 根。`expectedContentId` 与当前计算值不一致时回 `changed`，请求方必须用新 `contentId` 开新下载。
- 共享是活引用：目录里新增文件会自动出现在下一次 `list`；源文件内容变化时以新 `contentId` 作为新版本提供，旧标识不再提供。源文件被删除或移动时，条目在浏览中标为不可用并说明原因。
- 撤销共享 = 标记 `revoked`；之后 `shares` / `list` / `open` 都拒绝。撤销不删除源文件。

### 4. 多源与镜像

- 接收方完成一次下载后，可以登记为镜像：向源设备发 `mirror-register`（密封的 `FileControl`，含 `contentId`）。源设备写 `mirror_registrations`，之后在 `accept.mirrors` 里列出该镜像。登记本身是「可被其他请求方发现」的同意；未登记的下载者不透露。
- `accept.mirrors` 的每一项是 `{devicePub, lease}`。`lease` 是源设备签名的短时票据：`contentId | requesterUserPub | requesterDevicePub | sourceDevicePub | expiresAt (≤5 分钟) | nonce | signature`。源设备只在发送/共享 active、未过期、且请求方仍在可见范围内时签发。源设备不判断镜像是否在线；请求方握手失败就跳过该镜像。
- 请求方向镜像取回时，`open` 带 `(contentId, sourceDevicePub, lease)`。镜像校验签名者等于 `sourceDevicePub`、该设备在源用户签名设备列表内、租约未过期；再按 `mirror_consents` 判定该请求方：没有记录则弹同意框（一次/永远/拒绝），记 `(content_tag, mirrorDevice, requesterUser, requesterDevice)`；「永远」后同一组合不再问，改回立即生效。
- 镜像必须是请求方的有效联系人，否则 `hello` 会被静默丢弃，多源退化为单源。这是跨收件人镜像的已知约束：不同收件人之间没有联系人关系时，不能互相取块。
- 撤销/过期在租约到期后对镜像生效；源设备撤销后不再签发新租约。租约时延 ≤5 分钟，写入已知约束。
- 多源并发：接收方最多同时连 2 个源；每个源在途窗口 8；同一块只接受一个源的结果，所有源的块都必须验证到同一 `chunkRoot`。

### 5. 存储与锁序

Schema v8，新增八张表：

| 表 | 明文列 | 密封列 / 说明 |
| --- | --- | --- |
| `file_sends` | `send_id`、`message_id`、`conversation_id`、`direction`、`peer_user_pub`、`peer_device_pub`、`status`、`expires_at`、`revision`、`created_at`、`updated_at`、`content_tag` | `sealed_meta`（显示名、contentId、size、chunkSize、chunkCount、chunkRoot、sourceMtime、sourceSize、源路径/副本路径、copy）；`sealed_chunk_hashes`（Merkle 叶子列表；只由发送设备的 outbound 行填写，其余行为 NULL）。PK `(direction, peer_device_pub, send_id)`；`sealed_meta` AAD = `"yochat-store/file-send-meta/v1" | send_id | direction u8 | peer_device_pub | conversation_id`；`sealed_chunk_hashes` AAD = `"yochat-store/file-send-leaves/v1" | send_id | direction u8 | peer_device_pub | conversation_id` |
| `file_shares` | `share_id`、`device_pub`、`status`、`expires_at`、`created_at`、`updated_at` | `sealed_meta`（绝对根路径、显示名、kind、contentId、size）。PK `share_id`；AAD = `"yochat-store/file-share/v1" | share_id | device_pub` |
| `file_share_grants` | `share_id`、`scope_kind`、`scope_id` | `scope_id` 非空；`all` 用 32 字节零值，每个共享至多一行。PK `(share_id, scope_kind, scope_id)` |
| `transfer_records` | `id`、`download_id`、`direction`、`kind`、`content_tag`、`peer_user_pub`、`peer_device_pub`、`started_at`、`ended_at`、`bytes`、`outcome`、`error_code` | 无正文、无路径。PK `id`；索引 `(content_tag, started_at)`、`(peer_user_pub, started_at)`、`(started_at)` |
| `transfer_progress` | `download_id`、`content_tag`、`received_bitmap`、`updated_at` | `sealed_temp`（临时文件路径）。PK `download_id`；AAD = `"yochat-store/file-progress/v1" | download_id` |
| `mirror_contents` | `content_tag`、`mirror_device_pub`、`source_device_pub`、`status`、`created_at`、`updated_at` | `sealed_meta`（contentId、本地最终路径、displayName、size、chunkRoot）。PK `(content_tag, mirror_device_pub, source_device_pub)`；AAD = `"yochat-store/mirror-content/v1" | content_tag | mirror_device_pub | source_device_pub` |
| `mirror_registrations` | `content_tag`、`mirror_device_pub`、`source_device_pub`、`decision`、`updated_at` | 无。PK `(content_tag, mirror_device_pub, source_device_pub)` |
| `mirror_consents` | `content_tag`、`mirror_device_pub`、`requester_user_pub`、`requester_device_pub`、`decision`、`updated_at` | 无。PK `(content_tag, mirror_device_pub, requester_user_pub, requester_device_pub)` |

- `content_tag = HMAC-SHA256(fileIndexKey, contentId)`，`fileIndexKey = HKDF-SHA256(databaseKey, salt="", info="yochat-store/file-index/v1", L=32)`；原始 `contentId` 只在 `sealed_meta` 与描述符里。`size`、`chunkRoot`、路径、显示名都密封；明文只留路由/排序/时间/状态/公钥。`content_tag` 相等表示同一内容，离线读库可判内容相等，但拿不到原始哈希；这是已知约束。`content_tag` 只在本机语义内可比，跨设备一律走密封的 `contentId`。
- A2 的 `file_sends` 行与 A1 同构，`message_id` 填 `companion_messages.source_id`；`conversation_id` 与 `peer_device_pub` 来自同步记录。AAD 不含 `messages.id`，沿用 ADR-0007:135。
- 锁序（写事务）：`invitations → contacts → sessions → messages → message_order → delivery_receipts → companion_messages → conversations → message_quotes → contact_groups → contact_group_members → file_sends → file_shares → file_share_grants → transfer_records → transfer_progress → mirror_contents → mirror_registrations → mirror_consents → meta`。`devices`、`device_sync`、`blocked_peers`、`peer_device_lists`、`companion_deletions` 不在文件写事务内；授权读取在独立短事务/读事务完成。
- 文件传输服务只写 `file_*` / `transfer_*` / `mirror_*` 表；文件消息落盘在既有消息事务里按上述顺序写 `file_sends`；删除与撤销在同一事务里先 `messages` 后 `file_sends`。
- `mirror_contents` 是镜像设备的本地能力记录：用户同意作为镜像后，由镜像设备写入 `contentId → 本地最终路径` 的密封映射；源设备的 `mirror_registrations` 只记「谁是镜像」。镜像 `open` 时用 `mirror_contents` 定位文件并现算 Merkle 树。`mirror_contents.status` 由镜像本机在用户撤回镜像或本地文件删除时置 `revoked`/`missing`，不影响源设备的登记。

`file_sends` 的入站冲突：同 `(direction, peer_device_pub, send_id)` 已存在时，若描述符与消息键一致则视为重传、不重复写；不一致则拒绝该帧并记 `integrity`。

### 6. 限流与资源

- 每请求方设备：最多 2 个并发传输、8 个在途分块、上行 8 MiB/s、在途缓冲 4 MiB；浏览 1 次/秒（突发 4）。
- 全局：最多 4 个并发传输、上行 32 MiB/s、打开文件句柄 ≤32、文件入站队列 64 MiB / 256 帧。
- 文件队列与聊天队列分离，各有独立字节预算；文件队列满时丢弃并记诊断，不阻塞聊天。
- 单文件上限 8 GiB；目录单层上限 10,000 条目；超出截断并提示。

### 7. 记录口径

- `download_id` 由请求方生成，一次逻辑下载一个；多源与重启续传沿用同一个。提供方按 `(download_id, peer_device)` 记录，成功以收到 `complete` 为准；汇总按 `download_id` 去重。
- 浏览按每次 `list` 记一行，按 `(peer_user_pub, 时间窗)` 汇总去重人数；`shares` 列表不单独计浏览。
- 记录不自动过期；用户可删除全部或按时间段。每条约 100 字节，十万条约 10 MB。`download_id` 由客户端选择，恶意请求方可以抬高自己的计数；记录不是安全边界。

## 后果

- 文件传输与聊天共享同一条中继连接，但队列、预算与限流分离；聊天门必须在文件压力下复跑。
- 新增 `files` 模块承载协议、路径策略、限流与传输状态机，避免 `server` / `store` 越过 8,000 行模块上限。
- A2 只显示文件卡片，不取回、不共享：这是 ADR-0010/0011 的只读边界；要让手机参与文件面需另立 ADR 修订。
- 文件元数据（内容哈希、大小、路径）在握手后加密；中继看到载荷种类、帧数与大小。绝对路径、用户名与共享根永不出设备。
