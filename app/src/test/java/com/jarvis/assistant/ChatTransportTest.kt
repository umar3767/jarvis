package com.jarvis.assistant

import com.jarvis.assistant.agent.OpenAiCompatibleSession
import com.jarvis.assistant.agent.RateLimited
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.*

/** Real sockets with synthetic requests only. No change to production TLS or endpoints. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatTransportTest {
    private val frame = """data: {"choices":[{"delta":{"content":"Да."}}]}""" + "\n\n"

    private fun exchange(vararg codes: Int, stalled: Boolean = false, retry: String = "99999999999999999",
                         check: (OpenAiCompatibleSession) -> Unit) {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val release = CountDownLatch(1)
            val responder = FutureTask {
                for (code in codes) server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    assertTrue(input.readLine().startsWith("POST /chat/completions "))
                    var length = -1
                    while (true) {
                        val line = input.readLine()
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                    }
                    assertTrue(length in 1..8192)
                    repeat(length) { assertTrue(input.read() >= 0) }
                    val body = if (code == 200) frame + "data: [DONE]\n" else "PRIVATE"
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 $code Test\r\nConnection: close\r\nRetry-After: $retry\r\n" +
                        "Content-Length: ${body.toByteArray().size}\r\n\r\n").toByteArray())
                    output.write((if (stalled) frame else body).toByteArray())
                    output.flush()
                    if (stalled) release.await(5, TimeUnit.SECONDS)
                }
            }
            Thread(responder).start()
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(4, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val request = chain.request().newBuilder().url("http://127.0.0.1:${server.localPort}/chat/completions")
                        .removeHeader("Authorization").build()
                    chain.proceed(request)
                }.build()
            val preset = PROVIDERS.single { it.id == "groq" }
            val config = ProviderConfig(preset, preset.defaultBaseUrl, "fixture", "fixture", "", client)
            try {
                check(OpenAiCompatibleSession(config, "test", emptyList()))
                release.countDown()
                responder.get(5, TimeUnit.SECONDS)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun streamedReplyAndOneBoundedRetry() {
        exchange(429, 200, retry = "0.01") { chat ->
            val parts = mutableListOf<String>()
            assertEquals("Да.", chat.send("test", emptyList()) { parts.add(it) }.text)
            assertEquals(listOf("Да."), parts)
        }
    }

    @Test fun rejectedRequestsDoNotExposeResponseOrLoop() {
        for (code in listOf(401, 403, 408, 429, 500, 503)) exchange(code) { chat ->
            val failure = assertThrows(IOException::class.java) { chat.send("test", emptyList()) { fail() } }
            if (code == 429) assertTrue(failure is RateLimited) else assertTrue(failure.message!!.contains("$code"))
            assertFalse(failure.message!!.contains("PRIVATE"))
        }
    }

    @Test fun cancellationUnblocksAnIncompleteEventStream() {
        exchange(200, stalled = true) { chat ->
            val first = CountDownLatch(1)
            val task = FutureTask { chat.send("test", emptyList()) { first.countDown() } }
            Thread(task).start()
            try {
                assertTrue(first.await(3, TimeUnit.SECONDS))
                chat.cancel()
                val failure = assertThrows(ExecutionException::class.java) { task.get(2, TimeUnit.SECONDS) }
                assertTrue(failure.cause is IOException)
            } finally {
                chat.cancel()
            }
        }
    }
}
