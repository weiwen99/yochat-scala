package yochat.core

enum GroupEventKind:
  case Created, MemberAdded, MemberRemoved, MemberLeft, RoleChanged, Renamed, Dissolved
