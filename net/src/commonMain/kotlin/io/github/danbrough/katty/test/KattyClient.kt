package io.github.danbrough.katty.test


import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.logNet
import io.github.danbrough.katty.messages.BinaryCodec
import io.github.danbrough.katty.protocol.BackoffDelay
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.SocketOptions
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readInt
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * //////////////////  Example Usage:
 * val client = KattyClient<MyMessage>(
 *   host = "127.0.0.1",
 *   port = 8080,
 *   binaryFormat = ProtoBuf,
 *   scope = applicationScope
 * )
 *
 * // Observe connection status reactively
 * applicationScope.launch {
 *   client.state.collect { status ->
 *     println("Socket state: $status")
 *   }
 * }
 *
 * // Start client and handle incoming messages per session
 * client.start {
 *   for (msg in incoming) {
 *     println("Received from server: $msg")
 *   }
 * }
 *
 * // Send from anywhere (even while reconnecting)
 * client.send(MyMessage.Ping)
 */


private val log = logNet

sealed interface ConnectionState {
  data object Disconnected : ConnectionState
  data object Connecting : ConnectionState
  data object Connected : ConnectionState
  data class Reconnecting(val lastError: Throwable?) : ConnectionState
}

open class KattySession<T>(
  val incoming: ReceiveChannel<T>,
  val outgoing: SendChannel<T>,
) {
  suspend inline fun send(msg: T) = outgoing.send(msg)
}

class KattyClient<T : Any>(
  val host: String,
  val port: Int,
  val binaryCodec: BinaryCodec<T>,
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  private val heartbeatMs: Duration = 5.seconds,
  private val maxFrameSize: Int = 1024 * 1024, // 1MB cap against malformed packets
) : AutoCloseable {

  private val selectorManager = SelectorManager(dispatcher)
  private var connectionJob: Job? = null

  // Outbound queue persists across reconnects
  private val outboundQueue = Channel<T>(Channel.BUFFERED)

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
    connectOptions: SocketOptions.TCPClientSocketOptions.() -> Unit = {
      reuseAddress = true
      keepAlive = true
      socketTimeout = (heartbeatMs.inWholeMilliseconds * 2.5).toLong()
    }, onSession: suspend KattySession<T>.() -> Unit = {}
  ) {
    connectionJob?.cancel()
    connectionJob = scope.launch(dispatcher) {
      val backoff = BackoffDelay()

      while (scope.isActive) {
        _state.value = if (_state.value is ConnectionState.Disconnected) {
          ConnectionState.Connecting
        } else {
          ConnectionState.Reconnecting(null)
        }

        try {
          val socket = aSocket(selectorManager).tcp().connect(host, port, connectOptions)
          backoff.reset()
          _state.value = ConnectionState.Connected

          socket.runClientSession(onSession)

          log.info { "KattyClient ($host:$port) session finished, reconnecting..." }
          _state.value = ConnectionState.Reconnecting(null)
        } catch (err: Throwable) {
          if (!scope.isActive) throw err
          val cause = if (err is CancellationException) null else err
          log.info { "KattyClient ($host:$port) disconnected: ${cause?.message ?: "EOF"}" }
          _state.value = ConnectionState.Reconnecting(cause)
        }

        if (scope.isActive) {
          backoff.delay()
        }
      }
      _state.value = ConnectionState.Disconnected
    }
  }

  private suspend fun Socket.runClientSession(
    onSession: suspend KattySession<T>.() -> Unit
  ) = use { socket ->
    val incoming = Channel<T>(Channel.BUFFERED)
    val writeMutex = Mutex()

    val reader = socket.openReadChannel()
    val writer = socket.openWriteChannel(autoFlush = false)

    supervisorScope {
      // 1. Reader: detects EOF, malformed frames, or socketTimeout
      launch {
        try {
          while (isActive) {
            if (!reader.awaitContent(4)) break
            val len = reader.readInt()
            if (len == 0) continue // 0-length heartbeat
            require(len in 1..maxFrameSize) { "Frame length $len exceeds max $maxFrameSize" }
            val bytes = reader.readByteArray(len)
            incoming.send(binaryCodec.decode(bytes))
          }
        } catch (e: Throwable) {
          if (e !is CancellationException) log.debug { "Reader disconnected: ${e.message}" }
        } finally {
          incoming.close()
          coroutineContext.cancelChildren()
        }
      }

      // 2. Writer: retries any previously failed message, then drains outboundQueue
      launch {
        try {
          while (isActive) {
            val msg = pendingRetry ?: outboundQueue.receive()
            pendingRetry = msg // Mark in-flight before writing

            writeMutex.withLock {
              val bytes = binaryCodec.encode(msg)
              writer.writeInt(bytes.size)
              writer.writeFully(bytes)
              writer.flush()
            }

            pendingRetry = null // Successfully flushed to OS socket
          }
        } catch (e: Throwable) {
          if (e !is CancellationException) log.debug { "Writer disconnected: ${e.message}" }
        } finally {
          coroutineContext.cancelChildren()
        }
      }

      // 3. Heartbeat: keeps connection alive and detects silent drops via flush/timeout
      launch {
        try {
          while (isActive) {
            delay(heartbeatMs)
            writeMutex.withLock {
              writer.writeInt(0)
              writer.flush()
            }
          }
        } catch (e: Throwable) {
          if (e !is CancellationException) log.debug { "Heartbeat disconnected: ${e.message}" }
        } finally {
          coroutineContext.cancelChildren()
        }
      }

      // 4. User session handler
      try {
        KattySession(incoming, outboundQueue).onSession()
      } catch (e: Throwable) {
        if (e !is CancellationException) log.debug { "Session handler error: ${e.message}" }
      } finally {
        coroutineContext.cancelChildren()
      }
    }
  }

  override fun close() {
    log.info { "KattyClient::close()" }
    connectionJob?.cancel(CancellationException("Client closed"))
    connectionJob = null
    outboundQueue.close()
    selectorManager.close()
    _state.value = ConnectionState.Disconnected
  }
}
