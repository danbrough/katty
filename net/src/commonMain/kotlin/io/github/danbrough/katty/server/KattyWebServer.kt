package io.github.danbrough.katty.server

import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.isSingleRun
import io.github.danbrough.katty.kattyCommandContextDefault
import io.github.danbrough.katty.messages.BinaryCodec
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
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

private val log = logServer


open class KattyWebServer<T>(
  val binaryCodec: BinaryCodec<T>, override val key: CoroutineContext.Key<*> = KattyWebServer
) : CoroutineContext.Element, AutoCloseable {

  companion object : CoroutineContext.Key<KattyWebServer<*>> {
    const val DEFAULT_WEBSOCKET_PATH = "/ws"
    const val DEFAULT_WEBSERVER_PORT = 8080

    operator fun <T> invoke(
      binaryCodec: BinaryCodec<T>,
      key: CoroutineContext.Key<*> = KattyWebServer,
      config: KattyWebServer<T>.() -> Unit
    ): KattyWebServer<T> = KattyWebServer(binaryCodec, key).apply(config)
  }


  var port: Int = DEFAULT_WEBSERVER_PORT
  var bindAddress: String = "127.0.0.1"

  var wsPath: String? = DEFAULT_WEBSOCKET_PATH
  var engineFactory: ApplicationEngineFactory<*, *> = CIO
  var engineConfiguration: ApplicationEngine.Configuration.() -> Unit = {}

  protected var kattyModule: suspend Application.(KattyWebServer<T>) -> Unit =
    Application::defaultWsModule

  private lateinit var engine: EmbeddedServer<*, *>

  private val _sessions = MutableStateFlow<Set<KattySession<T>>>(emptySet())
  val sessions: StateFlow<Set<KattySession<T>>> = _sessions.asStateFlow()

  suspend fun sessionAdd(session: KattySession<T>) = _sessions.update { it + session }
  suspend fun sessionRemove(session: KattySession<T>) = _sessions.update { it - session }
  var wsSession: suspend KattySession<T>.(DefaultWebSocketSession) -> Unit = {
    for (msg in incoming) {
      log.info { "read: $msg" }
    }
  }

  fun wsSession(block: suspend KattySession<T>.(DefaultWebSocketSession) -> Unit) {
    this.wsSession = block
  }

  open fun kattyModule(block: suspend Application.(KattyWebServer<T>) -> Unit) {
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

    this.defaultWsModule(this@KattyWebServer)
  }

  override fun close() {
    log.info { "KattyWebServer::close() .. stopping engine .." }
    if (::engine.isInitialized) engine.stop()
    _sessions.value = emptySet()
  }
}

fun <T> Application.defaultWsModule(server: KattyWebServer<T>) {
  routing {
    val path = server.wsPath ?: run {
      log.warn { "wsPath not set .. websockets support disabled" }
      return@routing
    }


    log.trace { "kattyDefaultModule::setting up websocket at $path" }
    webSocket(path) {

      val incomingChannel = Channel<T>(
        capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
      )
      val outgoingChannel = Channel<T>(
        capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
      )

      val session = KattySession(incomingChannel, outgoingChannel) {
        cancel("Session closed")
      }

      server.sessionAdd(session)

      //val point = call.request.origin // or call.request.local for direct socket IP

      /*      // 1. Ktor SocketAddress (multiplatform)
            val ktorSocketAddress: SocketAddress =
              InetSocketAddress(point.remoteAddress, point.remotePort)*/


      launch {
        incoming.consumeAsFlow().filterIsInstance<Frame.Binary>().collect {
          incomingChannel.send(it.readMessage(server.binaryCodec))
        }
      }
      launch {
        outgoingChannel.consumeAsFlow().collect {
          sendMessage(server.binaryCodec, it)

        }
      }
      try {
        server.wsSession.invoke(session, this)
      } catch (err: Exception) {
        if (err is CancellationException) {
          ensureActive()
        }
        log.error { "error in websocket: ${err.message}" }
      } finally {
        incomingChannel.close()
        outgoingChannel.close()
        server.sessionRemove(session)
      }
    }
  }
}


fun <T> Frame.Binary.readMessage(codec: BinaryCodec<T>): T =
  codec.decode(readBytes())


suspend fun <T> WebSocketServerSession.sendMessage(
  codec: BinaryCodec<T>, message: T
) = send(Frame.Binary(fin = true, codec.encode(message)))
