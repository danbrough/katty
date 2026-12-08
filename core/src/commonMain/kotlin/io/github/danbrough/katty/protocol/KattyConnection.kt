package io.github.danbrough.katty.protocol

import io.github.danbrough.katty.KattyUtils
import io.github.danbrough.katty.logKatty
import io.github.danbrough.katty.messages.KattyMessage
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

private val log = logKatty

abstract class KattyConnection(
  open val scope: CoroutineScope,
  override val key: CoroutineContext.Key<*> = KattyConnection
) : AutoCloseable,
  CoroutineContext.Element {

  companion object : CoroutineContext.Key<KattyConnection>

  abstract val receiveChannel: ReceiveChannel<KattyMessage>
  abstract var sendChannel: SendChannel<KattyMessage>
  private val dispatcher = Dispatchers.Default.limitedParallelism(1, "KattyConnection")

  protected val outgoing = Channel<KattyMessage>(
    capacity = 10, onBufferOverflow = BufferOverflow.SUSPEND
  )


  protected var baseDelayMs: Long = 200L
  protected val maxDelayMs: Long = 30_000L
  protected val maxRetries: Int = 10

  protected fun calculateBackoffDelay(currentAttempt: Int): Long {
    val exponentialDelay = min(
      maxDelayMs.toDouble(), baseDelayMs * 2.0.pow(currentAttempt)
    ).toLong()

    // Full Jitter: random value between 0 and exponentialDelay
    return Random.nextLong(0, exponentialDelay + 1)
  }


  private fun start() {
    scope.launch(dispatcher) {
      log.trace { "KattyConnection[${KattyUtils.threadName()}]::start() coroutine:${currentCoroutineContext()[CoroutineName]}" }
      receiveChannel.consumeAsFlow().collect { msg ->
        log.trace { "received $msg on receiveChannel: coroutine:${currentCoroutineContext()[CoroutineName]}" }
      }
      log.warn { "START GOT HERE1" }
    }.invokeOnCompletion {
      log.error { "receive Channel flow done" }
    }
    log.warn { "START GOT HERE2" }
  }

  init {
    start()
  }
}