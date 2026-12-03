package yochat.core

enum GroupRole:
  case Owner, Admin, Member

object GroupRole:

  def code(value: GroupRole): Int =
    value match
      case GroupRole.Owner  => 1
      case GroupRole.Admin  => 2
      case GroupRole.Member => 3

  def fromCode(value: Int): Either[CoreError, GroupRole] =
    value match
      case 1 => Right(GroupRole.Owner)
      case 2 => Right(GroupRole.Admin)
      case 3 => Right(GroupRole.Member)
      case _ => Left(CoreError.InvalidEncoding)
