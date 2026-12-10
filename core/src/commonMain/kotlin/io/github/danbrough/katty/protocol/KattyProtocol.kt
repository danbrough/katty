package io.github.danbrough.katty.protocol

import io.github.danbrough.katty.messages.KattyMessage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlin.coroutines.CoroutineContext

class KattyProtocol(
  override val key: CoroutineContext.Key<*> = KattyProtocol,
  val incoming: ReceiveChannel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ),
  val outgoing: SendChannel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ),
  val run: suspend KattyProtocol.() -> Unit,
) : CoroutineContext.Element {

  companion object : CoroutineContext.Key<KattyProtocol>

  suspend fun run() = run.invoke(this)
}