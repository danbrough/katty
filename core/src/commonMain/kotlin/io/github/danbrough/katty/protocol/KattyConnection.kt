package io.github.danbrough.katty.protocol

import io.github.danbrough.katty.logKatty
import io.github.danbrough.katty.messages.KattyMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.CoroutineContext
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val log = logKatty

abstract class KattyConnection(
  open val scope: CoroutineScope, override val key: CoroutineContext.Key<*> = KattyConnection
) : AutoCloseable, CoroutineContext.Element {

  companion object : CoroutineContext.Key<KattyConnection>

  protected val dispatcher = Dispatchers.Default.limitedParallelism(1, "KattyConnection")

  protected val outgoing = Channel<KattyMessage>(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  )

  protected val incoming = Channel<KattyMessage>(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  )

  protected var baseDelayMs: Long = 200L
  protected val maxDelayMs: Long = 30_000L
  protected val maxRetries: Int = 10

  protected fun calculateBackoffDelay(
    currentAttempt: Int, maxAttempts: Int = maxRetries
  ): Duration {
    if (maxAttempts != 0 && currentAttempt > maxAttempts) error("failed after $currentAttempt attempts")
    val exponentialDelay = min(
      maxDelayMs.toDouble(), baseDelayMs * 2.0.pow(currentAttempt)
    ).toLong()

    // Full Jitter: random value between 0 and exponentialDelay
    return Random.nextLong(0, exponentialDelay + 1).milliseconds
  }

}