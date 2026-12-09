package io.github.danbrough.katty.server

import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.MessageCodec
import io.github.danbrough.katty.protocol.KattyConnection
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readInt
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

private val log = logServer

suspend fun ByteReadChannel.readLengthPrefixed(format: MessageCodec): KattyMessage? {
  // Check if at least 4 bytes are available for the Int length prefix
  if (!awaitContent(4)) return null
  val length = readInt()
  val bytes = readByteArray(length)
  return format.decode(bytes)
}

suspend fun ByteWriteChannel.writeLengthPrefixed(format: MessageCodec, o: KattyMessage) {
  val bytes = format.encode(o)
  writeInt(bytes.size)
  writeByteArray(bytes)
}


open class TcpServer(
  scope: CoroutineScope,
  val cbor: MessageCodec,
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
              val msg = readChannel.readLengthPrefixed(cbor) ?: break
              log.trace { "readChannel::$msg" }
              incoming.send(msg)
            }
          }

          launch {
            outgoing.consumeAsFlow().collect { msg ->
              log.trace { "writeChannel::sending $msg" }
              writeChannel.writeLengthPrefixed(cbor, msg)
            }
          }

          log.error { "LAUNCHED READ LOOP! " }

        }.exceptionOrNull().also { err ->
          if (err != null) {
            log.info { "connect to $host:$port failed: ${err.message}" }
            delay(calculateBackoffDelay(connectCount++).milliseconds)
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

    log.warn { "TcpServer::start finished" }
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