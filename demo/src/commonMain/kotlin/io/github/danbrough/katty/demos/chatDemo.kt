package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.KattyProtocol
import io.github.danbrough.katty.KattySocket
import io.github.danbrough.katty.bind
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.connectTCP
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.ResultMessage
import io.github.danbrough.katty.shellContext
import io.github.danbrough.katty.shellContextRegisterProvider
import io.github.danbrough.katty.withSingleDispatcher
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo

object SocketKey : CoroutineContext.Key<KattySocket<KattyMessage>>

val ChatDemoCommand = "chat" to object : BasicCommand(
  "chat ((server|client) start address port) | message [text])"
) {

  override suspend fun initialize() {
    shellContextRegisterProvider(SocketKey) {
      KattySocket {
      }
    }
  }

  override suspend fun invoke(context: KattyCommandContext<List<String>>) {
    context.run {
      val action = input.getOrNull(1) ?: error("no action specified")
      val socket = shellContext(SocketKey)

      info("chat: action:$action socket:$socket")
      when (action) {
        "connect" -> {
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          val protocol = KattyProtocol<KattyMessage>(cbor)
          socket.connectTCP(protocol, host, port)
        }

        "bind" -> {
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          socket.bind<KattyMessage>(host, port) {
            KattyProtocol(cbor) {
              for (msg in incoming) {
                withSingleDispatcher {
                  socket.protocols.filter { it != this@KattyProtocol }.forEach {
                    it.outgoing.send(msg)
                  }
                }
              }
            }
          }
        }

        "send" -> {
          val message = input.getOrNull(2) ?: "Hello from here at ${
            Clock.System.now().toLocalDateTime(
              TimeZone.currentSystemDefault()
            )
          }"

          socket.withSingleDispatcher {
            socket.protocols.first().outgoing.send(ResultMessage(true, message))
          }
        }
      }
    }
  }
}


