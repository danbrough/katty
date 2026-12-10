package io.github.danbrough.katty

import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.protocol.BackoffDelay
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
  val scope: CoroutineScope,
  val binFormat: BinaryFormat,
  val ioDispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher,
  val connectionProvider: () -> KattyConnection = ::KattyConnection
) : AutoCloseable {

  private val selectorManager = SelectorManager(ioDispatcher)

  private var job: Job? = null
  private var socket: Socket? = null

  fun connect(host: String, port: Int) {
    log.info { "start(): $host:$port" }
    job?.cancel("reconnecting to $host:$port ..")

    job = scope.launch(ioDispatcher) {
      var connectCount = 0
      while (true) {
        runCatching {
          val connectedSocket = aSocket(selectorManager).tcp().connect(host, port) {
            reuseAddress = true
          }
          socket = connectedSocket
          val connection = connectionProvider()
          currentConnection = connection

          val readChannel = connectedSocket.openReadChannel()
          val writeChannel = connectedSocket.openWriteChannel(autoFlush = true)

          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readLengthPrefixed(binFormat) ?: break
              log.trace { "readChannel::$msg" }
              connection.incoming.send(msg)
            }
          }

          launch {
            connection.outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed(binFormat, msg)
            }
          }

        }.exceptionOrNull().also { err ->
          if (err != null) {
            log.info { "connect to $host:$port failed: ${err.message}" }
            delay(BackoffDelay.calculate(connectCount++))
            continue
          }
          log.trace { "TcpSocket::connect complete" }
          break
        }
      }
    }.also {
      it.invokeOnCompletion { err ->
        if (err != null) log.error { "connect error: ${err.message}" }
      }
    }

    log.trace { "TcpSocket::connect finished" }
  }

  var currentConnection: KattyConnection? = null

  fun bind(host: String, port: Int) {
    log.info { "start(): $host:$port" }
    job?.cancel("reconnecting to $host:$port ..")
    socket?.close()
    job = scope.launch(ioDispatcher) {
      var connectCount = 0
      while (true) {
        runCatching {
          log.trace { "TcpSocket::binding to $host:$port.." }
          val connectedSocket = aSocket(selectorManager).tcp().bind(host, port) {
            reuseAddress = true
          }
          val boundSocket = connectedSocket.accept()
          socket = boundSocket
          val readChannel = boundSocket.openReadChannel()
          val writeChannel = boundSocket.openWriteChannel(autoFlush = true)
          val connection = connectionProvider()
          currentConnection = connection

          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readLengthPrefixed(binFormat) ?: break
              log.trace { "readChannel::$msg" }
              connection.incoming.send(msg)
            }
          }

          launch {
            connection.outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed(binFormat, msg)
            }
          }

        }.exceptionOrNull().also { err ->
          if (err != null) {
            log.info { "bind to $host:$port failed: ${err.message}" }
            delay(BackoffDelay.calculate(connectCount++))
            continue
          }
          log.trace { "TcpSocket::bind complete" }
          break
        }
      }
    }
  }

  suspend fun sendMessage(msg: KattyMessage) = currentConnection!!.outgoing.send(msg)

  override fun close() {
    log.info { "TcpSocket::close()" }
    socket?.close()
    socket = null
    job?.cancel("TcpSocket::closing")
    job = null
    selectorManager.close()
  }
}