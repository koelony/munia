package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** The small multilingual Whisper artifact shared with Munia Desktop's catalog. */
internal object ModelDownload {
    const val MODEL_NAME = "Whisper Small"
    private const val FILE = "ggml-small-q5_1.bin"
    private const val SIZE = 190_085_487L
    private const val HASH = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
    private const val ORIGIN = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var observer: (() -> Unit)? = null

    var progress: Int? = null
        private set
    var error: String? = null
        private set

    fun listen(listener: () -> Unit) { observer = listener }
    fun unlisten(listener: () -> Unit) { if (observer === listener) observer = null }

    private fun modelFile(context: Context) = File(context.filesDir, FILE)
    fun stored(context: Context) = modelFile(context).length() == SIZE

    fun start(context: Context) {
        if (progress != null || stored(context)) return
        val file = modelFile(context)
        error = null
        progress = 0
        observer?.invoke()
        worker.execute {
            val result = runCatching { download(file) }
            main.post {
                progress = null
                error = result.exceptionOrNull()?.message
                observer?.invoke()
            }
        }
    }

    private fun download(destination: File) {
        check((destination.parentFile?.usableSpace ?: 0L) >= SIZE + 20_000_000) {
            "Free at least 210 MB of storage and try again."
        }
        val connection = connect(URL(ORIGIN + FILE))
        try {
            check(connection.responseCode == 200) { "Model server returned HTTP ${connection.responseCode}." }
            val atomic = AtomicFile(destination)
            val output = atomic.startWrite()
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var percent = 0
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= SIZE) { "The model was larger than expected." }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val next = (total * 100 / SIZE).toInt().coerceAtMost(99)
                        if (next > percent) {
                            percent = next
                            main.post { progress = next; observer?.invoke() }
                        }
                    }
                }
                check(total == SIZE && hash.digest().hex() == HASH) { "The model failed its size or SHA-256 check." }
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw error
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun connect(start: URL): HttpsURLConnection {
        var url = start
        repeat(6) {
            require(url.protocol == "https") { "The model server redirected away from HTTPS." }
            val connection = (url.openConnection() as HttpsURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 25_000
            }
            try {
                if (connection.responseCode !in 300..399) return connection
                val location = checkNotNull(connection.getHeaderField("Location")) { "Missing model redirect location." }
                url = URL(url, location)
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
            connection.disconnect()
        }
        error("The model server redirected too many times.")
    }
}
