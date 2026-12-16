package io.github.danbrough.katty.test

import io.github.danbrough.katty.KattySession
import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.logNet
import io.github.danbrough.katty.messages.BinaryCodec
import io.github.danbrough.katty.protocol.BackoffDelay
import io.github.danbrough.katty.tcp.ConnectionState
import io.github.danbrough.katty.tcp.ServerState
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val log = logNet

// --- Shared Contracts & Models ---


// --- Shared Core Session Loop ---

internal suspend fun <T : Any> Socket.runKattySession(
  binaryFormat: BinaryCodec<T>,
  heartbeatMs: Duration,
  maxFrameSize: Int,
  outgoingChannel: Channel<T> = Channel(Channel.BUFFERED),
  closeOutgoingOnExit: Boolean = true,
  onBeforeWrite: ((T) -> Unit)? = null,
  onAfterWrite: (() -> Unit)? = null,
  onSessionReady: ((KattySession<T>) -> Unit)? = null,
  onSessionFinished: ((KattySession<T>) -> Unit)? = null,
  block: suspend KattySession<T>.() -> Unit,
) = use { socket ->
  coroutineScope {
    val incoming = Channel<T>(Channel.BUFFERED)
    val writeMutex = Mutex()
    val readTimeoutMs = (heartbeatMs.inWholeMilliseconds * 2.5).toLong()
    val remoteAddr = socket.remoteAddress

    val session = KattySession(
      incoming = incoming,
      outgoing = outgoingChannel,
      remoteAddress = remoteAddr,
      onClose = { cancel("Session closed") })

    onSessionReady?.invoke(session)

    try {
      val reader = socket.openReadChannel()
      val writer = socket.openWriteChannel(autoFlush = false)

      // 1. Reader: detects EOF, malformed frames, or missing peer heartbeats
      launch {
        while (isActive) {
          val hasHeader = withTimeoutOrNull(readTimeoutMs.milliseconds) {
            reader.awaitContent(4)
          } ?: error("Peer $remoteAddr timed out after ${readTimeoutMs}ms")

          if (!hasHeader) break // Clean EOF
          val len = reader.readInt()
          if (len == 0) continue // 0-length heartbeat frame
          require(len in 1..maxFrameSize) { "Frame length $len exceeds max $maxFrameSize" }
          val bytes = reader.readByteArray(len)
          incoming.send(binaryFormat.decode(bytes))
        }
        cancel("Peer $remoteAddr closed connection")
      }

      // 2. Writer: serializes and flushes messages from outgoingChannel
      launch {
        for (msg in outgoingChannel) {
          onBeforeWrite?.invoke(msg)
          writeMutex.withLock {
            val bytes = binaryFormat.encode(msg)
            writer.writeInt(bytes.size)
            writer.writeFully(bytes)
            writer.flush()
          }
          onAfterWrite?.invoke()
        }
      }

      // 3. Heartbeat: sends 4 zero bytes when idle so peer's read timeout stays alive
      launch {
        while (isActive) {
          delay(heartbeatMs)
          writeMutex.withLock {
            writer.writeInt(0)
            writer.flush()
          }
        }
      }

      // 4. User protocol handler
      try {
        session.block()
      } finally {
        cancel("Session handler completed")
      }
    } finally {
      onSessionFinished?.invoke(session)
      incoming.close()
      if (closeOutgoingOnExit) {
        outgoingChannel.close()
      }
    }
  }
}

// --- Client Implementation ---

