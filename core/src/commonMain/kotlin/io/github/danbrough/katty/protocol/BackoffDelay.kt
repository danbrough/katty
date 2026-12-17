package io.github.danbrough.katty.protocol

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class BackoffDelay(
  val maxAttempts: Int = DEFAULT_MAX_RETRIES,
  val baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
  val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS
) {
  companion object {
    const val DEFAULT_BASE_DELAY_MS: Long = 200L
    const val DEFAULT_MAX_DELAY_MS: Long = 30_000L
    const val DEFAULT_MAX_RETRIES: Int = 10
  }

  private var currentAttempt: Int = 0

  fun calculate(): Duration {
    if (maxAttempts != 0 && currentAttempt > maxAttempts) error("failed after $currentAttempt attempts")
    val exponentialDelay = min(
      maxDelayMs.toDouble(), baseDelayMs * 2.0.pow(currentAttempt)
    ).toLong()

    currentAttempt++

    // Full Jitter: random value between 0 and exponentialDelay
    return Random.nextLong(0, exponentialDelay + 1).milliseconds
  }

  suspend inline fun delay() = kotlinx.coroutines.delay(calculate())

  fun reset() {
    currentAttempt = 0
  }
}