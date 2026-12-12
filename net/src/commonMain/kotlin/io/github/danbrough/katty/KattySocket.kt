package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.protocol.BackoffDelay
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.SocketOptions
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.BinaryFormat
import kotlin.coroutines.CoroutineContext

private val log = logNet


class KattyProtocol(
  val name: String, val binaryFormat: BinaryFormat, val incoming: Channel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ), val outgoing: Channel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ), private val runMethod: suspend KattyProtocol.() -> Unit = {}
) {
  suspend fun run() = runMethod()
}

class KattySocket(
  val scope: CoroutineScope,
  val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  override val key: CoroutineContext.Key<*> = KattySocket,
) : AutoCloseable, CoroutineContext.Element {

  var job: Job? = null
  var socket: Socket? = null
  val selectorManager = SelectorManager(dispatcher)
  val protocols = mutableListOf<KattyProtocol>()

  companion object : CoroutineContext.Key<KattySocket> {
    val SINGLE_DISPATCHER = Dispatchers.Default.limitedParallelism(1, "SINGLE_DISPATCHER")
  }

  override fun close() {
    log.info { "KattySocket::close()" }
    protocols.clear()
    job?.cancel("Socket closing")
    job = null
    socket?.close()
    socket = null
    selectorManager.close()
  }
}


fun KattySocket.bind(
  host: String,
  port: Int,
  bindOptions: SocketOptions.AcceptorOptions.() -> Unit = { reuseAddress = true },
  protocolProvider: suspend () -> KattyProtocol
) {
  log.info { "KattySocket.bind(): $host:$port" }
  job?.cancel("rebinding to $host:$port ..")
  socket?.close()
  job = scope.launch(dispatcher) {
    val backoffDelay = BackoffDelay()
    while (isActive) {
      runCatching {
        log.trace { "KattySocket::binding to $host:$port.." }
        val connectedSocket = aSocket(selectorManager).tcp().bind(host, port, bindOptions)
        while (isActive) {
          val boundSocket = connectedSocket.accept()
          socket = boundSocket
          val readChannel = boundSocket.openReadChannel()
          val writeChannel = boundSocket.openWriteChannel(autoFlush = true)
          val protocol = protocolProvider()
          withContext(KattySocket.SINGLE_DISPATCHER) {
            protocols.add(protocol)
            log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()} protocol count: ${protocols.size}" }
          }
          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readKattyMessage(protocol.binaryFormat) ?: break
              log.trace { "readChannel::$msg sending to incoming ..." }
              protocol.incoming.send(msg)
            }
          }

          launch {
            protocol.outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeKattyMessage(protocol.binaryFormat, msg)
            }
          }

          launch {
            protocol.run()
          }
        }
      }.exceptionOrNull().also { err ->
        if (err != null) {
          log.info { "bind to $host:$port failed: ${err.message}" }
          backoffDelay.delay()
          continue
        }
        log.trace { "KattySocket::bind complete" }
        break
      }
    }
  }.also {
    it.invokeOnCompletion { err ->
      //if (err != null) log.error { "connect error: ${err.message}" }
      log.error { "bind error: ${err?.message}" }
      close()
    }
  }
}

fun KattySocket.connectTCP(
  protocol: KattyProtocol, host: String, port: Int,
  connectOptions: SocketOptions.TCPClientSocketOptions.() -> Unit = {
    reuseAddress = true
  },
) {
  log.info { "KattyProtocol::connectTCP(): $host:$port" }
  job?.cancel("reconnecting to $host:$port ..")
  socket?.close()

  scope.launch(dispatcher) {
    val backoffDelay = BackoffDelay()
    while (isActive) {
      runCatching {
        val connectedSocket = aSocket(selectorManager).tcp().connect(host, port, connectOptions)
        socket = connectedSocket

        val readChannel = connectedSocket.openReadChannel()
        val writeChannel = connectedSocket.openWriteChannel(autoFlush = true)

        withContext(KattySocket.SINGLE_DISPATCHER) {
          log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()}" }
          protocols.add(protocol)
        }

        launch {
          while (!readChannel.isClosedForRead) {
            val msg = readChannel.readKattyMessage(protocol.binaryFormat) ?: break
            log.trace { "readChannel::$msg" }
            protocol.incoming.send(msg)
          }
        }

        launch {
          protocol.outgoing.consumeAsFlow().collect { msg ->
            log.trace { "writeChannel::sending $msg" }
            writeChannel.writeKattyMessage(protocol.binaryFormat, msg)
          }
        }

        protocol.run()
      }.exceptionOrNull().also { err ->
        if (err != null) {
          log.info { "connect to $host:$port failed: ${err.message}" }
          backoffDelay.delay()
          continue
        }
        log.trace { "TcpSocket::connect complete" }
        break
      }
    }
  }.also {
    it.invokeOnCompletion { err ->
      //if (err != null) log.error { "connect error: ${err.message}" }
      log.error { "connect error: ${err?.message}" }
      close()
    }
  }
}