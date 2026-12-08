package io.github.danbrough.katty.demos

import io.github.danbrough.katty.BasicCommand
import io.github.danbrough.katty.KattyCommandContext
import io.github.danbrough.katty.logDemo
import io.github.danbrough.katty.shellContextRegisterProvider
import kotlin.coroutines.CoroutineContext

private val log = logDemo

val ChatDemoCommand = "chat" to object : BasicCommand(
  "chat ((server|client) start address port) | message [text])"
) {

  override suspend fun initialize() {
    shellContextRegisterProvider(ChatClient) {
      ChatClient()
    }
  }

  override suspend fun invoke(context: KattyCommandContext<List<String>>) {

  }
}

class ChatClient(override val key: CoroutineContext.Key<*> = ChatClient) : CoroutineContext.Element,
  AutoCloseable {
  companion object : CoroutineContext.Key<ChatClient>

  override fun close() {
    log.warn { "ChatClient::close()" }
  }
}



