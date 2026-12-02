package yochat.ui

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*

/** A2-side confirmation surface for delete instructions that arrived from the primary device (K54NXXBZW1R6415F). */
object DeletionBanner:

  def apply(api: ApiClient): HtmlElement =
    val pending = Var(Vector.empty[PendingDeletion])
    val error   = Var(Option.empty[String])

    def reload(): Unit =
      api.pendingDeletions().onComplete {
        case Success(values) => pending.set(values)
        case Failure(fail)   => error.set(Some(api.describeError(fail)))
      }

    def settle(confirm: Boolean, all: Boolean, entry: PendingDeletion): Unit =
      api.settleDeletion(entry, confirm, all).onComplete {
        case Success(_)    => reload()
        case Failure(fail) => error.set(Some(api.describeError(fail)))
      }

    div(
      cls := "deletion-banner",
      onMountCallback(_ => reload()),
      child.maybe <-- pending.signal.map { values =>
        if values.isEmpty then None
        else
          Some(
            div(
              cls := "deletion-card",
              span(cls := "deletion-title", s"另一台设备请求删除 ${values.size} 条消息"),
              span(cls := "deletion-detail", "确认只在本设备执行；拒绝后不会再提示。"),
              div(
                cls    := "deletion-actions",
                button(cls := "link-button", tpe := "button", onClick --> (_ => settle(confirm = true, all = true, values.head)), "全部确认"),
                button(cls := "link-button", tpe := "button", onClick --> (_ => settle(confirm = false, all = true, values.head)), "全部拒绝"),
                values.take(3).map { entry =>
                  button(
                    cls := "link-button",
                    tpe := "button",
                    onClick --> (_ => settle(confirm = true, all = false, entry)),
                    s"确认 #${entry.seq}"
                  )
                }
              )
            )
          )
      },
      child.maybe <-- error.signal.map(_.map(message => p(cls := "form-error", message)))
    )
