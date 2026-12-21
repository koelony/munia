package dev.munia.android

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProxySelector
import java.net.UnknownHostException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class GateReply(val status: Int, val body: String, val retryAfter: String? = null)
private const val HEDGE_AFTER_MS = 1200L

private val gateClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

/** Race read-only requests. The second uses its own connection pool even with HTTP/2. */
internal fun readAccountGate(
    request: Request, budgetMs: Long = ACCOUNT_GATE_BUDGET_MS,
    record: (Int, Long) -> Unit = { _, _ -> }, trace: (String) -> Unit = {},
): GateReply {
    val started = System.nanoTime()
    fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
    val done = LinkedBlockingQueue<Result<GateReply>>()
    val calls = mutableListOf<Call>()
    var pending = 0

    fun start(fresh: Boolean) {
        if (fresh) trace("second connection at ${elapsed()}ms")
        val client = gateClient.newBuilder()
            .proxySelector(ProxySelector.getDefault())
            .callTimeout((budgetMs - elapsed()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        if (fresh) client.connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        val call = client.build().newCall(request)
        calls += call
        pending++
        val sent = elapsed()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                record(0, elapsed() - sent)
                done.offer(Result.failure(e))
            }
            override fun onResponse(call: Call, response: Response) {
                record(response.code, elapsed() - sent)
                done.offer(runCatching {
                    response.use {
                        if (it.code != 200) trace("HTTP ${it.code}")
                        if (it.code in 500..599 || it.code == 408)
                            throw IOException("Account service unavailable")
                        // A denial is definitive as soon as its headers arrive.
                        GateReply(it.code, if (it.isSuccessful) it.body?.string().orEmpty() else "", it.header("Retry-After"))
                    }
                })
            }
        })
    }

    try {
        start(fresh = false)
        while (elapsed() < budgetMs) {
            val launchSecond = calls.size == 1
            val until = if (launchSecond) minOf(HEDGE_AFTER_MS, budgetMs) else budgetMs
            val result = done.poll((until - elapsed()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            if (result != null) {
                pending--
                val error = result.exceptionOrNull() ?: return result.getOrThrow()
                if (error !is IOException) throw error
                trace("transport ${error.javaClass.simpleName} after ${elapsed()}ms")
                val noRoute = error is ConnectException || error is NoRouteToHostException || error is UnknownHostException
                if (pending == 0 && (noRoute || !launchSecond)) break
            }
            if (launchSecond && elapsed() < budgetMs) start(fresh = true)
        }
        throw RelayException("account-offline: could not reach Koelony Cloud")
    } finally {
        calls.forEach(Call::cancel)
    }
}
