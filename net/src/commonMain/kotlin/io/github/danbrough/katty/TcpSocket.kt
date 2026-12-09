package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.protocol.KattyConnection
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.BinaryFormat
import org.danbrough.klog.logger

private val log = logger("KATTY_SOCKET")


open class TcpSocket(
  scope: CoroutineScope,
  val binFormat: BinaryFormat,
  val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher
) : KattyConnection(scope) {

  private val selectorManager = SelectorManager(KattyUtils.ioDispatcher)

  private var job: Job? = null
  private var socket: Socket? = null


  fun connect(host: String, port: Int) {
    log.info { "start(): $host:$port" }
    job?.cancel("reconnecting to $host:$port ..")
    job = scope.launch(dispatcher) {
      var connectCount = 0
      while (true) {
        runCatching {
          val connectedSocket = aSocket(selectorManager).tcp().connect(host, port) {
            reuseAddress = true
          }
          socket = connectedSocket


          val readChannel = connectedSocket.openReadChannel()
          val writeChannel = connectedSocket.openWriteChannel(autoFlush = true)

          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readLengthPrefixed(binFormat) ?: break
              log.trace { "readChannel::$msg" }
              incoming.send(msg)
            }
          }

          launch {
            outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed(binFormat, msg)
            }
          }

          log.error { "LAUNCHED READ LOOP! " }

        }.exceptionOrNull().also { err ->
          if (err != null) {
            log.info { "connect to $host:$port failed: ${err.message}" }
            delay(calculateBackoffDelay(connectCount++))
            continue
          }
          log.trace { "TcpSocket::connected" }
          break
        }
      }
    }.also {
      it.invokeOnCompletion { err ->
        if (err != null) log.error { "connect error: ${err.message}" }
      }
    }

    log.warn { "TcpSocket::connect finished" }
  }


  fun bind(host: String, port: Int) {
    log.info { "start(): $host:$port" }
    job?.cancel("reconnecting to $host:$port ..")
    job = scope.launch(dispatcher) {
      var connectCount = 0
      while (true) {
        runCatching {
          log.trace { "TcpSocket::binding to $host:$port.." }
          val connectedSocket = aSocket(selectorManager).tcp().bind(host, port) {
            reuseAddress = true
          }
          socket = connectedSocket.accept()
          val readChannel = socket!!.openReadChannel()
          val writeChannel = socket!!.openWriteChannel(autoFlush = true)
          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readLengthPrefixed(binFormat) ?: break
              log.trace { "readChannel::$msg" }
              incoming.send(msg)
            }
          }

          launch {
            outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed(binFormat, msg)
            }
          }

        }.exceptionOrNull().also { err ->
          if (err != null) {
            log.info { "connect to $host:$port failed: ${err.message}" }
            delay(calculateBackoffDelay(connectCount++))
            continue
          }
          log.trace { "TcpSocket::connected" }
          break
        }
      }
    }
  }

  suspend fun sendMessage(msg: KattyMessage) = outgoing.send(msg)

  override fun close() {
    log.info { "TcpSocket::close()" }
    socket?.close()
    socket = null
    job?.cancel("TcpSocket::closing")
    job = null
    selectorManager.close()
  }
}