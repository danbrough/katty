package io.github.danbrough.katty.server

import io.github.danbrough.katty.isSingleRun
import io.github.danbrough.katty.kattyCommandContextDefault
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.ResultMessage
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.forwardedheaders.ForwardedHeaders
import io.ktor.server.routing.IgnoreTrailingSlash
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

private val log = logServer


typealias KattyServerProtocol = suspend WebSocketServerSession.(server: KattyServer, message: KattyMessage, isFirst: Boolean) -> Unit

open class KattyServer(
  val binaryFormat: BinaryFormat, override val key: CoroutineContext.Key<*> = KattyServer
) : CoroutineContext.Element, AutoCloseable {

  companion object : CoroutineContext.Key<KattyServer> {
    const val DEFAULT_WEBSOCKET_PATH = "/ws"
    const val DEFAULT_WEBSERVER_PORT = 8080

    operator fun invoke(
      binaryFormat: BinaryFormat,
      key: CoroutineContext.Key<*> = KattyServer,
      config: KattyServer.() -> Unit
    ): KattyServer = KattyServer(binaryFormat, key).apply(config)
  }


  var port: Int = DEFAULT_WEBSERVER_PORT
  var bindAddress: String = "127.0.0.1"

  var wsPath: String? = DEFAULT_WEBSOCKET_PATH
  var engineFactory: ApplicationEngineFactory<*, *> = CIO
  var engineConfiguration: ApplicationEngine.Configuration.() -> Unit = {}

  protected var kattyModule: suspend Application.() -> Unit =
    { kattyDefaultModule(this@KattyServer) }

  var protocol: KattyServerProtocol = { server, message, isFirst ->
    log.trace { "received message: $message isFirst: $isFirst .. sending success" }
    sendKattyMessage(binaryFormat, ResultMessage(true, "thanks for $message"))
  }
  private lateinit var engine: EmbeddedServer<*, *>


  open fun kattyModule(block: suspend Application.() -> Unit) {
    kattyModule = block
  }

  protected open fun configureEngine(configuration: ApplicationEngine.Configuration): Unit =
    configuration.run {
      if (this is CIOApplicationEngine.Configuration) {
        reuseAddress = true
      }

      connector {
        host = this@KattyServer.bindAddress
        port = this@KattyServer.port
      }

      engineConfiguration()
    }


  open suspend fun start() {
    val singleRun = isSingleRun()
    log.trace { "KattyServer::start() singleRun:$singleRun commandContext: ${kattyCommandContextDefault()}" }


    engine = embeddedServer(factory = engineFactory, rootConfig = serverConfig {
      //TODO FIX THIS
      log.warn { "fix embeddedServer call" }
      //parentCoroutineContext = this@KattyServerOld.parentContext
      module {
        module(this)
      }
    }, configure = {
      configureEngine(this)
    })

    engine.startSuspend(wait = singleRun)
  }

  protected open suspend fun module(application: Application): Unit = application.run {

    install(IgnoreTrailingSlash)

    install(ForwardedHeaders)/*  install(XForwardedHeaders) {
          // Use the first proxy IP in the X-Forwarded-For chain
          useFirstProxy()
        }*/

    if (wsPath != null) {
      install(WebSockets) {
        pingPeriod = 15.seconds
        timeout = 15.seconds
        maxFrameSize = Long.MAX_VALUE
        masking = false
      }
    }

    kattyModule()
  }

  override fun close() {
    log.info { "KattyServer::close() .. stopping engine .." }
    if (::engine.isInitialized) engine.stop()
  }
}


fun Application.kattyDefaultModule(server: KattyServer) = routing {

  if (server.wsPath != null) {
    webSocket(server.wsPath) {
      var isFirst = true
      for (frame in incoming) {
        when (frame) {
          is Frame.Binary -> {
            val message = frame.readKattyMessage(server.binaryFormat)
            server.protocol(this, server, message, isFirst)
            isFirst = false
          }

          is Frame.Text -> {
            log.warn { "Unexpected Frame.Text: $frame" }
          }

          else -> { //ping,pong,close ..
            log.trace { "received: $frame" }
          }
        }
      }
    }
  }
}

fun Frame.readKattyMessage(format: BinaryFormat): KattyMessage =
  format.decodeFromByteArray<KattyMessage>((this as Frame.Binary).readBytes())

suspend fun WebSocketServerSession.sendKattyMessage(
  format: BinaryFormat, message: KattyMessage
) = send(Frame.Binary(fin = true, format.encodeToByteArray(message)))
