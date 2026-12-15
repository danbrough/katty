package io.github.danbrough.katty

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel

open class KattyProtocol<T>(
  val incoming: ReceiveChannel<T>, val outgoing: SendChannel<T>
) {
  suspend inline fun send(t: T) = outgoing.send(t)
}