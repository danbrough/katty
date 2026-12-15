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
import kotlinx.coroutines.DelicateCoroutinesApi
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

val log = logNet


class KattySocket(
  val scope: CoroutineScope,
  val binaryFormat: BinaryFormat,
  val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  override val key: CoroutineContext.Key<*> = KattySocket,
) : AutoCloseable, CoroutineContext.Element {

  var job: Job? = null
  var socket: Socket? = null
  val selectorManager = SelectorManager(dispatcher)
  val protocols = mutableListOf<KattyProtocol<*>>()

  companion object : CoroutineContext.Key<KattySocket> {
    suspend operator fun invoke(
      binaryFormat: BinaryFormat,
      scope: CoroutineScope? = null,
      block: suspend KattySocket.() -> Unit = {}
    ) = KattySocket(scope ?: shellContextScope(), binaryFormat).also {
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

val SINGLE_DISPATCHER = Dispatchers.Default.limitedParallelism(1, "SINGLE_DISPATCHER")
suspend fun <R> KattySocket.withSingleDispatcher(block: suspend CoroutineScope.() -> R): R =
  singleDispatcher(block)


suspend fun <R> KattyProtocol<*>.withSingleDispatcher(block: suspend CoroutineScope.() -> R): R =
  singleDispatcher(block)

suspend fun <R> singleDispatcher(block: suspend CoroutineScope.() -> R) =
  withContext(SINGLE_DISPATCHER, block)


suspend inline fun <reified T> KattySocket.bind(
  host: String,
  port: Int,
  incomingCapacity: Int = Channel.RENDEZVOUS,
  incomingBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
  outgoingCapacity: Int = Channel.RENDEZVOUS,
  outgoingBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
  noinline bindOptions: SocketOptions.AcceptorOptions.() -> Unit = {
    reuseAddress = true
  },
  crossinline protocol: suspend KattyProtocol<T>.() -> Unit
) {
  log.info { "KattySocket.bind(): $host:$port" }
  job?.cancel("rebinding to $host:$port ..")
  socket?.close()


  job = scope.launch(dispatcher) {
    val backoffDelay = BackoffDelay()
    while (isActive) {
      var protocol: KattyProtocol<T>? = null
      runCatching {
        log.trace { "KattySocket::binding to $host:$port.." }
        val connectedSocket = aSocket(selectorManager).tcp().bind(host, port, bindOptions)
        while (isActive) {
          log.info { "waiting for accept .." }
          val boundSocket = connectedSocket.accept()
          log.info { "accepted socket: $boundSocket" }
          socket = boundSocket
          val p = boundSocket.createKattyProtocol<T>(
            binaryFormat,
            Channel(incomingCapacity, incomingBufferOverflow),
            Channel(outgoingCapacity, outgoingBufferOverflow),
          )
          protocol = p
          withSingleDispatcher {
            log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()}" }
            protocols.add(p)
          }

          log.trace { "launching p.protocol().." }
          p.protocol()
          log.trace { "launching p.protocol() done" }
        }
      }.exceptionOrNull().also { err ->
        protocol?.also {
          withSingleDispatcher {
            protocols.remove(it as Any)
            log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()} protocol count: ${protocols.size}" }
          }
        }

        if (err != null) {
          log.info { "bind to $host:$port failed: ${err.message}" }
          backoffDelay.delay()
          continue
        }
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

inline fun <reified T : Any> KattySocket.connectTCP(
  host: String, port: Int,
  binaryFormat: BinaryFormat,
  incomingChannel: Channel<T> = Channel(),
  outgoingChannel: Channel<T> = Channel(),
  noinline connectOptions: SocketOptions.TCPClientSocketOptions.() -> Unit = {
    reuseAddress = true
  },
  crossinline runProtocol: suspend KattyProtocol<T>.() -> Unit,
) {
  log.info { "KattyProtocol::connectTCP(): $host:$port" }
  job?.cancel("reconnecting to $host:$port ..")
  socket?.close()

  scope.launch(dispatcher) {
    val backoffDelay = BackoffDelay()

    var protocol: KattyProtocol<T>? = null
    while (isActive) {
      runCatching {
        val connectedSocket = aSocket(selectorManager).tcp().connect(host, port, connectOptions)
        socket = connectedSocket
        val p = connectedSocket.createKattyProtocol<T>(
          binaryFormat, incomingChannel, outgoingChannel
        )
        protocol = p
        withSingleDispatcher {
          log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()}" }
          protocols.add(p)
        }
        runProtocol.invoke(p)

      }.exceptionOrNull().also { err ->
        protocol?.also {
          withSingleDispatcher {
            protocols.remove(it)
            log.trace { "SINGLE_DISPATCHER: ${currentCoroutineContext()} protocol count: ${protocols.size}" }
          }
          protocol = null
        }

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

@OptIn(DelicateCoroutinesApi::class)
inline fun <reified T> Socket.createKattyProtocol(
  binaryFormat: BinaryFormat,
  incomingChannel: Channel<T>,
  outgoingChannel: Channel<T>,
): KattyProtocol<T> {
  val readChannel = openReadChannel()
  val writeChannel = openWriteChannel(autoFlush = true)

  launch {
    while (!readChannel.isClosedForRead) {
      val msg = readChannel.readLengthPrefixed<T>(binaryFormat) ?: break
      log.trace { "readChannel::$msg" }
      incomingChannel.send(msg)
    }
  }

  launch {
    outgoingChannel.consumeAsFlow().collect { msg ->
      try {
        log.trace { "writeChannel::$msg" }
        writeChannel.writeLengthPrefixed<T>(binaryFormat, msg)
        writeChannel.flush()
        log.trace { "writeChannel::wrote message isClosedForSend: ${outgoingChannel.isClosedForSend}" }
      } catch (err: Exception) {
        log.error { "exception writing: $err" }
      }
    }
  }
  return KattyProtocol(incomingChannel, outgoingChannel)
}