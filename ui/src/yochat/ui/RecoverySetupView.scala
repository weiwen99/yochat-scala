package yochat.ui

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** Blocks the main interface until the user confirms they wrote the recovery phrase down (T1H63J7F3QD0WBBT). */
object RecoverySetupView:

  def apply(api: ApiClient): HtmlElement =
    val words       = Var(Vector.empty[String])
    val positions   = Var(Vector.empty[Int])
    val inputs      = Var(Vector("", "", ""))
    val passphrase  = Var("")
    val error       = Var(Option.empty[String])
    val busy        = Var(false)
    val exported    = Var(false)
    val filePresent = api.state.signal.map(_.recoveryFilePresent)

    def run(action: => scala.concurrent.Future[Unit]): Unit =
      busy.set(true)
      error.set(None)
      action.onComplete {
        case Success(_)    => busy.set(false)
        case Failure(fail) =>
          busy.set(false)
          error.set(Some(api.describeError(fail)))
      }

    def generate(): Unit =
      busy.set(true)
      error.set(None)
      api.createRecovery().onComplete {
        case Success(setup) =>
          busy.set(false)
          words.set(setup.words)
          positions.set(setup.positions)
          inputs.set(Vector("", "", ""))
        case Failure(fail)  =>
          busy.set(false)
          error.set(Some(api.describeError(fail)))
      }

    def updateInput(index: Int, value: String): Unit =
      inputs.update(values => values.updated(index, value))

    def confirm(): Unit = run(api.confirmRecovery(inputs.now()))

    def reveal(): Unit =
      busy.set(true)
      error.set(None)
      api.revealRecovery(passphrase.now()).onComplete {
        case Success(value) =>
          busy.set(false)
          words.set(value)
        case Failure(fail)  =>
          busy.set(false)
          error.set(Some(api.describeError(fail)))
      }

    def ack(): Unit = run(api.ackRecovery(passphrase.now()))

    def exportFile(): Unit =
      busy.set(true)
      error.set(None)
      api.exportRecovery(passphrase.now()).onComplete {
        case Success(encoded) if encoded.nonEmpty =>
          busy.set(false)
          exported.set(true)
          val anchor = dom.document.createElement("a").asInstanceOf[dom.HTMLAnchorElement] // scalafix:ok DisableSyntax.asInstanceOf
          anchor.href = s"data:application/octet-stream;base64,$encoded"
          anchor.download = "yochat-recovery.bin"
          anchor.click()
          ()
        case Success(_)                           =>
          busy.set(false)
          error.set(Some("没有可导出的恢复文件。"))
        case Failure(fail)                        =>
          busy.set(false)
          error.set(Some(api.describeError(fail)))
      }

    div(
      cls := "unlock",
      div(
        cls := "unlock-panel",
        div(
          cls := "panel-card",
          div(
            cls := "panel-head",
            span(cls := "panel-label", "恢复短语"),
            h2("把恢复短语抄下来"),
            p("恢复短语是用户身份的可写形式。请逐条读完它意味着什么："),
            ul(
              cls    := "recovery-consequences",
              li("持有恢复短语与恢复文件的人可以以你的名义收发消息、加入设备、吊销其他设备、发出邀请与应答，并与陌生人建立联系人关系。"),
              li("用它恢复的身份取不到加入之前的历史。"),
              li("S4 的恢复不会把新设备加入设备列表，其他设备不会看到这次加入；联系人需要重新建立。"),
              li("恢复不包含消息历史、联系人、联系人分组或设备列表。"),
              li("重新生成短语并覆盖本机恢复文件后，旧的恢复文件副本仍然有效，请自行销毁。")
            )
          ),
          div(
            cls := "recovery-body",
            p(cls := "recovery-warning", "确认已抄写之前不能进入主界面。恢复文件请与短语分开保管：只有短语不够，只有文件也不够。"),
            child.maybe <-- filePresent.map { present =>
              if !present then
                Some(button(cls := "primary-button", tpe := "button", disabled <-- busy.signal, onClick --> (_ => generate()), "生成恢复短语"))
              else None
            },
            child.maybe <-- words.signal.map { value =>
              if value.isEmpty then None
              else
                Some(
                  div(
                    cls := "recovery-words",
                    value.zipWithIndex.map { case (word, index) =>
                      div(cls := "recovery-word", span(cls := "recovery-index", s"${index + 1}"), span(word))
                    }
                  )
                )
            },
            child.maybe <-- positions.signal.map { chosen =>
              if chosen.isEmpty then None
              else
                Some(
                  div(
                    cls := "recovery-confirm",
                    p(s"请按顺序填入第 ${chosen.map(_ + 1).mkString("、")} 个词，确认你已经抄写。"),
                    chosen.zipWithIndex.map { case (position, slot) =>
                      input(
                        cls         := "text-input",
                        placeholder := s"第 ${position + 1} 个词",
                        value <-- inputs.signal.map(values => values(slot)),
                        onInput.mapToValue --> (text => updateInput(slot, text))
                      )
                    },
                    button(cls := "primary-button", tpe := "button", disabled <-- busy.signal, onClick --> (_ => confirm()), "确认已抄写")
                  )
                )
            },
            div(
              cls := "recovery-tools",
              label(
                cls := "field",
                span(cls      := "field-label", "本机口令（用于再次查看或导出恢复文件）"),
                input(
                  tpe         := "password",
                  cls         := "text-input",
                  placeholder := "本机口令",
                  value <-- passphrase,
                  onInput.mapToValue --> passphrase
                )
              ),
              div(
                cls := "panel-foot",
                button(cls := "link-button", tpe := "button", disabled <-- busy.signal, onClick --> (_ => reveal()), "再次查看短语"),
                button(cls := "link-button", tpe := "button", disabled <-- busy.signal, onClick --> (_ => ack()), "我已抄写"),
                button(cls := "link-button", tpe := "button", disabled <-- busy.signal, onClick --> (_ => exportFile()), "导出恢复文件")
              ),
              child.maybe <-- exported.signal.map(done => if done then Some(p(cls := "form-hint", "恢复文件已开始下载。")) else None)
            ),
            child.maybe <-- error.signal.map(_.map(message => p(cls := "form-error", message)))
          ),
          div(
            cls := "panel-foot",
            button(cls := "link-button", tpe := "button", onClick --> (_ => api.lock()), "锁定并退出")
          )
        )
      )
    )