class KattyClient<T : Any>(
  val host: String,
  val port: Int,
  val binaryFormat: BinaryCodec<T>,
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  private val heartbeatMs: Duration = 5.seconds,
  private val maxFrameSize: Int = 1024 * 1024,
) : AutoCloseable {

  private val selectorManager = SelectorManager(dispatcher)
  private var connectionJob: Job? = null
  private val outboundQueue = Channel<T>(Channel.BUFFERED)

  @Volatile
  private var pendingRetry: T? = null

  private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
  val state: StateFlow<ConnectionState> = _state.asStateFlow()

  val isConnected: Boolean
    get() = _state.value is ConnectionState.Connected

  suspend fun send(msg: T) {
    outboundQueue.send(msg)
  }

  fun start(
    connectOptions: SocketOptions.TCPClientSocketOptions.() -> Unit = {
      reuseAddress = true
      keepAlive = true
    }, onSession: suspend KattySession<T>.() -> Unit = {}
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
          val socket = aSocket(selectorManager).tcp().connect(host, port, connectOptions)
          backoff.reset()
          _state.value = ConnectionState.Connected

          val retryMsg = pendingRetry
          if (retryMsg != null) {
            val sessionChannel = Channel<T>(Channel.BUFFERED)
            val forwarder = launch {
              sessionChannel.send(retryMsg)
              for (msg in outboundQueue) {
                sessionChannel.send(msg)
              }
            }
            try {
              socket.runKattySession(
                binaryFormat = binaryFormat,
                heartbeatMs = heartbeatMs,
                maxFrameSize = maxFrameSize,
                outgoingChannel = sessionChannel,
                closeOutgoingOnExit = true,
                onBeforeWrite = { pendingRetry = it },
                onAfterWrite = { pendingRetry = null },
                block = onSession
              )
            } finally {
              forwarder.cancel()
            }
          } else {
            socket.runKattySession(
              binaryFormat = binaryFormat,
              heartbeatMs = heartbeatMs,
              maxFrameSize = maxFrameSize,
              outgoingChannel = outboundQueue,
              closeOutgoingOnExit = false,
              onBeforeWrite = { pendingRetry = it },
              onAfterWrite = { pendingRetry = null },
              block = onSession
            )
          }
        } catch (err: Throwable) {
          if (!isActive) throw err
          val cause = if (err is CancellationException) null else err
          log.info { "KattyClient ($host:$port) disconnected: ${cause?.message ?: "EOF"}" }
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
    connectionJob?.cancel("Client closed")
    connectionJob = null
    outboundQueue.close()
    selectorManager.close()
    _state.value = ConnectionState.Disconnected
  }
}

// --- Server Implementation ---

class KattyServer<T : Any>(
  val host: String = "0.0.0.0",
  val port: Int,
  val binaryFormat: BinaryCodec<T>,
  private val scope: CoroutineScope,
  private val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  private val heartbeatMs: Duration = 5.seconds,
  private val maxFrameSize: Int = 1024 * 1024,
) : AutoCloseable {

  private val selectorManager = SelectorManager(dispatcher)
  private var serverJob: Job? = null
  private var activeServerSocket: ServerSocket? = null

  private val _state = MutableStateFlow<ServerState>(ServerState.Stopped)
  val state: StateFlow<ServerState> = _state.asStateFlow()

  private val _sessions = MutableStateFlow<Set<KattySession<T>>>(emptySet())
  val sessions: StateFlow<Set<KattySession<T>>> = _sessions.asStateFlow()

  suspend fun broadcast(msg: T) {
    for (session in _sessions.value) {
      runCatching { session.send(msg) }.onFailure {
        if (it is CancellationException) {
          currentCoroutineContext().ensureActive()
        }
      }
    }
  }

  fun start(
    bindOptions: SocketOptions.AcceptorOptions.() -> Unit = {
      reuseAddress = true
    }, onClientConnected: suspend KattySession<T>.() -> Unit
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
              launch {
                try {
                  clientSocket.runKattySession(
                    binaryFormat = binaryFormat,
                    heartbeatMs = heartbeatMs,
                    maxFrameSize = maxFrameSize,
                    onSessionReady = { session -> _sessions.update { it + session } },
                    onSessionFinished = { session -> _sessions.update { it - session } },
                    block = onClientConnected
                  )
                } catch (err: Throwable) {
                  if (err is CancellationException) {
                    ensureActive()
                  } else {
                    log.info { "Client ${clientSocket.remoteAddress} error: ${err.message}" }
                  }
                }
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
