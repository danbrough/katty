package io.github.danbrough.katty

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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

val log = logNet


class KattySocket<T>(
  val scope: CoroutineScope,
  val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  override val key: CoroutineContext.Key<*> = KattySocket,
) : AutoCloseable, CoroutineContext.Element {

  var job: Job? = null
  var socket: Socket? = null
  val selectorManager = SelectorManager(dispatcher)
  val protocols = mutableListOf<KattyProtocol<T>>()

  companion object : CoroutineContext.Key<KattySocket<*>> {
    suspend operator fun <T> invoke(
      scope: CoroutineScope? = null, block: suspend KattySocket<T>.() -> Unit = {}
    ): KattySocket<T> = KattySocket<T>(scope ?: shellContextScope()).also {
      it.block()
    }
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

private val SINGLE_DISPATCHER = Dispatchers.Default.limitedParallelism(1, "SINGLE_DISPATCHER")
suspend fun <R> KattySocket<*>.withSingleDispatcher(block: suspend CoroutineScope.() -> R): R =
  singleDispatcher(block)

suspend fun <R> KattyProtocol<*>.withSingleDispatcher(block: suspend CoroutineScope.() -> R): R =
  singleDispatcher(block)

private suspend fun <R> singleDispatcher(block: suspend CoroutineScope.() -> R) =
  withContext(SINGLE_DISPATCHER, block)


suspend inline fun <reified T> KattySocket<T>.bind(
  host: String,
  port: Int,
  noinline bindOptions: SocketOptions.AcceptorOptions.() -> Unit = { reuseAddress = true },
  crossinline protocolProvider: suspend () -> KattyProtocol<T>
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
          withSingleDispatcher {
            protocols.add(protocol)
            log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()} protocol count: ${protocols.size}" }
          }
          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readLengthPrefixed<T>(protocol.binaryFormat) ?: break
              log.trace { "readChannel::$msg sending to incoming ..." }
              protocol.incoming.send(msg)
            }
          }

          launch {
            protocol.outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed<T>(protocol.binaryFormat, msg)
            }
          }

          launch {
            protocol.run()
          }
        }
      }.exceptionOrNull()?.also { err ->
        log.info { "bind to $host:$port failed: ${err.message}" }
        backoffDelay.delay()
        continue
      }
    }
  }.also {
    it.invokeOnCompletion { err ->
      //if (err != null) log.error { "connect error: ${err.message}" }
      log.error { "bind error: ${err?.message}" }
      //close()
    }
    it.join()
  }
}

inline fun <reified T> KattySocket<T>.connectTCP(
  protocol: KattyProtocol<T>, host: String, port: Int,
  noinline connectOptions: SocketOptions.TCPClientSocketOptions.() -> Unit = {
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

        withSingleDispatcher {
          log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()}" }
          protocols.add(protocol)
        }

        launch {
          while (!readChannel.isClosedForRead) {
            val msg = readChannel.readLengthPrefixed<T>(protocol.binaryFormat) ?: break
            log.trace { "readChannel::$msg" }
            protocol.incoming.send(msg)
          }
        }

        launch {
          protocol.outgoing.consumeAsFlow().collect { msg ->
            log.trace { "writeChannel::sending $msg" }
            writeChannel.writeLengthPrefixed<T>(protocol.binaryFormat, msg)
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