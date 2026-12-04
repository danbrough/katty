package io.github.danbrough.katty.server

import io.github.danbrough.katty.isSingleRun
import io.github.danbrough.katty.kattyCommandContextDefault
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
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import org.danbrough.klog.logger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

private val log = logger("KATTY_SERVER")


open class KattyServer(
  override val key: CoroutineContext.Key<*> = KattyServer
) : CoroutineContext.Element, AutoCloseable {

  var port: Int = DEFAULT_WEBSERVER_PORT
  var bindAddress: String = "127.0.0.1"
  var path: String = DEFAULT_WEBSOCKET_PATH
  var engineFactory: ApplicationEngineFactory<*, *> = CIO
  var engineConfiguration: ApplicationEngine.Configuration.() -> Unit = {}
  var applicationConfiguration: suspend Application.(KattyServer) -> Unit = {}
  private lateinit var engine: EmbeddedServer<*, *>

  companion object : CoroutineContext.Key<KattyServer> {
    const val DEFAULT_WEBSOCKET_PATH = "/ws"
    const val DEFAULT_WEBSERVER_PORT = 8080

    operator fun invoke(
      key: CoroutineContext.Key<*> = KattyServer, config: KattyServer.() -> Unit
    ): KattyServer = KattyServer(key).apply(config)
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
      //parentCoroutineContext = this@KattyServerOld.parentContext TODO
      module {
        configureApplication(this)
      }
    }, configure = {
      this@KattyServer.configureEngine(this)
    })

    engine.startSuspend(wait = singleRun)
  }

  protected open suspend fun configureApplication(application: Application): Unit =
    application.run {

      install(IgnoreTrailingSlash)

      install(ForwardedHeaders)/*  install(XForwardedHeaders) {
          // Use the first proxy IP in the X-Forwarded-For chain
          useFirstProxy()
        }*/

      install(WebSockets) {
        pingPeriod = 15.seconds
        timeout = 15.seconds
        maxFrameSize = Long.MAX_VALUE
        masking = false
      }

      applicationConfiguration(this@KattyServer)
    }


  override fun close() {
    log.info { "KattyServer::close() .. stopping engine .." }
    if (::engine.isInitialized) engine.stop()
  }
}


