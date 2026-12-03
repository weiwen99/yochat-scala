package yochat.core

enum GroupKind:
  case Chat, Snapshot, Invite, InviteAccept, InviteReject, ResendRequest

object GroupKind:

  def code(value: GroupKind): Int =
    value match
      case GroupKind.Chat          => 1
      case GroupKind.Snapshot      => 2
      case GroupKind.Invite        => 3
      case GroupKind.InviteAccept  => 4
      case GroupKind.InviteReject  => 5
      case GroupKind.ResendRequest => 6

  def fromCode(value: Int): Either[CoreError, GroupKind] =
    value match
      case 1 => Right(GroupKind.Chat)
      case 2 => Right(GroupKind.Snapshot)
      case 3 => Right(GroupKind.Invite)
      case 4 => Right(GroupKind.InviteAccept)
      case 5 => Right(GroupKind.InviteReject)
      case 6 => Right(GroupKind.ResendRequest)
      case _ => Left(CoreError.InvalidEncoding)
