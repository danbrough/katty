package io.github.danbrough.katty.protocol

import io.github.danbrough.katty.messages.KattyRequestMessage

abstract class KattyProtocol {

  suspend fun sendRequest(request: KattyRequestMessage) {

  }
}