package io.github.danbrough.katty.protocol

import io.github.danbrough.katty.logKatty
import io.github.danbrough.katty.messages.KattyMessage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.CoroutineContext

private val log = logKatty

class KattyConnection(
  override val key: CoroutineContext.Key<*> = KattyConnection,
  val outgoing: Channel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  ),
  val incoming: Channel<KattyMessage> = Channel(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  )
) : AutoCloseable, CoroutineContext.Element {

  companion object : CoroutineContext.Key<KattyConnection>

  //protected val dispatcher = Dispatchers.Default.limitedParallelism(1, "KattyConnection")
  override fun close() {

  }
}