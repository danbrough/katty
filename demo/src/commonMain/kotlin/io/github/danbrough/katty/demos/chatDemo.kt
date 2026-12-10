package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.TcpSocket
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.messages.ResultMessage
import io.github.danbrough.katty.protocol.KattyProtocol
import io.github.danbrough.katty.shellContext
import io.github.danbrough.katty.shellContextAdd
import io.github.danbrough.katty.shellContextRegisterProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.BinaryFormat
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo


val ChatDemoCommand = "chat" to object : BasicCommand(
  "chat ((server|client) start address port) | message [text])"
) {

  override suspend fun initialize() {
    shellContextRegisterProvider(ChatClient) {
      ChatClient(shellContext().scope, cbor)
    }
  }

  override suspend fun invoke(context: KattyCommandContext<List<String>>) {
    context.run {
      val action = input.getOrNull(1) ?: error("no action specified")
      val client = shellContext(ChatClient)

      info("chat: action:$action client:$client")
      when (action) {
        "connect" -> {
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          val protocol = client.connect(host, port) {
            for (msg in incoming) {
              info("received msg: $msg")
            }
          }
          shellContextAdd(protocol)
        }

        "bind" -> {
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          client.bind(host, port) {
            KattyProtocol {
              log.trace { "starting protocol run method .." }
              for (msg in incoming) {
                info("RECEIVED: $msg on thread: ${KattyUtils.threadName()}")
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
          val protocol = shellContext(KattyProtocol)
          info("sending message [$message] via protocol: $protocol")
          protocol.outgoing.send(ResultMessage(true, message))
        }
      }
    }
  }
}

class ChatClient(
  scope: CoroutineScope, binaryFormat: BinaryFormat
) : TcpSocket(scope, binaryFormat), CoroutineContext.Element {
  companion object : CoroutineContext.Key<ChatClient>

  override val key: CoroutineContext.Key<*> = ChatClient

  override fun close() {
    log.warn { "ChatClient::close()" }
  }
}

