package yochat.ui

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** S6 group chat: member strip, system events, gap banner and composer. Membership actions stay explicit and visible. */
object GroupPanel:

  def apply(api: ApiClient, ui: UiState, groupId: String): HtmlElement =
    val draft = Var("")

    def send(): Unit =
      val text = draft.now().trim
      if text.nonEmpty then
        api.sendGroupMessage(groupId, text).onComplete {
          case Success(_)    => draft.set("")
          case Failure(fail) => ui.failure(api.describeError(fail))
        }

    div(
      cls := "conversation-view",
      onMountCallback(_ => api.loadGroupView(groupId)),
      child <-- api.groupView.signal.map {
        case None                                   => div(cls := "list-empty", "正在载入群聊…")
        case Some(view) if view.group.id != groupId => div(cls := "list-empty", "群聊已切换。")
        case Some(view)                             =>
          val group                      = view.group
          val names                      = group.members.map(member => member.userPub -> member.displayName).toMap
          def name(user: String): String = names.getOrElse(user, user.take(8))

          div(
            cls := "chat-column",
            div(
              cls := "chat-head",
              button(
                cls        := "back-button",
                aria.label := "返回通信列表",
                title      := "返回通信列表",
                onClick --> (_ => ui.mobileList.set(true)),
                Icons("back")
              ),
              div(
                cls        := "chat-identity",
                span(cls := "avatar large", group.name.take(1)),
                div(
                  h1(group.name),
                  p(s"${group.memberCount} 人 · 我是${roleLabel(group.selfRole)}${if group.dissolved then " · 群已解散" else ""}")
                )
              ),
              div(
                cls        := "head-route",
                span(cls := "route-dot offline"),
                span("经中继 · 逐人加密"),
                span(cls := "route-arrow", "本机 → 中继 → 成员")
              )
            ),
            if group.dissolved then div(cls := "read-only-bar", "群已解散。历史仍保留在本机，发送与成员操作已停止。")
            else div(),
            memberStrip(api, ui, group),
            eventsSection(view, name),
            gapsSection(api, ui, groupId, view, name),
            messageArea(view),
            if group.dissolved || group.selfRole == "none" then div()
            else composer(draft, send)
          )
      }
    )

  private def memberStrip(api: ApiClient, ui: UiState, group: ChatGroup): HtmlElement =
    val manageable = group.selfRole == "owner" || group.selfRole == "admin"

    def renameGroup(): Unit =
      Option(dom.window.prompt("新的群名（最多 120 字节）", group.name)).map(_.trim).filter(_.nonEmpty).foreach { next =>
        api.renameChatGroup(group.id, next).onComplete {
          case Success(_)    => ()
          case Failure(fail) => ui.failure(api.describeError(fail))
        }
      }

    div(
      cls := "group-members",
      div(
        cls := "group-member-chips",
        group.members.map { member =>
          val mark   =
            if group.globalBlocked.contains(member.userPub) then "（全局拉黑）"
            else if group.blocked.contains(member.userPub) then "（本群拉黑）"
            else ""
          span(
            cls   := "group-chip",
            title := s"${member.role}",
            s"${member.displayName}${roleSuffix(member.role)}$mark"
          )
        }
      ),
      if group.dissolved || group.selfRole == "none" then div()
      else
        div(
          cls := "group-actions",
          if manageable then
            button(
              cls := "link-button",
              tpe := "button",
              onClick --> (_ => {
                val candidates = api.state.now().contacts.filterNot(contact => group.members.exists(_.userPub == contact.userPub))
                val chosen     = candidates.headOption
                chosen match
                  case None        => ui.failure("没有可邀请的联系人")
                  case Some(value) =>
                    if dom.window.confirm(s"邀请 ${value.displayName} 加入「${group.name}」？对方需要与全部现有成员互为联系人。") then
                      api.inviteChatGroupMember(group.id, value.userPub).onComplete {
                        case Success(_)    => ui.notify(s"已向 ${value.displayName} 发出邀请")
                        case Failure(fail) => ui.failure(api.describeError(fail))
                      }
              }),
              "邀请联系人"
            )
          else div(),
          if manageable then
            button(
              cls := "link-button",
              tpe := "button",
              onClick --> (_ => renameGroup()),
              "改名"
            )
          else div(),
          if group.selfRole == "owner" then
            button(
              cls := "link-button",
              tpe := "button",
              onClick --> (_ =>
                if dom.window.confirm(s"解散「${group.name}」？解散后所有成员都不能再发送或改成员，历史保留。") then
                  api.dissolveChatGroup(group.id).onComplete {
                    case Success(_)    => ()
                    case Failure(fail) => ui.failure(api.describeError(fail))
                  }
              ),
              "解散群"
            )
          else
            button(
              cls := "link-button",
              tpe := "button",
              onClick --> (_ =>
                if dom.window.confirm(s"退出「${group.name}」？退出后其余成员将不再向你发送新消息。") then
                  api.leaveChatGroup(group.id).onComplete {
                    case Success(_)    => ()
                    case Failure(fail) => ui.failure(api.describeError(fail))
                  }
              ),
              "退出群"
            )
        )
      ,
      if manageable && group.selfRole == "owner" then
        div(
          cls := "group-member-manage",
          group.members.filter(_.role != "owner").map { member =>
            val blocked       = group.blocked.contains(member.userPub)
            val globalBlocked = group.globalBlocked.contains(member.userPub)
            span(
              cls := "group-manage-row",
              span(member.displayName),
              button(
                cls := "link-button small",
                tpe := "button",
                onClick --> (_ =>
                  api.setChatGroupRole(group.id, member.userPub, if member.role == "admin" then "member" else "admin").onComplete {
                    case Success(_)    => ()
                    case Failure(fail) => ui.failure(api.describeError(fail))
                  }
                ),
                if member.role == "admin" then "降为成员" else "设为管理员"
              ),
              button(
                cls := "link-button small",
                tpe := "button",
                onClick --> (_ =>
                  if dom.window.confirm(s"把 ${member.displayName} 移出群？") then
                    api.removeChatGroupMember(group.id, member.userPub).onComplete {
                      case Success(_)    => ()
                      case Failure(fail) => ui.failure(api.describeError(fail))
                    }
                ),
                "移出"
              ),
              if globalBlocked then
                button(
                  cls := "link-button small",
                  tpe := "button",
                  onClick --> (_ =>
                    api.unblockChatGroupMember(group.id, member.userPub, scope = "global").onComplete {
                      case Success(_)    => ui.notify("已解除全局拉黑；拉黑期间的消息不会自动补齐")
                      case Failure(fail) => ui.failure(api.describeError(fail))
                    }
                  ),
                  "解除全局拉黑"
                )
              else if blocked then
                button(
                  cls := "link-button small",
                  tpe := "button",
                  onClick --> (_ =>
                    api.unblockChatGroupMember(group.id, member.userPub).onComplete {
                      case Success(_)    => ui.notify("已解除本群拉黑；拉黑期间的消息不会自动补齐")
                      case Failure(fail) => ui.failure(api.describeError(fail))
                    }
                  ),
                  "解除本群拉黑"
                )
              else
                span(
                  button(
                    cls := "link-button small",
                    tpe := "button",
                    onClick --> (_ =>
                      if dom.window.confirm(s"在本群拉黑 ${member.displayName}？其消息仍会到达本机，但不会落盘或显示，也不会有任何信号。") then
                        api.blockChatGroupMember(group.id, member.userPub).onComplete {
                          case Success(_)    => ui.notify("已在本群拉黑")
                          case Failure(fail) => ui.failure(api.describeError(fail))
                        }
                    ),
                    "本群拉黑"
                  ),
                  button(
                    cls := "link-button small",
                    tpe := "button",
                    onClick --> (_ =>
                      if dom.window.confirm(s"全局拉黑 ${member.displayName}？其消息在所有共同群都不再落盘、不显示；不影响一对一聊天，也不影响其他联系人。") then
                        api.blockChatGroupMember(group.id, member.userPub, scope = "global").onComplete {
                          case Success(_)    => ui.notify("已全局拉黑共同群；如需同时阻断一对一，请在联系人页拉黑")
                          case Failure(fail) => ui.failure(api.describeError(fail))
                        }
                    ),
                    "全局拉黑"
                  )
                )
            )
          }
        )
      else div(),
      if group.selfRole == "none" then div()
      else
        div(
          cls := "group-actions",
          button(
            cls := "link-button",
            tpe := "button",
            onClick --> (_ =>
              if dom.window.confirm(s"删除「${group.name}」在本机的全部聊天记录？此操作只影响本机，成员与群名保留，且不通知其他成员。") then
                api.deleteChatGroupHistory(group.id).onComplete {
                  case Success(_)    => ui.notify("已删除本群历史")
                  case Failure(fail) => ui.failure(api.describeError(fail))
                }
            ),
            "删除本群历史"
          )
        )
    )

  private def eventsSection(view: GroupView, name: String => String): HtmlElement =
    if view.events.isEmpty then div()
    else
      detailsTag(
        cls := "group-events",
        summaryTag(s"成员变更 ${view.events.size} 条"),
        div(
          view.events.map { event =>
            div(cls := "group-event", eventText(event, name))
          }
        )
      )

  private def eventText(event: GroupEventView, name: String => String): String =
    event.kind match
      case "created"       => s"${name(event.actor)} 建群"
      case "memberadded"   => s"${name(event.actor)} 邀请 ${if event.target.isEmpty then "" else name(event.target)} 加入"
      case "memberremoved" => s"${name(event.actor)} 移除 ${if event.target.isEmpty then "" else name(event.target)}"
      case "memberleft"    => s"${name(event.actor)} 退出"
      case "rolechanged"   => s"${name(event.actor)} 把 ${if event.target.isEmpty then "" else name(event.target)} 设为 ${event.role}"
      case "renamed"       => s"${name(event.actor)} 把群名改为「${event.name}」"
      case "dissolved"     => s"${name(event.actor)} 解散了群"
      case other           => other

  private def gapsSection(api: ApiClient, ui: UiState, groupId: String, view: GroupView, name: String => String): HtmlElement =
    if view.gaps.isEmpty then div()
    else
      div(
        cls := "group-gaps",
        view.gaps.map { gap =>
          div(
            cls := "group-gap",
            span(s"缺少来自 ${name(gap.author)} 的 ${gap.count} 条消息。"),
            button(
              cls := "link-button small",
              tpe := "button",
              onClick --> (_ =>
                api.requestGroupResend(groupId, gap.author, gap.seqs).onComplete {
                  case Success(_)    => ui.notify("已请求重发；对方离线时稍后重试")
                  case Failure(fail) => ui.failure(api.describeError(fail))
                }
              ),
              "请求重发"
            )
          )
        },
        div(cls := "group-gap-note", "若对方已删除本地副本或长期离线，这段缺失可能无法补齐。")
      )

  private def messageArea(view: GroupView): HtmlElement =
    div(
      cls := "messages",
      view.messages.map { message =>
        div(
          cls := (if message.mine then "message mine" else "message"),
          div(cls := "message-meta", s"${message.authorName} · ${TimeFormat.clock(message.createdAt)}"),
          div(cls := "message-body", message.body),
          if message.mine then
            div(cls := "message-state", if message.state == "failed" then "发送失败" else if message.state == "pending" then "发送中" else "已发送")
          else div()
        )
      }
    )

  private def composer(draft: Var[String], send: () => Unit): HtmlElement =
    div(
      cls := "composer",
      input(
        cls         := "text-input",
        placeholder := "发送到群聊（仅文本）",
        value <-- draft.signal,
        onInput.mapToValue --> draft.set,
        onKeyDown --> (event => if event.key == "Enter" && !event.shiftKey then send())
      ),
      button(cls    := "send-button", tpe := "button", onClick --> (_ => send()), "发送")
    )

  private def roleLabel(role: String): String =
    role match
      case "owner"  => "所有者"
      case "admin"  => "管理员"
      case "member" => "成员"
      case _        => "非成员"

  private def roleSuffix(role: String): String =
    role match
      case "owner" => "（所有者）"
      case "admin" => "（管理员）"
      case _       => ""

  /** Create-group dialog: name + contact checkboxes; contacts missing mutual relations are still listed with a warning. */
  object CreateDialog:

    def apply(api: ApiClient, ui: UiState): HtmlElement =
      val members = ui.chatGroupMembers.signal
      div(
        cls := "modal-backdrop",
        div(
          cls := "modal",
          h2("建群"),
          p(cls         := "muted", "成员必须两两互为联系人；被邀请人接受后才能加入。"),
          input(
            cls         := "text-input",
            placeholder := "群名",
            value <-- ui.chatGroupName.signal,
            onInput.mapToValue --> ui.chatGroupName.set
          ),
          div(
            cls         := "group-picker",
            children <-- api.state.signal.map { state =>
              state.contacts.map { contact =>
                label(
                  cls := "check-row",
                  input(
                    tpe := "checkbox",
                    checked <-- members.map(_.contains(contact.userPub)),
                    onChange.mapToChecked --> (checked =>
                      ui.chatGroupMembers.set(
                        if checked then ui.chatGroupMembers.now() + contact.userPub else ui.chatGroupMembers.now() - contact.userPub
                      )
                    )
                  ),
                  span(contact.displayName)
                )
              }
            }
          ),
          div(
            cls         := "modal-actions",
            button(cls := "secondary-button", tpe := "button", onClick --> (_ => ui.newChatGroup.set(false)), "取消"),
            button(
              cls      := "primary-button",
              tpe      := "button",
              onClick --> (_ => {
                val name   = ui.chatGroupName.now().trim
                val picked = ui.chatGroupMembers.now()
                if name.isEmpty then ui.failure("群名不能为空")
                else
                  api.createChatGroup(name, picked.toVector).onComplete {
                    case Success(_)    =>
                      ui.newChatGroup.set(false)
                      ui.chatGroupName.set("")
                      ui.chatGroupMembers.set(Set.empty)
                      ui.notify("群已创建，邀请已发出")
                    case Failure(fail) => ui.failure(api.describeError(fail))
                  }
              }),
              "创建并邀请"
            )
          )
        )
      )
