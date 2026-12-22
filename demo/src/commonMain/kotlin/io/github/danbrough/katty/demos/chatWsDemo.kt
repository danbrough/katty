package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.client.KattyWsClient
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.ResultMessage
import io.github.danbrough.katty.messages.toCodec
import io.github.danbrough.katty.server.KattyWebServer
import io.github.danbrough.katty.server.kattyAuthenticate
import io.github.danbrough.katty.server.kattyBasicAuth
import io.github.danbrough.katty.server.wsHandler
import io.github.danbrough.katty.shellContext
import io.github.danbrough.katty.shellContextScope
import io.ktor.client.request.basicAuth
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo

class ChatDemoWs(override val key: CoroutineContext.Key<*> = ChatDemoWs) : CoroutineContext.Element,
  AutoCloseable {
  companion object : CoroutineContext.Key<ChatDemoWs> {
    const val USERNAME = "admin"
    const val PASSWORD = "admin"
  }

  var client: KattyWsClient? = null

  suspend fun connect(
    url: String, sessionHandler: suspend KattySession<KattyMessage>.() -> Unit
  ) {
    log.debug { "ChatDemoWs::connect: $url" }
    client?.also {
      it.close()
      client = null
    }
    client =
      KattyWsClient(
        url, cbor.toCodec(), scope = shellContextScope(),
        requestBuilder = {
          basicAuth(USERNAME, PASSWORD)
        }).also {
        it.start(sessionHandler)
      }
  }

  var server: KattyWebServer<KattyMessage>? = null

  suspend fun bind(
    context: KattyCommandContext<List<String>>, host: String, port: Int
  ) {
    server?.also {
      it.close()
      server = null
    }


    server = KattyWebServer(cbor.toCodec<KattyMessage>()) {

      this.bindAddress = host
      this.port = port


      kattyModule {
        context.info("setting up basic auth with username/password \"admin\",\"admin\"")
        context.info("\"curl -u admin:admin http://localhost:8080\" to test http get")
        kattyBasicAuth(
          users = mapOf(USERNAME to PASSWORD)
        )

        routing {
          kattyAuthenticate {
            log.trace { "setting up routing ..." }
            get("/") {
              log.trace { "get /" }
              call.respondText {
                """
                The time is ${
                  Clock.System.now().toLocalDateTime(TimeZoneContext.System.currentTimeZone())
                }

              """.trimIndent()
              }
            }

            wsHandler(this@KattyWebServer)
          }
        }
      }

    }.also {
      it.start()
    }

  }

  fun stop() {
    client?.close() ?: server?.close()
  }

  suspend fun send(message: String) {
    client?.also { chatClient ->
      val msg = ResultMessage(true, message)
      log.trace { "ChatWsDemo::sending ... $msg" }
      chatClient.send(ResultMessage(true, message))
      log.trace { "ChatWsDemo::queued $msg" }
      return
    }

    if (server != null) {
      server?.sessions?.value?.forEach {
        it.outgoing.send(ResultMessage(true, "SERVER SAYS:$message"))
      }
    } else log.warn { "neither client nor server connected" }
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
  private var count = 1
  override suspend fun invoke(context: KattyCommandContext<List<String>>) = context.run {

    val action = input.getOrNull(1) ?: error("No action specified")
    val demo = shellContext(ChatDemoWs, ::ChatDemoWs)
    when (action) {

      "bind" -> {
        val bindAddress = input.getOrNull(2) ?: "localhost"
        val port = input.getOrNull(3)?.toInt() ?: 8080
        demo.bind(context, bindAddress, port)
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
        if (demo.client?.isConnected != true) {
          warn("not connected")
        }
        val message = input.getOrNull(2) ?: "The date is ${
          Clock.System.now().toLocalDateTime(TimeZoneContext.System.currentTimeZone())
        }: count: ${count++}"
        demo.send(message)
      }

      "stop" -> demo.stop()
    }
  }

}