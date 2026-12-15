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
import kotlinx.coroutines.channels.Channel
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo

object SocketKey : CoroutineContext.Key<KattySocket>

val ChatDemoCommand = "chat" to object : BasicCommand(
  "chat ((server|client) start address port) | message [text])"
) {

  override suspend fun initialize() {
    shellContextRegisterProvider(SocketKey) {
      KattySocket(cbor) {}
    }
  }

  override suspend fun invoke(context: KattyCommandContext<List<String>>) {
    context.run {
      val action = input.getOrNull(1) ?: error("no action specified")
      val socket: KattySocket = shellContext(SocketKey)

      info("chat: action:$action socket:$socket")
      when (action) {
        "connect" -> {
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          socket.connectTCP<KattyMessage>(
            host, port, cbor, incomingChannel = Channel(10), outgoingChannel = Channel(10)
          ) {
            for (msg in incoming) {
              info("received: $msg")
            }
          }
        }

        "bind" -> {
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          socket.bind<KattyMessage>(
            host,
            port,
          ) {
            for (msg in incoming) {
              info("received message:$msg")
              this.withSingleDispatcher {
                socket.protocols.filterIsInstance<KattyProtocol<KattyMessage>>()
                  .filterNot { it == this@bind }.forEach {
                    it.outgoing.send(msg)
                  }
              }
              info("finished with incoming message")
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
            socket.protocols.filterIsInstance<KattyProtocol<KattyMessage>>().first().outgoing.send(
              ResultMessage(true, message)
            )
          }
        }
      }
    }
  }
}


