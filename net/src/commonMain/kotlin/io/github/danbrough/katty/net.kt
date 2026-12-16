package io.github.danbrough.katty

import io.ktor.network.sockets.SocketAddress
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import org.danbrough.klog.logger

val logNet = logger("KATTY_NET")

open class KattySession<T>(
  val incoming: ReceiveChannel<T>,
  val outgoing: SendChannel<T>,
  //val remoteAddress: SocketAddress,
  private val onClose: () -> Unit,
) {
  suspend inline fun send(msg: T) = outgoing.send(msg)
  fun close() = onClose()
}

sealed interface ConnectionState {
  data object Disconnected : ConnectionState
  data object Connecting : ConnectionState
  data object Connected : ConnectionState
  data class Reconnecting(val lastError: Throwable?) : ConnectionState
}

sealed interface ServerState {
  data object Stopped : ServerState
  data object Starting : ServerState
  data class Listening(val localAddress: SocketAddress) : ServerState
  data class Error(val cause: Throwable) : ServerState
}
