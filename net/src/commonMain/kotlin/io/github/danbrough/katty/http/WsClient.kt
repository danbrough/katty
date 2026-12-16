package io.github.danbrough.katty.http

import io.github.danbrough.katty.ConnectionState
import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.logNet
import io.github.danbrough.katty.messages.BinaryCodec
import io.github.danbrough.katty.protocol.BackoffDelay
import io.ktor.network.selector.SelectorManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val log = logNet

class WsClient<T : Any>(
  url: String,
  val binaryCodec: BinaryCodec<T>,
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,

  // Outbound queue persists across reconnects
  private val outboundQueue: Channel<T> = Channel(Channel.BUFFERED),
  private val heartbeatInterval: Duration = 5.seconds,
  private val maxFrameSize: Int = 1024 * 1024, // 1MB cap against malformed packets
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
    onSession: suspend KattySession<T>.() -> Unit = {}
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
          //       val socket = aSocket(selectorManager).tcp().connect(host, port, connectOptions)
          backoff.reset()
          _state.value = ConnectionState.Connected

///          runClientSession(socket, onSession)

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

  override fun close() {

  }
}