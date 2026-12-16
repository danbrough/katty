package io.github.danbrough.katty.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.websocket.WebSockets

val defaultHttpClient: HttpClient by lazy {
  HttpClient(ktorClientFactory()) {
    install(WebSockets) {
      pingIntervalMillis = 15_000 // Send app-level ping frames every 15s
    }

    clientEngineConfig()
  }
}

/**
 * Default [HttpClientEngineFactory]
 */
expect fun ktorClientFactory(): HttpClientEngineFactory<*>

/**
 * Default [HttpClientEngineFactory]
 */
expect fun HttpClientConfig<HttpClientEngineConfig>.clientEngineConfig()
