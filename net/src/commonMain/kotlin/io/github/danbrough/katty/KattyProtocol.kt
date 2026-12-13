package io.github.danbrough.katty

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.BinaryFormat

class KattyProtocol<T>(
  val name: String, val binaryFormat: BinaryFormat, val incoming: Channel<T> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ), val outgoing: Channel<T> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ), private val runMethod: suspend KattyProtocol<T>.() -> Unit = {}
) {
  suspend fun run() = runMethod()
}
