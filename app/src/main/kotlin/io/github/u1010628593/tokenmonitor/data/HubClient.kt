package io.github.u1010628593.tokenmonitor.data

import io.github.u1010628593.tokenmonitor.core.HubOutcome
import io.github.u1010628593.tokenmonitor.core.SseBuffer
import io.github.u1010628593.tokenmonitor.core.classifySse
import io.github.u1010628593.tokenmonitor.core.classifyStatsResponse
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit

class HubClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val local = http.newBuilder().proxy(Proxy.NO_PROXY).build()
    private val streamHttp = http.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()
    private val localStream = streamHttp.newBuilder().proxy(Proxy.NO_PROXY).build()

    private fun transport(url: String, stream: Boolean = false): OkHttpClient {
        val loopback = url.startsWith("http://")
        return when {
            loopback && stream -> localStream
            loopback -> local
            stream -> streamHttp
            else -> http
        }
    }

    @Volatile
    private var streamCall: Call? = null

    data class Raw(val status: Int, val body: String)

    fun get(url: String, secret: String?): Raw {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
        if (!secret.isNullOrEmpty()) builder.header("Authorization", "Bearer $secret")
        transport(url).newCall(builder.build()).execute().use { response ->
            return Raw(response.code, response.body?.string().orEmpty())
        }
    }

    fun cancelStream() {
        streamCall?.cancel()
    }

    fun stream(url: String, secret: String, onEvent: (HubOutcome) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .header("Authorization", "Bearer $secret")
            .header("x-token-monitor-stream", "3")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", USER_AGENT)
            .build()
        val call = transport(url, stream = true).newCall(request)
        streamCall = call
        call.execute().use { response ->
            if (!response.isSuccessful) {
                onEvent(classifyStatsResponse(response.code, response.body?.string().orEmpty()))
                return
            }
            val source = response.body?.source() ?: return
            val buffer = SseBuffer()
            while (!call.isCanceled() && !source.exhausted()) {
                val line = source.readUtf8Line() ?: break
                buffer.append(line + "\n").forEach { event ->
                    classifySse(event.event, event.data)?.let(onEvent)
                }
            }
        }
    }

    private companion object {
        const val USER_AGENT = "TokenMonitorRemote/0.1"
    }
}
