package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.server.KattyWebServer
import io.github.danbrough.katty.server.kattyDefaultModule
import io.github.danbrough.katty.shellContext
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

private val log = logDemo

@Suppress("ClassName")
private object KEY_WS_SERVER : CoroutineContext.Key<KattyWebServer>

val ChatWsDemoCommand = "wschat" to object : BasicCommand(
  "wschat ((server|client) start address port) | message [text])"
) {


  override suspend fun invoke(context: KattyCommandContext<List<String>>) {
    val server = shellContext(KEY_WS_SERVER) {
      KattyWebServer(cbor) {
        bindAddress = context.input.getOrNull(2) ?: "localhost"
        port = context.input.getOrNull(2)?.toInt() ?: 8080
        kattyModule {
          kattyDefaultModule(this@KattyWebServer)
          routing {
            get("/") {
              call.respondText {
                """       
                  The time is ${Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())}
                  
                """.trimIndent()
              }
            }
          }
        }
        wsProtocol {
          log.trace { "received: $it" }

        }
      }
    }

    val action = context.input.getOrNull(1) ?: error("No action specified")


    when (action) {

      "bind" -> {
        server.start()
      }

      "connect" -> {

      }
    }
  }

}