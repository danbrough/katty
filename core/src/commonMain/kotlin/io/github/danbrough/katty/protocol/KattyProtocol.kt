package io.github.danbrough.katty.protocol

import io.github.danbrough.katty.messages.KattyMessage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.CoroutineContext

class KattyProtocol(
  val incoming: Channel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ),
  val outgoing: Channel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ),
  override val key: CoroutineContext.Key<*> = KattyProtocol,
  val run: suspend KattyProtocol.() -> Unit,
) : CoroutineContext.Element {

  companion object : CoroutineContext.Key<KattyProtocol>

  suspend fun run() = run.invoke(this)
}
