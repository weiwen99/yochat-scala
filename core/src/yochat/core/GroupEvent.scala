package yochat.core

final case class GroupEvent(
  kind: GroupEventKind,
  actor: Ed25519Public,
  target: Option[Ed25519Public],
  role: Option[GroupRole],
  name: Option[String],
  lamport: Long
)
