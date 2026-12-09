package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.TcpSocket
import io.github.danbrough.katty.cbor
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.messages.ResultMessage
import io.github.danbrough.katty.protocol.KattyConnection
import io.github.danbrough.katty.server.TcpServer
import io.github.danbrough.katty.shellContext
import io.github.danbrough.katty.shellContextRegisterProvider
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private val log = logDemo


val ChatDemoCommand = "chat" to object : BasicCommand(
  "chat ((server|client) start address port) | message [text])"
) {

  override suspend fun initialize() {
    shellContextRegisterProvider(KattyConnection) {
      ChatClient(shellContext().scope, cbor)
    }
  }

  override suspend fun invoke(context: KattyCommandContext<List<String>>) {
    context.run {
      val action = input.getOrNull(1) ?: error("no action specified")
      val client = shellContext(KattyConnection)

      info("chat: action:$action client:$client")
      when (action) {
        "connect" -> {
          client as ChatClient
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          client.connect(host, port)
        }

        "bind" -> {
          client as ChatClient
          val host = input.getOrNull(2) ?: error("No host provided")
          val port = input.getOrNull(3)?.toInt() ?: error("No port provided")
          client.bind(host, port)
        }

        "send" -> {
          val message = input.getOrNull(2) ?: "Hello from here at ${
            Clock.System.now().toLocalDateTime(
              TimeZone.currentSystemDefault()
            )
          }"
          info("sending message [$message]")
          client as ChatClient
          client.sendMessage(ResultMessage(true, message))
        }
      }
    }
  }
}

class ChatClient(
  scope: CoroutineScope, binaryFormat: BinaryFormat
) : TcpSocket(scope, binaryFormat) {

  override fun close() {
    log.warn { "ChatClient::close()" }
  }
}


class ChatServer(
  scope: CoroutineScope, binaryFormat: BinaryFormat
) : TcpServer(scope, binaryFormat) {

}


@Serializable
data class ChatMessage(
  val sender: String,
  val text: String,
  val timestamp: Long = Clock.System.now().toEpochMilliseconds()
)

class TcpChatClient(
  private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
  private val selectorManager = SelectorManager(KattyUtils.ioDispatcher)
  private var socket: Socket? = null
  private var readChannel: ByteReadChannel? = null
  private var writeChannel: ByteWriteChannel? = null

  suspend fun connect(host: String, port: Int) {
    val connectedSocket = aSocket(selectorManager).tcp().connect(host, port)
    socket = connectedSocket
    readChannel = connectedSocket.openReadChannel()
    writeChannel = connectedSocket.openWriteChannel(autoFlush = true)
  }

  suspend fun sendMessage(message: ChatMessage) = withContext(KattyUtils.ioDispatcher) {
    val out = writeChannel ?: error("TCP socket is not connected")
    // Append '\n' so the server can read line-by-line
    val payload = json.encodeToString(message) + "\n"
    out.writeStringUtf8(payload)
  }

  fun incomingMessages(): Flow<ChatMessage> = flow {
    val input = readChannel ?: error("TCP socket is not connected")
    while (true) {
      val line = input.readLine() ?: break // null means server closed the connection
      if (line.isNotBlank()) {
        emit(json.decodeFromString<ChatMessage>(line))
      }
    }
  }.flowOn(KattyUtils.ioDispatcher)

  suspend fun disconnect() = withContext(KattyUtils.ioDispatcher) {
    socket?.close()
    selectorManager.close()
    socket = null
    readChannel = null
    writeChannel = null
  }
}
