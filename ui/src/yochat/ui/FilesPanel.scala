package yochat.ui

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** S5 file console: local shares, downloads, transfer station, mirror consents and records. */
object FilesPanel:

  def apply(api: ApiClient, ui: UiState): HtmlElement =
    val shares     = Var(Vector.empty[ShareInfo])
    val downloads  = Var(Vector.empty[DownloadInfo])
    val consents   = Var(Vector.empty[ConsentInfo])
    val stats      = Var(FileStats(0L, 0L, Vector.empty, Vector.empty))
    val summary    = Var("")
    val peer       = Var(Option.empty[Contact])
    val peerShares = Var(Vector.empty[ShareInfo])
    val listing    = Var(Vector.empty[BrowseEntryView])
    val browsePath = Var("")
    val timer      = Var(0)

    def refresh(): Unit =
      api.fileShares().onComplete {
        case Success(values) => shares.set(values)
        case Failure(_)      => ()
      }
      api.fileDownloads().onComplete {
        case Success(values) => downloads.set(values)
        case Failure(_)      => ()
      }
      api.mirrorConsents().onComplete {
        case Success(values) => consents.set(values)
        case Failure(_)      => ()
      }
      api.fileStats().onComplete {
        case Success(value) => stats.set(value)
        case Failure(_)     => ()
      }
      api.transferSummary().onComplete {
        case Success(value) =>
          summary.set(
            s"下载 ${Json.long(value, "downloads").getOrElse(0L)} 次 · 去重 ${Json.long(value, "uniqueDownloaders").getOrElse(0L)} 人 · " +
              s"成功 ${Json.long(value, "successes").getOrElse(0L)} 次 · 去重成功 ${Json.long(value, "uniqueSuccessful").getOrElse(0L)} 人 · " +
              s"浏览 ${Json.long(value, "browses").getOrElse(0L)} 次 · 去重浏览 ${Json.long(value, "uniqueBrowsers").getOrElse(0L)} 人"
          )
        case Failure(_)     => ()
      }

    def deleteRecords(): Unit =
      api.deleteTransferRecords().onComplete {
        case Success(_)    => refresh()
        case Failure(fail) => ui.failure(api.describeError(fail))
      }

    def addShare(): Unit =
      Option(dom.window.prompt("要共享的文件或目录绝对路径")).map(_.trim).filter(_.nonEmpty).foreach { path =>
        val name  = Option(dom.window.prompt("显示名（可留空）")).getOrElse("")
        val scope = Option(dom.window.prompt("可见范围：all（全部联系人）/ group（分组）/ contact（单个联系人）", "all")).getOrElse("all").trim
        val id    = if scope == "all" then "" else Option(dom.window.prompt("分组或联系人 id（32 字节 hex）")).getOrElse("")
        val kind  = if path.endsWith("/") then "dir" else "file"
        api
          .registerFileShare(path, name, kind, if scope == "all" then Vector("all" -> "") else Vector(scope -> id), None)
          .onComplete {
            case Success(_)    => refresh()
            case Failure(fail) => ui.failure(api.describeError(fail))
          }
      }

    def browse(contact: Contact): Unit =
      peer.set(Some(contact))
      api.browseShares(contact.userPub).onComplete {
        case Success(values) => peerShares.set(values)
        case Failure(fail)   => ui.failure(api.describeError(fail))
      }

    def openShare(share: ShareInfo): Unit =
      peer.now().foreach { contact =>
        if share.kind == "file" then
          api.startShareDownload(contact.userPub, share.shareId, "", None).onComplete {
            case Success(_)    => refresh()
            case Failure(fail) => ui.failure(api.describeError(fail))
          }
        else
          api.browseDirectory(contact.userPub, share.shareId, browsePath.now(), None).onComplete {
            case Success(view) => listing.set(view.entries)
            case Failure(fail) => ui.failure(api.describeError(fail))
          }
      }

    div(
      cls := "files-panel",
      onMountCallback { _ =>
        refresh()
        timer.set(dom.window.setInterval(() => refresh(), 1500))
      },
      onUnmountCallback { _ =>
        if timer.now() != 0 then dom.window.clearInterval(timer.now())
      },
      div(
        cls := "files-head",
        h1("文件"),
        div(
          cls := "files-actions",
          button(cls := "primary-button small", tpe := "button", onClick --> (_ => addShare()), "新建共享"),
          button(cls := "link-button", tpe          := "button", onClick --> (_ => refresh()), "刷新")
        )
      ),
      div(
        cls := "files-grid",
        div(
          cls := "files-section",
          h2("我的共享"),
          child <-- shares.signal.map { values =>
            if values.isEmpty then div(cls := "files-empty", "还没有共享。共享是活引用，只暴露显示名与相对路径。")
            else
              div(
                values.map { share =>
                  div(
                    cls := "files-row",
                    span(cls := "files-name", share.displayName),
                    span(cls := "files-meta", if share.kind == "dir" then "目录" else "文件"),
                    span(cls := "files-meta", share.status),
                    button(
                      cls    := "link-button danger",
                      tpe    := "button",
                      onClick --> (_ => api.revokeFileShare(share.shareId).onComplete { case _ => refresh() }),
                      "撤销"
                    )
                  )
                }
              )
          }
        ),
        div(
          cls := "files-section",
          h2("下载"),
          button(
            cls := "link-button danger",
            tpe := "button",
            onClick --> (_ => deleteRecords()),
            "删除传输记录"
          ),
          child <-- downloads.signal.map { values =>
            if values.isEmpty then div(cls := "files-empty", "没有下载。文件只在提供设备在线时可取。")
            else
              div(
                values.map { download =>
                  val percent = if download.size <= 0 then 0 else ((download.bytes * 100) / download.size).min(100).toInt
                  div(
                    cls := "files-row",
                    span(cls := "files-name", download.displayName),
                    span(cls := "files-meta", s"${download.state} · ${download.sources} 源"),
                    span(cls := "files-meta", s"$percent%"),
                    if download.state == "running" then
                      button(
                        cls := "link-button",
                        tpe := "button",
                        onClick --> (_ => api.cancelFileDownload(download.downloadId).onComplete { case _ => refresh() }),
                        "取消"
                      )
                    else if download.state == "complete" then
                      button(
                        cls := "link-button",
                        tpe := "button",
                        onClick --> (_ => api.registerMirror(download.downloadId).onComplete { case _ => refresh() }),
                        "登记为镜像"
                      )
                    else span()
                  )
                }
              )
          }
        ),
        div(
          cls := "files-section",
          h2("传输台"),
          div(
            cls := "files-meta",
            child.text <-- stats.signal.map(value => s"活动 ${value.activeTransfers.size} · 拒绝 ${value.rejected} · 排队 ${value.queued}")
          ),
          child <-- stats.signal.map { value =>
            div(
              value.activeTransfers.map { transfer =>
                div(
                  cls := "files-row",
                  span(cls := "files-name", transfer.relativePath),
                  span(cls := "files-meta", s"${transfer.bytes} B · ${transfer.rate} B/s"),
                  span(cls := "files-meta", s"${transfer.peerUser.take(8)} · ${transfer.peerDevice.take(8)}"),
                  span(cls := "files-meta", transfer.network)
                )
              }
            )
          },
          child <-- consents.signal.map { values =>
            if values.isEmpty then span()
            else
              div(
                h3("镜像同意"),
                values.map { consent =>
                  div(
                    cls := "files-row",
                    span(cls := "files-name", consent.displayName),
                    span(cls := "files-meta", s"${consent.requesterUser} · ${consent.requesterDevice}"),
                    button(
                      cls    := "link-button",
                      tpe    := "button",
                      onClick --> (_ => api.answerConsent(consent.id, "once").onComplete { case _ => refresh() }),
                      "一次"
                    ),
                    button(
                      cls    := "link-button",
                      tpe    := "button",
                      onClick --> (_ => api.answerConsent(consent.id, "always").onComplete { case _ => refresh() }),
                      "永远"
                    ),
                    button(
                      cls    := "link-button danger",
                      tpe    := "button",
                      onClick --> (_ => api.answerConsent(consent.id, "deny").onComplete { case _ => refresh() }),
                      "拒绝"
                    )
                  )
                }
              )
          }
        ),
        div(
          cls := "files-section",
          h2("浏览联系人共享"),
          child <-- api.state.signal.map { state =>
            div(
              cls := "files-peer-row",
              state.contacts.map(contact =>
                button(cls := "link-button", tpe := "button", onClick --> (_ => browse(contact)), contact.displayName)
              )
            )
          },
          child <-- peerShares.signal.map { values =>
            div(
              values.map { share =>
                div(
                  cls := "files-row",
                  span(cls := "files-name", share.displayName),
                  span(cls := "files-meta", if share.kind == "dir" then "目录" else "文件"),
                  button(
                    cls    := "link-button",
                    tpe    := "button",
                    onClick --> (_ => openShare(share)),
                    if share.kind == "dir" then "列目录" else "下载"
                  )
                )
              }
            )
          },
          input(
            cls         := "text-input small",
            placeholder := "共享内相对路径（目录浏览用）",
            value <-- browsePath,
            onInput.mapToValue --> (value => browsePath.set(value))
          ),
          child <-- listing.signal.map { values =>
            div(
              values.map { entry =>
                div(
                  cls := "files-row",
                  span(cls := "files-name", entry.name),
                  span(cls := "files-meta", if entry.isDir then "目录" else s"${entry.size} B")
                )
              }
            )
          }
        ),
        div(
          cls := "files-section",
          h2("记录"),
          div(cls := "files-meta", child.text <-- summary.signal),
          div(cls := "files-meta", "记录不自动过期；可在 API 中按时间段删除。")
        )
      )
    )
