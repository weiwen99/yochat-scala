package yochat.ui

import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*

object UnlockView:

  def apply(api: ApiClient): HtmlElement =
    val passphrase   = Var("")
    val phrase       = Var("")
    val confirmText  = Var("")
    val newSecret    = Var("")
    val recoveryFile = Var("")
    val mode         = Var("passphrase") // passphrase | phrase | restore
    val localError   = Var(Option.empty[String])
    val busy         = Var(false)
    val remember     = Var(true)
    val keychain     = Var(false)
    val creating     = api.state.signal.map(_.instanceExists == false)
    val electron     = js.typeOf(js.Dynamic.global.yochat) != "undefined"
    val showConfirm  = mode.signal.combineWith(creating).map { case (current, isCreating) =>
      current == "passphrase" && isCreating
    }

    def loadStoredPassphrase(): Unit =
      val loaded =
        js.Dynamic.global.yochat.applyDynamic("loadPassphrase")().asInstanceOf[js.Promise[String]] // scalafix:ok DisableSyntax.asInstanceOf
      loaded.toFuture.foreach { value =>
        Option(value).filter(_.nonEmpty).foreach { stored =>
          passphrase.set(stored)
          confirmText.set(stored)
        }
      }

    def submit(): Unit =
      mode.now() match
        case "phrase"  =>
          busy.set(true)
          localError.set(None)
          api.unlockWithPhrase(phrase.now()).onComplete {
            case Success(_)    => busy.set(false)
            case Failure(fail) =>
              busy.set(false)
              localError.set(Some(failureMessage(fail)))
          }
        case "restore" =>
          if newSecret.now().trim.length < 8 then localError.set(Some("新口令至少 8 个字符"))
          else
            busy.set(true)
            localError.set(None)
            api.restoreInstance(phrase.now(), newSecret.now(), Option(recoveryFile.now()).filter(_.nonEmpty)).onComplete {
              case Success(_)    => busy.set(false)
              case Failure(fail) =>
                busy.set(false)
                localError.set(Some(failureMessage(fail)))
            }
        case _         =>
          val value = passphrase.now()
          if value.trim.length < 8 then localError.set(Some("口令至少 8 个字符"))
          else if api.state.now().instanceExists == false && value != confirmText.now() then localError.set(Some("两次输入的口令不一致"))
          else
            busy.set(true)
            localError.set(None)
            api.unlock(value).onComplete {
              case Success(_)    =>
                busy.set(false)
                if electron && keychain.now() && remember.now() then js.Dynamic.global.yochat.applyDynamic("savePassphrase")(value)
              case Failure(fail) =>
                busy.set(false)
                localError.set(Some(failureMessage(fail)))
            }

    div(
      cls := "unlock",
      onMountCallback { _ =>
        if electron then
          val available = js.Dynamic.global.yochat
            .applyDynamic("keychainAvailable")()
            .asInstanceOf[js.Promise[Boolean]] // scalafix:ok DisableSyntax.asInstanceOf
          available.toFuture.foreach { enabled =>
            keychain.set(enabled)
            if enabled then loadStoredPassphrase()
          }
      },
      div(
        cls := "unlock-story",
        div(
          cls   := "story-top",
          div(
            cls := "brand-lockup",
            span(cls := "brand-mark", "有"),
            div(span(cls := "brand-name", "有聊"), span(cls := "brand-sub", "YOCHAT / S1"))
          )
        ),
        div(
          cls   := "story-copy",
          p(cls := "story-kicker", "PRIVATE CORRESPONDENCE"),
          h1("只属于你们两个人的通信。"),
          p(cls := "story-lede", "没有账号服务器。你与本机保存关系、密钥和消息；一台中继只转发密文。"),
          div(
            cls := "story-route",
            routeStop("本机", "这台设备", "source"),
            routeLine(),
            routeStop("中继", "只转发密文", "relay"),
            routeLine(),
            routeStop("对方", "另一台设备", "target")
          ),
          p(cls := "story-note", "中继可以看到连接时间与帧数量；它看不到消息正文。")
        ),
        div(cls := "story-foot", span("消息默认永久保存在本机"), span("没有账号服务器，但有一个中继"))
      ),
      div(
        cls := "unlock-panel",
        div(
          cls := "panel-card",
          div(
            cls   := "panel-head",
            span(cls := "panel-label", "本机身份"),
            h2(child.text <-- mode.signal.combineWith(creating).map {
              case ("phrase", _)  => "用恢复短语解锁"
              case ("restore", _) => "从恢复文件恢复身份"
              case (_, true)      => "创建一台新设备"
              case _              => "解锁这台设备"
            }),
            p(child.text <-- mode.signal.combineWith(creating).map {
              case ("phrase", _)  => "输入 24 个词的恢复短语。它只在能打开本机恢复文件时有效。"
              case ("restore", _) => "恢复需要恢复文件与短语两样东西。恢复的是用户身份，不含历史与设备列表；联系人需要重新建立。"
              case (_, true)      => "口令用于保护本机数据库与身份密钥。它不会离开这台设备。"
              case _              => "输入本机口令。解锁之前，界面不会读取联系人或消息。"
            })
          ),
          form(
            cls   := "unlock-form",
            onSubmit.preventDefault --> (_ => submit()),
            child.maybe <-- mode.signal.map {
              case "passphrase" =>
                Some(
                  label(
                    cls := "field",
                    span(cls       := "field-label", "本机口令"),
                    input(
                      tpe          := "password",
                      cls          := "text-input",
                      placeholder  := "至少 8 个字符",
                      autoComplete := "current-password",
                      autoFocus    := true,
                      value <-- passphrase,
                      onInput.mapToValue --> passphrase
                    )
                  )
                )
              case _            =>
                Some(
                  label(
                    cls := "field",
                    span(cls      := "field-label", "恢复短语（24 个词）"),
                    textArea(
                      cls         := "text-input phrase-input",
                      rows        := 3,
                      placeholder := "word1 word2 … word24",
                      value <-- phrase,
                      onInput.mapToValue --> phrase
                    )
                  )
                )
            },
            child.maybe <-- mode.signal.map {
              case "restore" =>
                Some(
                  div(
                    label(
                      cls := "field",
                      span(cls      := "field-label", "新口令"),
                      input(
                        tpe         := "password",
                        cls         := "text-input",
                        placeholder := "至少 8 个字符",
                        value <-- newSecret,
                        onInput.mapToValue --> newSecret
                      )
                    ),
                    label(
                      cls := "field",
                      span(cls      := "field-label", "恢复文件内容（base64；留空则使用本机已有文件）"),
                      textArea(
                        cls         := "text-input phrase-input",
                        rows        := 2,
                        placeholder := "粘贴 recovery.bin 的 base64",
                        value <-- recoveryFile,
                        onInput.mapToValue --> recoveryFile
                      )
                    )
                  )
                )
              case _         => None
            },
            child.maybe <-- showConfirm.map { visible =>
              if visible then
                Some(
                  label(
                    cls := "field",
                    span(cls      := "field-label", "再次输入"),
                    input(
                      tpe         := "password",
                      cls         := "text-input",
                      placeholder := "重复口令",
                      value <-- confirmText,
                      onInput.mapToValue --> confirmText
                    )
                  )
                )
              else None
            },
            child.maybe <-- keychain.signal.map { available =>
              if available then
                Some(
                  label(
                    cls := "remember-row",
                    input(tpe := "checkbox", checked <-- remember, onChange.mapToChecked --> remember),
                    span("在系统钥匙串中记住本机口令")
                  )
                )
              else None
            },
            child.maybe <-- localError.signal.map(_.map(message => p(cls := "form-error", message))),
            button(
              tpe := "submit",
              cls := "primary-button wide",
              disabled <-- busy.signal,
              child.text <-- mode.signal.combineWith(creating).map {
                case ("phrase", _)  => "用短语解锁"
                case ("restore", _) => "恢复并进入"
                case (_, true)      => "创建并进入"
                case _              => "解锁"
              }
            )
          ),
          div(
            cls   := "panel-foot",
            button(
              cls := "link-button",
              tpe := "button",
              onClick --> (_ => mode.set(if mode.now() == "phrase" then "passphrase" else "phrase")),
              child.text <-- mode.signal.map(value => if value == "phrase" then "改用本机口令" else "用恢复短语解锁")
            ),
            button(
              cls := "link-button",
              tpe := "button",
              onClick --> (_ => mode.set(if mode.now() == "restore" then "passphrase" else "restore")),
              "从恢复文件恢复"
            )
          ),
          div(cls := "panel-foot", span(cls := "mini-route", Icons("route"), "端到端加密"), span(cls := "mini-route", Icons("shield"), "本机持有密钥"))
        ),
        p(cls := "panel-legal", "这是 S1：一个联系人的单聊。消息经中继转发，但只有两端设备能读取。")
      )
    )

  private def routeStop(title: String, detail: String, kind: String): HtmlElement =
    div(
      cls := s"story-stop $kind",
      span(cls := "story-node"),
      div(span(cls := "story-stop-title", title), span(cls := "story-stop-detail", detail))
    )

  private def routeLine(): HtmlElement = div(cls := "story-line")

  private def failureMessage(failure: Throwable): String =
    failure match
      case api: ApiException =>
        api.code match
          case "unlock-failed"               => "口令或恢复短语不正确，或这台设备的恢复文件无法打开。"
          case "weak-passphrase"             => "新设备的本机口令至少需要 8 个字符。"
          case "bad-request:instance-exists" => "本机已有实例，不能覆盖恢复。"
          case "bad-request:recovery-phrase" => "恢复短语的词数或校验和不正确。"
          case "bad-request:recovery-file"   => "恢复文件内容不是有效的 base64。"
          case other                         => s"无法打开本机：$other"
      case _                 => "本机服务暂时不可用。请确认 YoChat 服务已经启动。"
