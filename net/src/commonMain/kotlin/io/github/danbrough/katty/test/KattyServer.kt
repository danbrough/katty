package io.github.danbrough.katty.test


import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.logNet
import io.github.danbrough.katty.messages.BinaryCodec
import io.github.danbrough.katty.protocol.BackoffDelay
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.SocketAddress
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val log = logNet

/**
 * //// Example Usage
 * val server = KattyServer<MyMessage>(
 *   host = "0.0.0.0",
 *   port = 8080,
 *   binaryFormat = myCodec,
 *   scope = applicationScope
 * )
 *
 * server.start {
 *   println("New session from $remoteAddress")
 *   for (msg in incoming) {
 *     println("[remoteAddress] -> $msg")
 *     send(MyMessage.Ack) // Reply directly to this client
 *   }
 * }
 *
 * // Broadcast to all active clients from anywhere
 * server.broadcast(MyMessage.ServerAnnouncement("Hello all!"))
 */
sealed interface ServerState {
  data object Stopped : ServerState
  data object Starting : ServerState
  data class Listening(val localAddress: SocketAddress) : ServerState
  data class Error(val cause: Throwable) : ServerState
}

/**
 * Extended session for the server side that also exposes the client's remoteAddress
 * and allows closing an individual client connection.
 */
class KattyClientSession<T>(
  incoming: ReceiveChannel<T>,
  outgoing: SendChannel<T>,
  val remoteAddress: SocketAddress,
  private val onClose: () -> Unit,
) : KattySession<T>(incoming, outgoing) {
  fun close() = onClose()
}

class KattyServer<T : Any>(
  val host: String = "0.0.0.0",
  val port: Int,
  val binaryCodec: BinaryCodec<T>,
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  private val heartbeatMs: Duration = 5.seconds,
  private val maxFrameSize: Int = 1024 * 1024, // 1MB cap against malformed packets
) : AutoCloseable {

  private val selectorManager = SelectorManager(dispatcher)
  private var serverJob: Job? = null
  private var activeServerSocket: ServerSocket? = null

  private val _state = MutableStateFlow<ServerState>(ServerState.Stopped)
  val state: StateFlow<ServerState> = _state.asStateFlow()

  private val _sessions = MutableStateFlow<Set<KattyClientSession<T>>>(emptySet())
  val sessions: StateFlow<Set<KattyClientSession<T>>> = _sessions.asStateFlow()

  /** Broadcasts a message to all currently connected clients. */
  suspend fun broadcast(msg: T) {
    for (session in _sessions.value) {
      runCatching { session.send(msg) }.onFailure {
        if (it is CancellationException) {
          currentCoroutineContext().ensureActive()
        }
      }
    }
  }

  /** Starts the server accept loop in the background. */
  fun start(
    bindOptions: SocketOptions.AcceptorOptions.() -> Unit = {
      reuseAddress = true
    }, onClientConnected: suspend KattyClientSession<T>.() -> Unit
  ) {
    serverJob?.cancel()
    serverJob = scope.launch(dispatcher) {
      val backoff = BackoffDelay()

      while (isActive) {
        _state.value = ServerState.Starting
        try {
          val serverSocket = aSocket(selectorManager).tcp().bind(host, port, bindOptions)
          activeServerSocket = serverSocket
          backoff.reset()
          _state.value = ServerState.Listening(serverSocket.localAddress)
          log.info { "KattyServer listening on ${serverSocket.localAddress}" }

          serverSocket.use { server ->
            while (isActive) {
              val clientSocket = server.accept()
              // Launch each client in its own isolated coroutine so one slow/dead client
              // never blocks accepting new connections or affects other clients.
              launch {
                handleClient(clientSocket, onClientConnected)
              }
            }
          }
        } catch (err: Throwable) {
          if (!isActive) throw err
          log.error { "KattyServer ($host:$port) bind/accept error: ${err.message}" }
          _state.value = ServerState.Error(err)
          backoff.delay()
        } finally {
          activeServerSocket = null
        }
      }
      _state.value = ServerState.Stopped
    }
  }

  private suspend fun handleClient(
    socket: Socket, onClientConnected: suspend KattyClientSession<T>.() -> Unit
  ) {
    val remoteAddr = socket.remoteAddress
    log.info { "Client connected: $remoteAddr" }

    try {
      socket.use { clientSocket ->
        coroutineScope {
          val incoming = Channel<T>(Channel.BUFFERED)
          val outgoing = Channel<T>(Channel.BUFFERED)
          val writeMutex = Mutex()

          val session = KattyClientSession(
            incoming = incoming,
            outgoing = outgoing,
            remoteAddress = remoteAddr,
            onClose = { cancel("Session closed by server") })

          _sessions.update { it + session }

          try {
            val reader = clientSocket.openReadChannel()
            val writer = clientSocket.openWriteChannel(autoFlush = false)
            val readTimeoutMs = (heartbeatMs.inWholeMilliseconds * 2.5).toLong().milliseconds

            // 1. Reader: detects EOF, malformed frames, or missing client heartbeats
            launch {
              while (isActive) {
                // Note: Ktor's ServerSocket accept() sockets don't inherit client socketTimeout,
                // so we wrap awaitContent(4) with withTimeout to detect silent client drops.
                val hasHeader = kotlinx.coroutines.withTimeoutOrNull(readTimeoutMs) {
                  reader.awaitContent(4)
                } ?: error("Client $remoteAddr read timed out after ${readTimeoutMs}ms")

                if (!hasHeader) break // Clean EOF
                val len = reader.readInt()
                if (len == 0) continue // 0-length heartbeat from client
                require(len in 1..maxFrameSize) { "Frame length $len exceeds max $maxFrameSize" }
                val bytes = reader.readByteArray(len)
                incoming.send(binaryCodec.decode(bytes))
              }
              cancel("Client $remoteAddr closed connection")
            }

            // 2. Writer: drains this client's outgoing channel
            launch {
              for (msg in outgoing) {
                writeMutex.withLock {
                  val bytes = binaryCodec.encode(msg)
                  writer.writeInt(bytes.size)
                  writer.writeFully(bytes)
                  writer.flush()
                }
              }
            }

            // 3. Heartbeat: sends 4 zero bytes so the client's socketTimeout stays alive
            launch {
              while (isActive) {
                delay(heartbeatMs)
                writeMutex.withLock {
                  writer.writeInt(0)
                  writer.flush()
                }
              }
            }

            // 4. User protocol handler for this client
            try {
              session.onClientConnected()
            } finally {
              cancel("Session handler completed")
            }
          } finally {
            _sessions.update { it - session }
            incoming.close()
            outgoing.close()
          }
        }
      }
    } catch (err: Throwable) {
      if (err is CancellationException) {
        currentCoroutineContext().ensureActive()
      } else {
        log.info { "Client $remoteAddr disconnected with error: ${err.message}" }
      }
    }
  }

  override fun close() {
    log.info { "KattyServer::close()" }
    serverJob?.cancel("Server closed")
    serverJob = null
    activeServerSocket?.close()
    activeServerSocket = null
    selectorManager.close()
    _sessions.value = emptySet()
    _state.value = ServerState.Stopped
  }
}
