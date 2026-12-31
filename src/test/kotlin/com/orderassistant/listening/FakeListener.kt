package com.orderassistant.listening

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

/** Stands in for the Ollama listener in integration tests: returns [answer], or throws when it is null. */
class FakeListener : Listener {
    override val name = "fake"
    var answer: String? = "hello"
    val calls = mutableListOf<Pair<Int, String?>>()

    override fun listen(audio: ByteArray, hint: String?): ListenResult {
        calls += audio.size to hint
        return ListenResult(answer ?: throw ListenerException("listener down"), convertMs = 40, listenMs = 1200)
    }
}

@TestConfiguration
class FakeListenerConfig {
    @Bean @Primary fun fakeListener() = FakeListener()
}
