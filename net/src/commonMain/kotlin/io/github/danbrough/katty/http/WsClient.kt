package io.github.danbrough.katty.http

import io.github.danbrough.katty.ConnectionState
import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.logNet
import io.github.danbrough.katty.messages.BinaryCodec
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.protocol.BackoffDelay
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.network.selector.SelectorManager
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

private val log = logNet

typealias KattyWsClient = WsClient<KattyMessage>

class WsClient<T : Any>(
  url: String,
  val binaryCodec: BinaryCodec<T>,
  val httpClient: HttpClient = defaultHttpClient,
  val requestBuilder: HttpRequestBuilder.() -> Unit = {},
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  // Outbound queue persists across reconnects
  private val outboundQueue: Channel<T> = Channel(Channel.BUFFERED),
) : AutoCloseable {

  val wsUrl = url.replaceFirst("https", "wss").replaceFirst("http", "ws")

  private val selectorManager = SelectorManager(dispatcher)
  private var connectionJob: Job? = null

  // Holds a failed in-flight message so it is retried on the next connection
  @Volatile
  private var pendingRetry: T? = null

  private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
  val state: StateFlow<ConnectionState> = _state.asStateFlow()

  val isConnected: Boolean
    get() = _state.value is ConnectionState.Connected

  /** Queues a message to be sent. Suspends if the buffer is full; survives reconnects. */
  suspend fun send(msg: T) {
    outboundQueue.send(msg)
  }

  /** Starts the connection loop in the background. */
  fun start(
    onSession: suspend KattySession<T>.() -> Unit
  ) {
    connectionJob?.cancel()
    connectionJob = scope.launch(dispatcher) {
      val backoff = BackoffDelay()
      while (isActive) {
        _state.value = if (_state.value is ConnectionState.Disconnected) {
          ConnectionState.Connecting
        } else {
          ConnectionState.Reconnecting(null)
        }
        try {
          httpClient.webSocket(wsUrl, requestBuilder) {
            backoff.reset()
            _state.value = ConnectionState.Connected
            runClientSession(this, onSession)
          }

          log.info { "WsClient $wsUrl session finished, reconnecting..." }
          _state.value = ConnectionState.Reconnecting(null)
        } catch (err: Throwable) {
          if (!scope.isActive) throw err
          val cause = if (err is CancellationException) null else err
          log.info { "WsClient ($wsUrl) disconnected: ${cause?.message ?: "EOF"}" }
          _state.value = ConnectionState.Reconnecting(cause)
        }

        if (isActive) {
          backoff.delay()
        }
      }
      _state.value = ConnectionState.Disconnected
    }
  }

  private suspend fun runClientSession(
    wsSession: DefaultClientWebSocketSession, onSession: suspend KattySession<T>.() -> Unit
  ) = wsSession.run {

    // Write any failed message and then continue with the outboundQueue
    launch {
      try {
        while (isActive) {
          val msg = pendingRetry ?: outboundQueue.receive()
          pendingRetry = msg // Mark in-flight before writing
          send(Frame.Binary(fin = true, data = binaryCodec.encode(msg)))
          log.trace { "WsClient::sent $msg" }
          pendingRetry = null // Successfully flushed to OS socket
        }
      } catch (e: Throwable) {
        if (e !is CancellationException) log.debug { "Writer disconnected: ${e.message}" }
      } finally {
        coroutineContext.cancelChildren()
      }
    }

    val incomingQueue: ReceiveChannel<T> = produce {
      for (frame in incoming) {
        if (frame is Frame.Binary) {
          send(binaryCodec.decode(frame.readBytes()))
        }
      }
    }

    try {
      KattySession(
        incomingQueue,
        outboundQueue,

        onClose = { cancel("Session closed") }).onSession()
    } catch (e: Throwable) {
      if (e !is CancellationException) log.debug { "Session handler error: ${e.message}" }
    } finally {
      coroutineContext.cancelChildren()
    }

    //val session = KattySession<T>(){ cancel("Session closed")}
    //onSession(session)
  }


  override fun close() {
    log.info { "WsClient::close()" }
    connectionJob?.cancel(CancellationException("Client closed"))
    connectionJob = null
    outboundQueue.close()
    selectorManager.close()
    _state.value = ConnectionState.Disconnected
  }
}