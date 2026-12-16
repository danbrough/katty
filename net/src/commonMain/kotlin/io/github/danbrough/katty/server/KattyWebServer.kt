package io.github.danbrough.katty.server

import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.isSingleRun
import io.github.danbrough.katty.kattyCommandContextDefault
import io.github.danbrough.katty.messages.KattyMessage
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.SocketAddress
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
import io.ktor.server.plugins.origin
import io.ktor.server.routing.IgnoreTrailingSlash
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

private val log = logServer


open class KattyWebServer(
  val binaryFormat: BinaryFormat, override val key: CoroutineContext.Key<*> = KattyWebServer
) : CoroutineContext.Element, AutoCloseable {

  companion object : CoroutineContext.Key<KattyWebServer> {
    const val DEFAULT_WEBSOCKET_PATH = "/ws"
    const val DEFAULT_WEBSERVER_PORT = 8080

    operator fun invoke(
      binaryFormat: BinaryFormat,
      key: CoroutineContext.Key<*> = KattyWebServer,
      config: KattyWebServer.() -> Unit
    ): KattyWebServer = KattyWebServer(binaryFormat, key).apply(config)
  }


  var port: Int = DEFAULT_WEBSERVER_PORT
  var bindAddress: String = "127.0.0.1"

  var wsPath: String? = DEFAULT_WEBSOCKET_PATH
  var engineFactory: ApplicationEngineFactory<*, *> = CIO
  var engineConfiguration: ApplicationEngine.Configuration.() -> Unit = {}

  protected var kattyModule: suspend Application.() -> Unit =
    { kattyDefaultModule(this@KattyWebServer) }

  private lateinit var engine: EmbeddedServer<*, *>


  var wsSession: suspend KattySession<KattyMessage>.(DefaultWebSocketSession) -> Unit = {
    for (msg in incoming) {
      log.info { "read: $msg" }
    }
  }

  fun wsSession(block: suspend KattySession<KattyMessage>.(DefaultWebSocketSession) -> Unit) {
    this.wsSession = block
  }

  open fun kattyModule(block: suspend Application.() -> Unit) {
    kattyModule = block
  }

  protected open fun configureEngine(configuration: ApplicationEngine.Configuration): Unit =
    configuration.run {
      if (this is CIOApplicationEngine.Configuration) {
        reuseAddress = true
      }

      connector {
        host = this@KattyWebServer.bindAddress
        port = this@KattyWebServer.port
      }

      engineConfiguration()
    }


  open suspend fun start() {
    val singleRun = isSingleRun()
    log.trace { "KattyWebServer::start() singleRun:$singleRun commandContext: ${kattyCommandContextDefault()}" }


    engine = embeddedServer(factory = engineFactory, rootConfig = serverConfig {
      //TODO FIX THIS
      log.warn { "fix embeddedServer call" }
      //parentCoroutineContext = this@KattyWebServerOld.parentContext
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
    log.info { "KattyWebServer::close() .. stopping engine .." }
    if (::engine.isInitialized) engine.stop()
  }
}


fun Application.kattyDefaultModule(server: KattyWebServer) = routing {
  if (server.wsPath != null) {
    webSocket(server.wsPath) {
      
      val incomingChannel = Channel<KattyMessage>(
        capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
      )
      val outgoingChannel = Channel<KattyMessage>(
        capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
      )
      val point = call.request.origin // or call.request.local for direct socket IP

      // 1. Ktor SocketAddress (multiplatform)
      val ktorSocketAddress: SocketAddress =
        InetSocketAddress(point.remoteAddress, point.remotePort)

      val protocol = KattySession(incomingChannel, outgoingChannel, ktorSocketAddress) {
        cancel("Session closed")
      }
      launch {
        incoming.consumeAsFlow().filterIsInstance<Frame.Binary>().collect {
          incomingChannel.send(it.readKattyMessage(server.binaryFormat))
        }
      }
      launch {
        outgoingChannel.consumeAsFlow().collect {
          sendKattyMessage(server.binaryFormat, it)
        }
      }
      runCatching {
        server.wsSession.invoke(protocol, this)
      }.exceptionOrNull().also { err ->
        if (err != null) log.error { "error in websocket: ${err.message}" }
      }
    }
  }
}

fun Frame.readKattyMessage(format: BinaryFormat): KattyMessage =
  format.decodeFromByteArray<KattyMessage>((this as Frame.Binary).readBytes())

suspend fun WebSocketServerSession.sendKattyMessage(
  format: BinaryFormat, message: KattyMessage
) = send(Frame.Binary(fin = true, format.encodeToByteArray(message)))


