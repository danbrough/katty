package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.http.WsClient
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.ResultMessage
import io.github.danbrough.katty.messages.toCodec
import io.github.danbrough.katty.server.KattyWebServer
import io.github.danbrough.katty.server.kattyDefaultModule
import io.github.danbrough.katty.shellContext
import io.github.danbrough.katty.shellContextScope
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo

class ChatDemoWs(override val key: CoroutineContext.Key<*> = ChatDemoWs) : CoroutineContext.Element,
  AutoCloseable {
  companion object : CoroutineContext.Key<ChatDemoWs>

  var client: WsClient<KattyMessage>? = null

  suspend fun connect(
    url: String, sessionHandler: suspend KattySession<KattyMessage>.() -> Unit
  ) {
    log.debug { "ChatDemoWs::connect: $url" }
    client?.also {
      it.close()
      client = null
    }
    client = WsClient<KattyMessage>(url, cbor.toCodec(), scope = shellContextScope()).also {
      it.start(sessionHandler)
    }
  }

  var server: KattyWebServer? = null

  suspend fun bind(
    host: String, port: Int
  ) {
    server?.also {
      it.close()
      server = null
    }

    server = KattyWebServer(cbor) {
      this.bindAddress = host
      this.port = port
      kattyModule {
        routing {
          get("/") {
            call.respondText {
              """
                        The time is ${
                Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
              }

                      """.trimIndent()
            }
          }
        }
        kattyDefaultModule(this@KattyWebServer)
      }


    }.also {
      it.start()
    }

    currentCoroutineContext()[Job]?.join()
  }

  suspend fun send(message: String) {
    client?.also { chatClient ->
      chatClient.send(ResultMessage(true, message))
    } ?: error("ChatDemoWs::client not connected")
  }

  override fun close() {
    log.info { "ChatDemoWs::close()" }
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


val ChatWsDemoCommand = "chatws" to object : BasicCommand(
  "chatws ( bind | connect (host port)  | send [text])"
) {

  override suspend fun invoke(context: KattyCommandContext<List<String>>) = context.run {

    val action = input.getOrNull(1) ?: error("No action specified")
    val demo = shellContext(ChatDemoWs, ::ChatDemoWs)
    when (action) {

      "bind" -> {
        val bindAddress = input.getOrNull(2) ?: "localhost"
        val port = input.getOrNull(3)?.toInt() ?: 8080
        demo.bind(bindAddress, port)
      }

      "connect" -> {
        val wsUrl = input.getOrNull(2) ?: "http://localhost:8080/ws"
        muted("connecting to $wsUrl..")
        demo.connect(wsUrl) {
          for (msg in incoming) {
            info("received: $msg")
          }
        }
      }

      "send" -> {
        val message = input.getOrNull(2) ?: "The date is ${
          Clock.System.now().toLocalDateTime(
            TimeZone.currentSystemDefault()
          )
        }"
        demo.send(message)
      }
    }
  }

}