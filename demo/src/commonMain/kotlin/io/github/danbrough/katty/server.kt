package io.github.danbrough.katty

import io.github.danbrough.katty.server.KattyWebServer
import io.github.danbrough.katty.server.kattyDefaultModule
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

private val log = logDemo


fun demoServerCommand() = shellContextCommand("server", KattyWebServer, "server [start|remove]") {
  val cmdContext = kattyCommandContextDefault()
  log.warn { "KattyServer::commandContext: $cmdContext" }


  KattyWebServer(cbor) {
    kattyModule {
      routing {
        get("/") {
          call.respondText {
            """
            Welcome to the demo server at ${
              Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
            }
            thread: ${KattyUtils.threadName()} coroutineName: ${currentCoroutineContext()[CoroutineName]}
            shellContext: ${shellContextOrNull()}
            terminal: ${kattyShellOrNull()}
            message: ${currentCoroutineContext()[Message]}
            
          """.trimIndent()
          }
        }
      }

      kattyDefaultModule(this@KattyWebServer)
    }
  }.apply {
    start()
  }
}

