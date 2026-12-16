package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.ResultMessage
import io.github.danbrough.katty.messages.toCodec
import io.github.danbrough.katty.shellContext
import io.github.danbrough.katty.shellContextRegisterProvider
import io.github.danbrough.katty.shellContextScope
import io.github.danbrough.katty.tcp.KattyTCPClient
import io.github.danbrough.katty.tcp.KattyTCPServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo


class ChatDemo(override val key: CoroutineContext.Key<*> = ChatDemo) : CoroutineContext.Element,
  AutoCloseable {
  companion object : CoroutineContext.Key<ChatDemo>

  var client: KattyTCPClient<KattyMessage>? = null

  suspend fun connect(
    host: String, port: Int, sessionHandler: suspend KattySession<KattyMessage>.() -> Unit
  ) {
    log.debug { "connect: $host:$port" }
    client?.also {
      it.close()
      client = null
    }
    client = KattyTCPClient<KattyMessage>(host, port, cbor.toCodec(), shellContext().scope).apply {
      start(onSession = sessionHandler)
    }
  }

  var server: KattyTCPServer<KattyMessage>? = null

  suspend fun bind(
    host: String, port: Int, sessionHandler: suspend KattySession<KattyMessage>.() -> Unit
  ) {
    server?.also {
      it.close()
      server = null
    }
    server = KattyTCPServer<KattyMessage>(host, port, cbor.toCodec(), shellContextScope()).apply {
      start(onClientConnected = sessionHandler)
    }
    currentCoroutineContext()[Job]?.join()
  }

  suspend fun send(message: String) {
    client?.also { chatClient ->
      chatClient.send(ResultMessage(true, message))
    } ?: server?.also { chatServer ->
      chatServer.broadcast(ResultMessage(true, "Server says: $message"))
    }
  }

  override fun close() {
    log.info { "ChatDemo::close()" }
    client?.also {
      it.close()
      client = null
    }
    server?.also {
      it.close()
      server = null
    }
  }
}

val ChatDemoCommand = "chat" to object : BasicCommand(
  "chat ((connect address port) | (bind address port) | send [text] | close )"
) {

  override suspend fun initialize() {
    shellContextRegisterProvider(ChatDemo) {
      ChatDemo()
    }
  }

  override suspend fun invoke(context: KattyCommandContext<List<String>>) {
    val demo = shellContext(ChatDemo)
    context.run {
      val action = input.getOrNull(1) ?: error("no action specified")
      //val socket: KattySocket = shellContext(SocketKey)
      val host = input.getOrNull(2) ?: "localhost"
      val port = input.getOrNull(3)?.toInt() ?: 8888
      info("chat: action:$action")
      when (action) {
        "connect" -> {
          demo.connect(host, port) {
            try {
              for (msg in incoming) {
                info("received: $msg")
              }
            } catch (e: Exception) {
              log.error { "connect session finished: $e" }
            } finally {
              log.error { "connect session finished" }
            }
          }
        }

        "close" -> demo.close()

        "bind" -> {
          demo.bind(host, port) {
            try {
              for (msg in incoming) {
                info("received: $msg from $remoteAddress")
              }
            } catch (e: Exception) {
              log.error { "bind session finished: $e" }
            }
          }
        }

        "send" -> {
          val message = input.getOrNull(2) ?: "Hello from here at ${
            Clock.System.now().toLocalDateTime(
              TimeZone.currentSystemDefault()
            )
          }"

          demo.send(message)
        }
      }
    }
  }
}


