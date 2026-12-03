package yochat.core

enum GroupOpKind:
  case Create, Add, Remove, Leave, SetRole, Rename, Dissolve

object GroupOpKind:

  def code(value: GroupOpKind): Int =
    value match
      case GroupOpKind.Create   => 1
      case GroupOpKind.Add      => 2
      case GroupOpKind.Remove   => 3
      case GroupOpKind.Leave    => 4
      case GroupOpKind.SetRole  => 5
      case GroupOpKind.Rename   => 6
      case GroupOpKind.Dissolve => 7

  def fromCode(value: Int): Either[CoreError, GroupOpKind] =
    value match
      case 1 => Right(GroupOpKind.Create)
      case 2 => Right(GroupOpKind.Add)
      case 3 => Right(GroupOpKind.Remove)
      case 4 => Right(GroupOpKind.Leave)
      case 5 => Right(GroupOpKind.SetRole)
      case 6 => Right(GroupOpKind.Rename)
      case 7 => Right(GroupOpKind.Dissolve)
      case _ => Left(CoreError.InvalidEncoding)
