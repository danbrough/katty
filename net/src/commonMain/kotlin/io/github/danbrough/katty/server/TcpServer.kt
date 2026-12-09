package io.github.danbrough.katty.server

import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.protocol.KattyConnection
import io.github.danbrough.katty.readLengthPrefixed
import io.github.danbrough.katty.writeLengthPrefixed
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

private val log = logServer

open class TcpServer(
  scope: CoroutineScope,
  val binaryFormat: BinaryFormat,
  val dispatcher: CoroutineDispatcher = KattyUtils.ioDispatcher
) : KattyConnection(scope) {

  private val selectorManager = SelectorManager(KattyUtils.ioDispatcher)

  private var connectJob: Job? = null
  private var socket: Socket? = null


  fun connect(host: String, port: Int) {
    log.info { "start(): $host:$port" }
    connectJob?.cancel("reconnecting to $host:$port ..")
    connectJob = scope.launch(dispatcher) {
      var connectCount = 0
      while (true) {
        runCatching {
          val connectedSocket = aSocket(selectorManager).tcp().connect(host, port)
          socket = connectedSocket


          val readChannel = connectedSocket.openReadChannel()
          val writeChannel = connectedSocket.openWriteChannel(autoFlush = true)

          launch {
            while (!readChannel.isClosedForRead) {
              val msg = readChannel.readLengthPrefixed(binaryFormat) ?: break
              log.trace { "readChannel::$msg" }
              incoming.send(msg)
            }
          }

          launch {
            outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed(binaryFormat, msg)
            }
          }

          log.error { "LAUNCHED READ LOOP! " }

        }.exceptionOrNull().also { err ->
          if (err != null) {
            log.info { "connect to $host:$port failed: ${err.message}" }
            delay(calculateBackoffDelay(connectCount++))
            continue
          }
          log.trace { "TcpServer::connected" }
          break
        }
      }
    }.also {
      it.invokeOnCompletion { err ->
        if (err != null) log.error { "connect error: ${err.message}" }
      }
    }

    log.debug { "TcpServer::start finished" }
  }

  suspend fun sendMessage(msg: KattyMessage) {
    outgoing.send(msg)
  }


  override fun close() {
    log.info { "TcpServer::close()" }
    socket?.close()
    socket = null
    connectJob?.cancel("TcpServer::closing")
    connectJob = null
    selectorManager.close()
  }
}