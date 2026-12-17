package io.github.danbrough.katty

import io.github.danbrough.katty.client.WsClientOld
import io.github.danbrough.katty.messages.Exit
import io.github.danbrough.katty.messages.KattyMessage
import io.github.danbrough.katty.messages.ResultMessage
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.serialization.decodeFromByteArray

private val log = logDemo


private const val USAGE = "client [start|stop|message]"
fun demoClientCommand() = basicCommand("client", USAGE) {
  val args = input.drop(1)
  val cmd = args.getOrNull(0) ?: run {
    warn(USAGE)
    return@basicCommand
  }


  fun createWsClient(url: String = "http://localhost:8080/ws") = WsClientOld(
    shellContext.scope,
    url,
    cbor,
  ) { wsClient ->
    for (frame in incoming) {
      info("received frame: $frame")

      when (frame) {
        is Frame.Text -> {
          muted("text frame: [${frame.readText()}]")
        }

        is Frame.Binary -> {
          val msg = cbor.decodeFromByteArray<KattyMessage>(frame.readBytes())
          info("received msg: $msg")
          wsClient.onResponseReceived(msg)
        }

        is Frame.Ping -> log.trace { "ping frame" }
        is Frame.Pong -> log.trace { "pong frame" }
        is Frame.Close -> log.info { "close frame" }
        else -> {}
      }
    }
  }

  when (cmd) {
    "start" -> {
      val url = args.getOrNull(1) ?: "http://localhost:8080/ws"
      shellContext(WsClientOld) {
        createWsClient(url)
      }
    }

    "stop" -> shellContextRemove(WsClientOld)

    "exit" -> shellContext(WsClientOld).enqueueMessage(Exit).also {
      info("exit received: $it")
    }

    "message" -> {
      val msg = args.getOrNull(1) ?: "Hello from WsClient"
      shellContext(WsClientOld, ::createWsClient).enqueueMessage(ResultMessage(true, msg)).also {
        success("response to $msg -> $it")
      }
    }
  }
}



