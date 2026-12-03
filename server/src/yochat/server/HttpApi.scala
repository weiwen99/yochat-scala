package yochat.server

import scala.util.{Failure, Success}
import scala.util.control.NonFatal

import cats.effect.unsafe.IORuntime
import cats.effect.IO
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.ws.{Message, TextMessage}
import org.apache.pekko.http.scaladsl.server.Directives.*
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.Http.ServerBinding
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.OverflowStrategy
import scodec.bits.ByteVector
import ujson.Value

final class HttpApi private ():

  def routes(service: AppService, hub: EventHub)(using
    materializer: Materializer,
    runtime: IORuntime
  ): Route =
    respondWithHeaders(RawHeader("Content-Security-Policy", HttpApi.SecurityPolicy)) {
      pathPrefix("api") {
        path("events") {
          get {
            handleWebSocketMessages(eventFlow(hub))
          }
        } ~
          path("session") {
            get {
              onComplete(service.sessionJson.unsafeToFuture()) {
                case Success(value) => completeJson(value)
                case Failure(_)     => completeError(StatusCodes.InternalServerError, "internal")
              }
            }
          } ~
          path("state") {
            get {
              completeResult(service.stateJson)
            }
          } ~
          path("search") {
            get {
              parameters("q", "limit".as[Int].?) { (query, limit) =>
                completeResult(service.search(query, limit.getOrElse(20)))
              }
            }
          } ~
          path("unlock") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  field(json, "recoveryPhrase") match
                    case Some(_) =>
                      string(json, "recoveryPhrase") match
                        case Right(phrase) =>
                          service.unlockWithRecoveryPhrase(phrase.toCharArray).flatMap {
                            case Right(_)    => service.stateJson
                            case Left(error) => IO.pure(Left(error))
                          }
                        case Left(error)   => IO.pure(Left(error))
                    case None    =>
                      string(json, "passphrase") match
                        case Right(passphrase) =>
                          service.unlock(passphrase.toCharArray).flatMap {
                            case Right(_)    => service.stateJson
                            case Left(error) => IO.pure(Left(error))
                          }
                        case Left(error)       => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("recovery" / "status") {
            get {
              completeResult(service.recoveryStatus.map(Right(_)))
            }
          } ~
          path("recovery" / "create") {
            post {
              completeResult(service.createRecovery)
            }
          } ~
          path("recovery" / "confirm") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  words(json) match
                    case Right(values) => service.confirmRecovery(values)
                    case Left(error)   => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("recovery" / "ack") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  string(json, "passphrase") match
                    case Right(value) => service.ackRecovery(value.toCharArray)
                    case Left(error)  => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("recovery" / "reveal") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  string(json, "passphrase") match
                    case Right(value) => service.revealRecovery(value.toCharArray)
                    case Left(error)  => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("recovery" / "file") {
            get {
              completeResult(service.recoveryStatus.map(Right(_)))
            } ~
              post {
                entity(as[String]) { body =>
                  withObject(body) { json =>
                    field(json, "recoveryFile") match
                      case Some(_) =>
                        string(json, "recoveryFile") match
                          case Right(value) => service.importRecoveryFile(value)
                          case Left(error)  => IO.pure(Left(error))
                      case None    =>
                        string(json, "passphrase") match
                          case Right(value) => service.exportRecoveryFile(value.toCharArray)
                          case Left(error)  => IO.pure(Left(error))
                  }
                }
              }
          } ~
          path("recovery" / "restore") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  (string(json, "recoveryPhrase"), string(json, "newPassphrase")) match
                    case (Right(phrase), Right(newPassphrase)) =>
                      service.restoreInstance(phrase, newPassphrase, optionalField(json, "recoveryFile"))
                    case (Left(error), _)                      => IO.pure(Left(error))
                    case (_, Left(error))                      => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("instance" / "reset") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  string(json, "confirmation") match
                    case Right(value) => service.resetInstance(value)
                    case Left(error)  => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("lock") {
            post {
              completeResult(service.lock.as(Right(ujson.Obj("locked" -> true))))
            }
          } ~
          path("invitations") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  liftEither(
                    for
                      label    <- required(json, "channelLabel")(string)
                      account  <- required(json, "channelAccount")(string)
                      expected <- optional(json, "expectedAccount")(string)
                      note     <- optional(json, "note")(string)
                      hours    <- optional(json, "ttlHours")(long)
                    yield service.createInvitation(
                      label,
                      account,
                      expected,
                      math.max(1L, math.min(hours.getOrElse(24L), 168L)) * 3_600_000L,
                      note.getOrElse("")
                    )
                  )
                }
              }
            }
          } ~
          path("invitations" / "receive") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  liftEither(
                    for
                      text     <- required(json, "text")(string)
                      expected <- optional(json, "expectedAccount")(string)
                    yield service.receiveInvitation(text, expected)
                  )
                }
              }
            }
          } ~
          path("invitations" / Segment / "accept") { idRaw =>
            post {
              entity(as[String]) { body =>
                id(idRaw) match
                  case Left(error) => completeResult(IO.pure(Left(error)))
                  case Right(id)   =>
                    withObject(body) { json =>
                      liftEither(
                        for
                          label   <- required(json, "channelLabel")(string)
                          account <- required(json, "channelAccount")(string)
                          note    <- optional(json, "note")(string)
                        yield service.acceptInvitation(id, label, account, note.getOrElse(""))
                      )
                    }
              }
            }
          } ~
          path("invitations" / Segment / "reject") { idRaw =>
            post {
              id(idRaw) match
                case Left(error) => completeResult(IO.pure(Left(error)))
                case Right(id)   => completeResult(service.rejectInvitation(id).map(_.map(_ => ujson.Obj("ok" -> true))))
            }
          } ~
          path("contacts" / Segment / "devices") { userRaw =>
            get {
              completeResult(service.contactDevicesJson(userRaw))
            }
          } ~
          path("contacts" / Segment / "alias") { userRaw =>
            post {
              entity(as[String]) { body =>
                id(userRaw) match
                  case Left(error) => completeResult(IO.pure(Left(error)))
                  case Right(user) =>
                    withObject(body) { json =>
                      optional(json, "alias")(string) match
                        case Left(error)  => IO.pure(Left(error))
                        case Right(alias) => service.setAlias(user, alias).map(_.map(_ => ujson.Obj("ok" -> true)))
                    }
              }
            }
          } ~
          path("contacts" / Segment / "block") { userRaw =>
            post {
              id(userRaw) match
                case Left(error) => completeResult(IO.pure(Left(error)))
                case Right(user) =>
                  completeResult(service.blockContact(user).map(_.map(changed => ujson.Obj("ok" -> true, "changed" -> changed))))
            }
          } ~
          path("contacts" / Segment / "unblock") { userRaw =>
            post {
              id(userRaw) match
                case Left(error) => completeResult(IO.pure(Left(error)))
                case Right(user) =>
                  completeResult(service.unblockContact(user).map(_.map(changed => ujson.Obj("ok" -> true, "changed" -> changed))))
            }
          } ~
          path("contacts" / Segment / "note") { userRaw =>
            post {
              entity(as[String]) { body =>
                id(userRaw) match
                  case Left(error) => completeResult(IO.pure(Left(error)))
                  case Right(user) =>
                    withObject(body) { json =>
                      optional(json, "note")(string) match
                        case Left(error) => IO.pure(Left(error))
                        case Right(note) => service.setNote(user, note).map(_.map(_ => ujson.Obj("ok" -> true)))
                    }
              }
            }
          } ~
          path("contacts" / Segment / "delete") { userRaw =>
            post {
              entity(as[String]) { body =>
                id(userRaw) match
                  case Left(error) => completeResult(IO.pure(Left(error)))
                  case Right(user) =>
                    withObject(body) { json =>
                      optional(json, "deleteHistory")(bool) match
                        case Left(error)               => IO.pure(Left(error))
                        case Right(deleteHistoryValue) =>
                          service
                            .deleteContact(user, deleteHistoryValue.getOrElse(false))
                            .map(_.map(blockRecordKept => ujson.Obj("ok" -> true, "blockRecordKept" -> blockRecordKept)))
                    }
              }
            }
          } ~
          path("contacts" / Segment / "safety") { userRaw =>
            post {
              id(userRaw) match
                case Left(error) => completeResult(IO.pure(Left(error)))
                case Right(user) => completeResult(service.verifySafety(user).map(_.map(_ => ujson.Obj("ok" -> true))))
            }
          } ~
          path("conversations" / Segment / "messages" / "delete-preview") { conversationRaw =>
            get {
              parameters("after".as[Long].?, "before".as[Long].?) { (after, before) =>
                id(conversationRaw) match
                  case Right(conversationId) => completeResult(service.previewMessageDeletion(conversationId, after, before))
                  case Left(error)           => completeResult(IO.pure(Left(error)))
              }
            }
          } ~
          path("conversations" / Segment / "messages" / "delete") { conversationRaw =>
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  id(conversationRaw) match
                    case Left(error)           => IO.pure(Left(error))
                    case Right(conversationId) =>
                      val propagate = optional(json, "propagate")(bool).map(_.getOrElse(true)).getOrElse(true)
                      field(json, "messageId") match
                        case Some(_) =>
                          long(json, "messageId") match
                            case Right(messageId) => service.deleteMessage(conversationId, messageId, propagate)
                            case Left(error)      => IO.pure(Left(error))
                        case None    =>
                          (optional(json, "afterMs")(long), optional(json, "beforeMs")(long)) match
                            case (Right(after), Right(before)) => service.deleteMessageRange(conversationId, after, before, propagate)
                            case (Left(error), _)              => IO.pure(Left(error))
                            case (_, Left(error))              => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("groups") {
            get {
              completeResult(service.groupsJson)
            } ~
              post {
                entity(as[String]) { body =>
                  withObject(body) { json =>
                    string(json, "name") match
                      case Right(name) => service.createGroup(name)
                      case Left(error) => IO.pure(Left(error))
                  }
                }
              }
          } ~
          path("groups" / Segment / "rename") { idRaw =>
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  (id(idRaw), string(json, "name")) match
                    case (Right(groupId), Right(name)) => service.renameGroup(groupId, name)
                    case (Left(error), _)              => IO.pure(Left(error))
                    case (_, Left(error))              => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("groups" / Segment / "delete") { idRaw =>
            post {
              id(idRaw) match
                case Right(groupId) => completeResult(service.deleteGroup(groupId))
                case Left(error)    => completeResult(IO.pure(Left(error)))
            }
          } ~
          path("groups" / Segment / "members") { idRaw =>
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  (
                    id(idRaw),
                    string(json, "userPub").flatMap(value => ByteVector.fromHex(value).toRight(ServiceError.BadRequest("userPub")))
                  ) match
                    case (Right(groupId), Right(user)) => service.addGroupMember(groupId, user)
                    case (Left(error), _)              => IO.pure(Left(error))
                    case (_, Left(error))              => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("groups" / Segment / "remove-member") { idRaw =>
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  (
                    id(idRaw),
                    string(json, "userPub").flatMap(value => ByteVector.fromHex(value).toRight(ServiceError.BadRequest("userPub")))
                  ) match
                    case (Right(groupId), Right(user)) => service.removeGroupMember(groupId, user)
                    case (Left(error), _)              => IO.pure(Left(error))
                    case (_, Left(error))              => IO.pure(Left(error))
                }
              }
            }
          } ~
          path("deletions" / "pending") {
            get {
              completeResult(service.pendingCompanionDeletions)
            }
          } ~
          path("deletions" / "confirm") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  deletionRequest(json, confirm = true, service)
                }
              }
            }
          } ~
          path("deletions" / "dismiss") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  deletionRequest(json, confirm = false, service)
                }
              }
            }
          } ~
          path("conversations" / Segment / "messages") { conversationRaw =>
            get {
              parameter("limit".as[Int].?) { requested =>
                id(conversationRaw) match
                  case Left(error) => completeResult(IO.pure(Left(error)))
                  case Right(id)   =>
                    completeResult(service.messagesJson(id, requested.fold(200)(value => math.max(1, math.min(value, 1_000)))))
              }
            } ~
              post {
                entity(as[String]) { body =>
                  id(conversationRaw) match
                    case Left(error) => completeResult(IO.pure(Left(error)))
                    case Right(id)   =>
                      withObject(body) { json =>
                        string(json, "body") match
                          case Left(error)                                              => IO.pure(Left(error))
                          case Right(text) if text.trim.isEmpty || text.length > 65_536 =>
                            IO.pure(Left(ServiceError.BadRequest("message-body")))
                          case Right(text)                                              =>
                            val quoteId: Either[ServiceError, Option[Long]] = optional(json, "quoteMessageId")(long)
                            quoteId match
                              case Left(error)  => IO.pure(Left(error))
                              case Right(value) =>
                                service.sendMessage(id, text, value).map(_.map(messageId => ujson.Obj("messageId" -> messageId)))
                      }
                }
              }
          } ~
          path("devices") {
            get {
              completeResult(service.devicesJson)
            }
          } ~
          path("devices" / "pairing") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  val ttl = optional(json, "ttlHours")(long).toOption.flatten
                    .map(hours => math.max(1L, math.min(hours, 168L)) * 3_600_000L)
                    .getOrElse(24L * 3_600_000L)
                  service.createPairingInvite(ttl)
                }
              }
            }
          } ~
          path("devices" / "pairing" / "inspect") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  string(json, "requestCode") match
                    case Left(error)                         => IO.pure(Left(error))
                    case Right(code) if code.trim.isEmpty    => IO.pure(Left(ServiceError.BadRequest("request-code")))
                    case Right(code) if code.length > 32_768 => IO.pure(Left(ServiceError.BadRequest("request-code")))
                    case Right(code)                         => service.inspectPairing(code)
                }
              }
            }
          } ~
          path("devices" / "pairing" / "confirm") {
            post {
              entity(as[String]) { body =>
                withObject(body) { json =>
                  (string(json, "requestCode"), string(json, "confirmation")) match
                    case (Left(error), _)                                              => IO.pure(Left(error))
                    case (_, Left(error))                                              => IO.pure(Left(error))
                    case (Right(code), _) if code.trim.isEmpty || code.length > 32_768 => IO.pure(Left(ServiceError.BadRequest("request-code")))
                    case (_, Right(confirmation)) if confirmation.trim.isEmpty         => IO.pure(Left(ServiceError.BadRequest("confirmation")))
                    case (Right(code), Right(confirmation))                            => service.confirmPairing(code, confirmation)
                }
              }
            }
          } ~
          path("devices" / Segment / "revoke") { deviceRaw =>
            post {
              completeResult(service.revokeDevice(deviceRaw).map(_.map(_ => ujson.Obj("ok" -> true))))
            }
          } ~
          path("devices" / Segment / "sync") { deviceRaw =>
            post {
              completeResult(service.syncDevice(deviceRaw).map(_.map(_ => ujson.Obj("ok" -> true))))
            }
          } ~
          path("rekey" / Segment) { sessionRaw =>
            post {
              id(sessionRaw) match
                case Left(error)      => completeResult(IO.pure(Left(error)))
                case Right(sessionId) => completeResult(service.startRekey(sessionId).map(_.map(_ => ujson.Obj("ok" -> true))))
            }
          } ~
          pathPrefix("chat-groups") {
            pathEndOrSingleSlash {
              get {
                completeResult(service.chatGroupsJson)
              } ~
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (string(json, "name"), memberList(json)) match
                        case (Right(name), Right(members)) => service.createChatGroup(name, members)
                        case (Left(error), _)              => IO.pure(Left(error))
                        case (_, Left(error))              => IO.pure(Left(error))
                    }
                  }
                }
            } ~
              path("invites") {
                get {
                  completeResult(service.chatGroupInvitesJson)
                }
              } ~
              path("invites" / Segment / "accept") { inviteRaw =>
                post {
                  completeResult(
                    id(inviteRaw) match
                      case Right(inviteId) => service.acceptChatGroupInvite(inviteId)
                      case Left(error)     => IO.pure(Left(error))
                  )
                }
              } ~
              path("invites" / Segment / "reject") { inviteRaw =>
                post {
                  completeResult(
                    id(inviteRaw) match
                      case Right(inviteId) => service.rejectChatGroupInvite(inviteId)
                      case Left(error)     => IO.pure(Left(error))
                  )
                }
              } ~
              path(Segment / "messages") { groupRaw =>
                (get & parameter("limit".?)) { limitRaw =>
                  completeResult(
                    id(groupRaw) match
                      case Right(groupId) =>
                        service.chatGroupMessages(groupId, limitRaw.flatMap(_.toIntOption).getOrElse(200))
                      case Left(error)    => IO.pure(Left(error))
                  )
                } ~
                  post {
                    entity(as[String]) { body =>
                      withObject(body) { json =>
                        (id(groupRaw), string(json, "body")) match
                          case (Right(groupId), Right(text)) => service.sendChatGroupMessage(groupId, text)
                          case (Left(error), _)              => IO.pure(Left(error))
                          case (_, Left(error))              => IO.pure(Left(error))
                      }
                    }
                  } ~
                  delete {
                    completeResult(
                      id(groupRaw) match
                        case Right(groupId) => service.deleteChatGroupHistory(groupId)
                        case Left(error)    => IO.pure(Left(error))
                    )
                  }
              } ~
              path(Segment / "invite") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), member(json, "userPub")) match
                        case (Right(groupId), Right(member)) => service.inviteChatGroupMember(groupId, member)
                        case (Left(error), _)                => IO.pure(Left(error))
                        case (_, Left(error))                => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path(Segment / "members" / "remove") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), member(json, "userPub")) match
                        case (Right(groupId), Right(member)) => service.removeChatGroupMember(groupId, member)
                        case (Left(error), _)                => IO.pure(Left(error))
                        case (_, Left(error))                => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path(Segment / "members" / "role") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), member(json, "userPub"), string(json, "role")) match
                        case (Right(groupId), Right(member), Right(role)) => service.setChatGroupRole(groupId, member, role)
                        case (Left(error), _, _)                          => IO.pure(Left(error))
                        case (_, Left(error), _)                          => IO.pure(Left(error))
                        case (_, _, Left(error))                          => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path(Segment / "rename") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), string(json, "name")) match
                        case (Right(groupId), Right(name)) => service.renameChatGroup(groupId, name)
                        case (Left(error), _)              => IO.pure(Left(error))
                        case (_, Left(error))              => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path(Segment / "leave") { groupRaw =>
                post {
                  completeResult(
                    id(groupRaw) match
                      case Right(groupId) => service.leaveChatGroup(groupId)
                      case Left(error)    => IO.pure(Left(error))
                  )
                }
              } ~
              path(Segment / "dissolve") { groupRaw =>
                post {
                  completeResult(
                    id(groupRaw) match
                      case Right(groupId) => service.dissolveChatGroup(groupId)
                      case Left(error)    => IO.pure(Left(error))
                  )
                }
              } ~
              path(Segment / "block") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), member(json, "userPub")) match
                        case (Right(groupId), Right(member)) =>
                          service.blockChatGroupMember(groupId, member, optionalField(json, "scope").getOrElse("group"))
                        case (Left(error), _)                => IO.pure(Left(error))
                        case (_, Left(error))                => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path(Segment / "unblock") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), member(json, "userPub")) match
                        case (Right(groupId), Right(member)) =>
                          service.unblockChatGroupMember(groupId, member, optionalField(json, "scope").getOrElse("group"))
                        case (Left(error), _)                => IO.pure(Left(error))
                        case (_, Left(error))                => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path(Segment / "resend") { groupRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (id(groupRaw), member(json, "author"), seqList(json)) match
                        case (Right(groupId), Right(author), Right(seqs)) => service.requestChatGroupResend(groupId, author, seqs)
                        case (Left(error), _, _)                          => IO.pure(Left(error))
                        case (_, Left(error), _)                          => IO.pure(Left(error))
                        case (_, _, Left(error))                          => IO.pure(Left(error))
                    }
                  }
                }
              }
          } ~
          pathPrefix("files") {
            path("upload") {
              post {
                optionalHeaderValueByName("X-Yochat-Filename") { rawName =>
                  entity(as[Array[Byte]]) { bytes =>
                    completeResult(service.saveUpload(bytes, rawName.getOrElse("upload.bin")))
                  }
                }
              }
            } ~
              path("send") {
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      (string(json, "conversationId"), string(json, "path")) match
                        case (Right(conversationRaw), Right(path)) =>
                          id(conversationRaw) match
                            case Left(error)           => IO.pure(Left(error))
                            case Right(conversationId) =>
                              val copy       = optional(json, "copy")(bool).map(_.getOrElse(false)).getOrElse(false)
                              val expiryDays = optional(json, "expiryDays")(long).map(_.getOrElse(7L)).getOrElse(7L)
                              val caption    = optionalField(json, "caption").getOrElse("")
                              service.sendFile(conversationId, path, copy, expiryDays, caption)
                        case _                                     => IO.pure(Left(ServiceError.BadRequest("send")))
                    }
                  }
                }
              } ~
              path("messages" / LongNumber / "revoke") { messageId =>
                post(completeResult(service.revokeFileSend(messageId).map(_.map(_ => ujson.Obj("ok" -> true)))))
              } ~
              path("messages" / LongNumber / "extend") { messageId =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      optional(json, "expiryDays")(long).map(_.getOrElse(7L)).toOption match
                        case None       => IO.pure(Left(ServiceError.BadRequest("expiryDays")))
                        case Some(days) => service.extendFileSend(messageId, days).map(_.map(_ => ujson.Obj("ok" -> true)))
                    }
                  }
                }
              } ~
              path("shares") {
                get(completeResult(service.fileSharesJson)) ~
                  post {
                    entity(as[String]) { body =>
                      withObject(body) { json =>
                        (string(json, "path"), optionalField(json, "displayName")) match
                          case (Right(path), displayName) =>
                            val kind      = optionalField(json, "kind").getOrElse("dir")
                            val grants    = field(json, "grants") match
                              case Some(ujson.Arr(items)) =>
                                items.toVector.flatMap(item =>
                                  (
                                    item.obj.get("scope").collect { case ujson.Str(value) => value },
                                    item.obj.get("id").collect { case ujson.Str(value) => value }
                                  ) match
                                    case (Some(scope), Some(grantId)) => Some((scope, grantId))
                                    case _                            => None
                                )
                              case _                      => Vector.empty
                            val expiresAt = optional(json, "expiresAt")(long).toOption.flatten
                            service.registerShare(path, displayName, kind, grants, expiresAt)
                          case (Left(error), _)           => IO.pure(Left(error))
                      }
                    }
                  }
              } ~
              path("shares" / Segment / "revoke") { shareRaw =>
                post {
                  id(shareRaw) match
                    case Left(error)    => completeResult(IO.pure(Left(error)))
                    case Right(shareId) => completeResult(service.revokeFileShare(shareId).map(_.map(_ => ujson.Obj("ok" -> true))))
                }
              } ~
              path("browse" / Segment) { peerRaw =>
                get {
                  id(peerRaw) match
                    case Left(error) => completeResult(IO.pure(Left(error)))
                    case Right(peer) => completeResult(service.browseShares(peer))
                }
              } ~
              path("browse" / Segment / Segment) { (peerRaw, shareRaw) =>
                get {
                  (id(peerRaw), id(shareRaw)) match
                    case (Left(error), _)              => completeResult(IO.pure(Left(error)))
                    case (_, Left(error))              => completeResult(IO.pure(Left(error)))
                    case (Right(peer), Right(shareId)) =>
                      parameter("path".?, "cursor".?) { (path, cursor) =>
                        completeResult(service.browseDirectory(peer, shareId, path.getOrElse(""), cursor.filter(_.nonEmpty)))
                      }
                }
              } ~
              path("downloads") {
                get(completeResult(service.fileDownloadsJson)) ~
                  post {
                    entity(as[String]) { body =>
                      withObject(body) { json =>
                        (optional(json, "messageId")(fileLong), optionalField(json, "peerUser"), optionalField(json, "shareId")) match
                          case (Right(Some(messageId)), _, _)     =>
                            service.startFileDownload(messageId, optionalField(json, "downloadId").flatMap(value => ByteVector.fromHex(value)))
                          case (_, Some(peerRaw), Some(shareRaw)) =>
                            (id(peerRaw), id(shareRaw)) match
                              case (Right(peer), Right(shareId)) =>
                                val relative = optionalField(json, "path").getOrElse("")
                                val expected = optionalField(json, "expectedContentId").flatMap(value => ByteVector.fromHex(value))
                                service.startShareDownload(
                                  peer,
                                  shareId,
                                  relative,
                                  expected,
                                  optionalField(json, "downloadId").flatMap(value => ByteVector.fromHex(value))
                                )
                              case _                             => IO.pure(Left(ServiceError.BadRequest("download")))
                          case _                                  => IO.pure(Left(ServiceError.BadRequest("download")))
                      }
                    }
                  }
              } ~
              path("downloads" / Segment / "cancel") { downloadRaw =>
                post {
                  ByteVector.fromHex(downloadRaw) match
                    case Some(value) if value.size == 16L =>
                      completeResult(service.cancelFileDownload(value).map(_.map(_ => ujson.Obj("ok" -> true))))
                    case _                                => completeResult(IO.pure(Left(ServiceError.BadRequest("download-id"))))
                }
              } ~
              path("mirrors" / Segment / "register") { downloadRaw =>
                post {
                  ByteVector.fromHex(downloadRaw) match
                    case Some(value) if value.size == 16L =>
                      completeResult(service.registerMirror(value).map(_.map(_ => ujson.Obj("ok" -> true))))
                    case _                                => completeResult(IO.pure(Left(ServiceError.BadRequest("download-id"))))
                }
              } ~
              path("consents") {
                get(completeResult(service.mirrorConsentsJson))
              } ~
              path("consents" / Segment) { idRaw =>
                post {
                  entity(as[String]) { body =>
                    withObject(body) { json =>
                      string(json, "decision") match
                        case Right(decision) => service.answerMirrorConsent(idRaw, decision).map(_.map(_ => ujson.Obj("ok" -> true)))
                        case Left(error)     => IO.pure(Left(error))
                    }
                  }
                }
              } ~
              path("stats") {
                get(completeResult(service.fileStatsJson))
              } ~
              path("records") {
                get {
                  parameters("contentTag".?, "peerUser".?, "from".?, "to".?, "limit".?) { (content, peer, from, to, limit) =>
                    completeResult(
                      service.transferRecordsJson(
                        content.flatMap(ByteVector.fromHex(_)),
                        peer.flatMap(ByteVector.fromHex(_)),
                        from.flatMap(_.toLongOption),
                        to.flatMap(_.toLongOption),
                        limit.flatMap(_.toIntOption).getOrElse(200)
                      )
                    )
                  }
                } ~
                  post {
                    entity(as[String]) { body =>
                      withObject(body) { json =>
                        val from = optional(json, "from")(long).toOption.flatten
                        val to   = optional(json, "to")(long).toOption.flatten
                        service.deleteTransferRecords(from, to)
                      }
                    }
                  }
              } ~
              path("summary") {
                get {
                  parameters("contentTag".?, "peerUser".?, "from".?, "to".?) { (content, peer, from, to) =>
                    completeResult(
                      service.transferSummaryJson(
                        content.flatMap(ByteVector.fromHex(_)),
                        peer.flatMap(ByteVector.fromHex(_)),
                        from.flatMap(_.toLongOption),
                        to.flatMap(_.toLongOption)
                      )
                    )
                  }
                }
              }
          }
      } ~
        pathEndOrSingleSlash {
          getFromResource("public/index.html")
        } ~
        getFromResourceDirectory("public")
    }

  private def eventFlow(hub: EventHub)(using materializer: Materializer): Flow[Message, Message, Any] =
    val (queue, source) = Source.queue[String](32, OverflowStrategy.dropHead).preMaterialize()
    hub.register(queue).foreach { id =>
      queue.watchCompletion().onComplete(_ => hub.unregister(id))(using materializer.executionContext)
    }
    queue.offer("""{"type":"state"}""")
    Flow.fromSinkAndSource(Sink.ignore, source.map(TextMessage.Strict.apply))

  private def withObject(body: String)(action: Value => IO[Either[ServiceError, Value]])(using IORuntime): Route =
    readObject(body) match
      case Left(error) => completeResult(IO.pure(Left(error)))
      case Right(json) => completeResult(action(json))

  private def liftEither(value: Either[ServiceError, IO[Either[ServiceError, Value]]]): IO[Either[ServiceError, Value]] =
    value match
      case Left(error) => IO.pure(Left(error))
      case Right(io)   => io

  private def readObject(body: String): Either[ServiceError, Value] =
    try Right(ujson.read(body))
    catch case NonFatal(_) => Left(ServiceError.BadRequest("json"))

  private def completeResult(result: IO[Either[ServiceError, Value]])(using IORuntime): Route =
    onComplete(result.unsafeToFuture()) {
      case Success(Right(value)) => completeJson(value)
      case Success(Left(error))  => completeError(errorStatus(error), error.code)
      case Failure(_)            => completeError(StatusCodes.InternalServerError, "internal")
    }

  private def completeJson(value: Value): Route =
    complete(
      HttpResponse(
        StatusCodes.OK,
        headers = List(RawHeader("Cache-Control", "no-store")),
        entity = HttpEntity(ContentTypes.`application/json`, ujson.write(value))
      )
    )

  private def completeError(status: StatusCode, code: String): Route =
    complete(
      HttpResponse(
        status,
        headers = List(RawHeader("Cache-Control", "no-store")),
        entity = HttpEntity(ContentTypes.`application/json`, ujson.write(ujson.Obj("error" -> code)))
      )
    )

  private def errorStatus(error: ServiceError): StatusCode =
    error match
      case ServiceError.Locked | ServiceError.UnlockFailed | ServiceError.SessionUnavailable => StatusCodes.Unauthorized
      case ServiceError.WeakPassphrase | ServiceError.BadRequest(_)                          => StatusCodes.BadRequest
      case ServiceError.SendRefused(_)                                                       => StatusCodes.Conflict
      case ServiceError.AlreadyUnlocked                                                      => StatusCodes.Conflict
      case ServiceError.Forbidden(_)                                                         => StatusCodes.Forbidden
      case ServiceError.NotFound                                                             => StatusCodes.NotFound
      case ServiceError.StoreFailed(_) | ServiceError.RuntimeFailed(_)                       => StatusCodes.InternalServerError

  private def member(json: Value, name: String): Either[ServiceError, yochat.core.Ed25519Public] =
    string(json, name)
      .flatMap(value => ByteVector.fromHex(value).toRight(ServiceError.BadRequest(name)))
      .flatMap(value => yochat.core.Ed25519Public.from(value).left.map(_ => ServiceError.BadRequest(name)))

  private def memberList(json: Value): Either[ServiceError, Vector[yochat.core.Ed25519Public]] =
    json.obj.get("members") match
      case None                   => Right(Vector.empty)
      case Some(ujson.Arr(items)) =>
        items.toVector.foldLeft[Either[ServiceError, Vector[yochat.core.Ed25519Public]]](Right(Vector.empty)) { (acc, item) =>
          acc.flatMap { values =>
            item match
              case ujson.Str(text) =>
                ByteVector
                  .fromHex(text)
                  .toRight(ServiceError.BadRequest("members"))
                  .flatMap(value => yochat.core.Ed25519Public.from(value).left.map(_ => ServiceError.BadRequest("members")))
                  .map(member => values :+ member)
              case _               => Left(ServiceError.BadRequest("members"))
          }
        }
      case _                      => Left(ServiceError.BadRequest("members"))

  private def seqList(json: Value): Either[ServiceError, Vector[Long]] =
    json.obj.get("seqs") match
      case Some(ujson.Arr(items)) =>
        items.toVector.foldLeft[Either[ServiceError, Vector[Long]]](Right(Vector.empty)) { (acc, item) =>
          acc.flatMap(values =>
            item match
              case ujson.Num(value) => Right(values :+ value.toLong)
              case _                => Left(ServiceError.BadRequest("seqs"))
          )
        }
      case _                      => Left(ServiceError.BadRequest("seqs"))

  private def id(value: String): Either[ServiceError, ByteVector] =
    ByteVector.fromHex(value) match
      case Some(bytes) if bytes.nonEmpty => Right(bytes)
      case _                             => Left(ServiceError.BadRequest("id"))

  private def required[A](json: Value, name: String)(read: (Value, String) => Either[ServiceError, A]): Either[ServiceError, A] =
    read(json, name)

  private def optional[A](json: Value, name: String)(read: (Value, String) => Either[ServiceError, A]): Either[ServiceError, Option[A]] =
    field(json, name) match
      case None | Some(ujson.Null) => Right(None)
      case Some(_)                 => read(json, name).map(Some(_))

  private def string(json: Value, name: String): Either[ServiceError, String] =
    field(json, name) match
      case Some(ujson.Str(value)) => Right(value)
      case _                      => Left(ServiceError.BadRequest(name))

  private def bool(json: Value, name: String): Either[ServiceError, Boolean] =
    field(json, name) match
      case Some(ujson.Bool(value)) => Right(value)
      case _                       => Left(ServiceError.BadRequest(name))

  private def long(json: Value, name: String): Either[ServiceError, Long] =
    field(json, name) match
      case Some(ujson.Num(value)) if value.isWhole => Right(value.toLong)
      case _                                       => Left(ServiceError.BadRequest(name))

  private def fileLong(json: Value, name: String): Either[ServiceError, Long] =
    field(json, name) match
      case Some(ujson.Num(value)) if value.isWhole => Right(value.toLong)
      case Some(ujson.Str(value))                  => value.toLongOption.toRight(ServiceError.BadRequest(name))
      case _                                       => Left(ServiceError.BadRequest(name))

  private def deletionRequest(json: Value, confirm: Boolean, service: AppService): IO[Either[ServiceError, Value]] =
    val all = optional(json, "all")(bool).map(_.getOrElse(false)).getOrElse(false)
    if all then
      if confirm then service.confirmCompanionDeletion(ByteVector.empty, ByteVector.empty, 0L, all = true)
      else service.dismissCompanionDeletion(ByteVector.empty, ByteVector.empty, 0L, all = true)
    else
      (string(json, "conversationId"), string(json, "devicePub"), long(json, "seq")) match
        case (Right(conversationRaw), Right(deviceRaw), Right(seq)) =>
          (ByteVector.fromHex(conversationRaw), ByteVector.fromHex(deviceRaw)) match
            case (Some(conversation), Some(device)) if conversation.size == 32L && device.size == 32L =>
              if confirm then service.confirmCompanionDeletion(conversation, device, seq, all = false)
              else service.dismissCompanionDeletion(conversation, device, seq, all = false)
            case _                                                                                    => IO.pure(Left(ServiceError.BadRequest("deletion-key")))
        case _                                                      => IO.pure(Left(ServiceError.BadRequest("deletion-key")))

  private def words(json: Value): Either[ServiceError, Vector[String]] =
    field(json, "words") match
      case Some(ujson.Arr(values)) if values.forall { case ujson.Str(_) => true; case _ => false } =>
        Right(values.toVector.collect { case ujson.Str(value) => value })
      case _                                                                                       => Left(ServiceError.BadRequest("words"))

  private def optionalField(json: Value, name: String): Option[String] =
    field(json, name) match
      case Some(ujson.Str(value)) => Some(value)
      case _                      => None

  private def field(json: Value, name: String): Option[Value] =
    json match
      case ujson.Obj(values) => values.collectFirst { case (key, value) if key == name => value }
      case _                 => None

object HttpApi:

  private val SecurityPolicy: String =
    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self' ws: wss:; font-src 'self'"

  def start(service: AppService, hub: EventHub, config: ServiceConfig)(using
    system: ActorSystem,
    materializer: Materializer,
    runtime: IORuntime
  ): IO[ServerBinding] =
    val api = new HttpApi
    IO.fromFuture(
      IO(
        Http()
          .newServerAt("127.0.0.1", config.port)
          .bind(api.routes(service, hub))
      )
    )
