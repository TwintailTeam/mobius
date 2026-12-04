package app.twintaillauncher.mobius.net

import app.twintaillauncher.mobius.config.Config
import app.twintaillauncher.mobius.config.Yml
import app.twintaillauncher.mobius.lang.Eval
import app.twintaillauncher.mobius.lang.Parser
import app.twintaillauncher.mobius.manifest.javaBlank
import app.twintaillauncher.mobius.manifest.javaTrim
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.UncheckedIOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

class Api(httpConfig: Map<String, Any?>, private val auth: Map<String, Any?>, private val offlineDir: Path?) {
    private val retries = maxOf(1, Yml.integer(httpConfig, "retries", 3))
    private val retryDelayMs = Yml.integer(httpConfig, "retry_delay_ms", 750).toLong()
    private val headers = LinkedHashMap<String, String>()
    private val requestTimeout = Duration.ofMillis(Yml.integer(httpConfig, "request_timeout_ms", 60000).toLong())
    private val cache = ConcurrentHashMap<String, JsonObject>()
    private val elements = ConcurrentHashMap<String, JsonElement>()
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(Yml.integer(httpConfig, "connect_timeout_ms", 30000).toLong()))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    init {
        headers["User-Agent"] = Yml.string(httpConfig, "user_agent", "mobius/1.0")!!
        headers["Accept"] = "application/json"
        for ((key, value) in Yml.map(httpConfig, "headers")) headers[key] = value.toString()
    }

    fun fetchElement(cacheKey: String, name: String, endpoint: Map<String, Any?>, vars: Map<String, String>, params: Map<String, String>): JsonElement {
        elements[cacheKey]?.let { return it }
        val merged = HashMap(vars)
        merged.putAll(params)
        val body = if (offlineDir != null) readOfflineText(cacheKey) else requestText(name, endpoint, merged)
        return JsonParser.parseString(body).also { elements[cacheKey] = it }
    }

    fun fetch(cacheKey: String, name: String, endpoint: Map<String, Any?>, vars: Map<String, String>, params: Map<String, String>): JsonObject {
        cache[cacheKey]?.let { return it }
        val merged = HashMap(vars)
        merged.putAll(params)
        val body = if (offlineDir != null) parse(cacheKey, readOfflineText(cacheKey)) else parse(name, requestText(name, endpoint, merged))
        checkOk(name, endpoint, body)
        cache[cacheKey] = body
        return body
    }

    private fun readOfflineText(name: String): String {
        val file = offlineDir!!.resolve("$name.json")
        if (!Files.isRegularFile(file)) throw ApiException("offline mode: $file not found")
        try {
            return decode(Files.readAllBytes(file))
        } catch (e: IOException) {
            throw UncheckedIOException(e)
        }
    }

    private fun requestText(name: String, endpoint: Map<String, Any?>, vars: Map<String, String>): String {
        val url = Parser.expand(Yml.required(endpoint, "url", "source $name"), vars)!!
        val method = Yml.string(endpoint, "method", "GET")!!.uppercase(Locale.getDefault())
        val body = when (val raw = endpoint["body"]) {
            null -> ""
            is String -> Parser.expand(raw, vars)!!
            else -> Gson().toJson(Eval.json(Parser.deep(raw, vars)))
        }

        val builder = HttpRequest.newBuilder(URI.create(url))
        val merged = LinkedHashMap(headers)
        for ((key, value) in Yml.map(endpoint, "headers")) merged[key] = Parser.expand(value.toString(), vars)!!
        if (body.isNotEmpty()) merged.putIfAbsent("Content-Type", Yml.string(endpoint, "content_type", "application/json")!!)
        sign(Yml.map(endpoint, "auth").ifEmpty { auth }, vars, body, merged)
        merged.forEach { (k, v) -> builder.header(k, v) }

        val publisher = if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
        val request = builder.timeout(requestTimeout).method(method, publisher).build()
        var last: RuntimeException? = null
        var connectFailures = 0
        for (attempt in 1..retries) {
            var retryable = true
            var wait = retryDelayMs shl (attempt - 1)
            try {
                val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                val status = response.statusCode()
                if (status / 100 == 2) return decode(response.body())
                last = ApiException("$name: http $status from $url${reason(response)}")
                retryable = status / 100 == 5 || status in TRANSIENT_STATUSES
                wait = retryAfter(response, wait)
            } catch (e: HttpConnectTimeoutException) {
                last = ApiException("$name: ${e.message} ($url)", e)
                if (++connectFailures >= CONNECT_ATTEMPTS) throw last
                wait = 0
            } catch (e: IOException) {
                last = ApiException("$name: ${e.message}", e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ApiException("$name: interrupted", e)
            } catch (e: ApiException) {
                last = e
            }
            if (!retryable) throw last
            if (attempt < retries) sleep(wait)
        }
        throw last!!
    }

    fun dumpTo(dir: Path) {
        try {
            Files.createDirectories(dir)
            for ((key, value) in cache) Files.writeString(dir.resolve("$key.json"), value.toString())
            for ((key, value) in elements) Files.writeString(dir.resolve("$key.json"), value.toString())
        } catch (e: IOException) {
            throw UncheckedIOException(e)
        }
    }

    class ApiException : RuntimeException {
        constructor(message: String) : super(message)

        constructor(message: String, cause: Throwable) : super(message, cause)
    }

    companion object {
        private val TRANSIENT_STATUSES = setOf(403, 408, 425, 429)
        private const val MAX_RETRY_WAIT_MS = 30000L
        private const val MAX_REASON_CHARS = 300
        private const val CONNECT_ATTEMPTS = 3
        private val SPACES = Regex("\\s+")

        fun mergeHttp(global: Map<String, Any?>, provider: Map<String, Any?>): MutableMap<String, Any?> {
            val merged = LinkedHashMap(global)
            merged.putAll(provider)
            val headers = LinkedHashMap(Yml.map(global, "headers"))
            headers.putAll(Yml.map(provider, "headers"))
            if (headers.isNotEmpty()) merged["headers"] = headers
            return merged
        }

        fun check(name: String, endpoint: Map<String, Any?>, vars: Map<String, String>) {
            try {
                Parser.expand(Yml.required(endpoint, "url", "source $name"), vars)
                Parser.deep(endpoint["body"], vars)
                Parser.deep(endpoint["headers"], vars)
            } catch (e: Config.ConfigException) {
                throw Config.ConfigException("${Yml.where(endpoint)}: source $name: ${e.message}", e)
            }
        }

        private fun sign(auth: Map<String, Any?>, vars: Map<String, String>, body: String, headers: MutableMap<String, String>) {
            if (auth.isEmpty()) return
            val type = Yml.required(auth, "type", "auth")
            val header = Yml.string(auth, "header", "Authorization")!!
            when (type) {
                "none" -> headers.remove(header)
                "yostar_md5" -> headers[header] = yostarMd5(auth, vars, body)
                else -> throw Config.ConfigException("unknown auth type '$type'")
            }
        }

        private fun yostarMd5(auth: Map<String, Any?>, vars: Map<String, String>, body: String): String {
            val gameTag = Parser.expand(Yml.required(auth, "game_tag", "auth"), vars)
            val version = Parser.expand(Yml.required(auth, "version", "auth"), vars)
            val salt = Parser.expand(Yml.required(auth, "salt", "auth"), vars)
            val time = System.currentTimeMillis() / 1000
            val head = "{\"game_tag\":\"$gameTag\",\"time\":$time,\"version\":\"$version\"}"
            return "{\"head\":$head,\"sign\":\"${md5(head + body + salt)}\"}"
        }

        private fun md5(input: String): String = MessageDigest.getInstance("MD5").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }

        private fun reason(response: HttpResponse<ByteArray>): String {
            val server = response.headers().firstValue("Server").orElse("")
            var body = String(response.body()).replace(SPACES, " ").javaTrim()
            if (body.length > MAX_REASON_CHARS) body = body.substring(0, MAX_REASON_CHARS) + "..."
            return (if (server.isEmpty()) "" else " [server $server]") + (if (body.isEmpty()) "" else ": $body")
        }

        private fun retryAfter(response: HttpResponse<ByteArray>, fallback: Long): Long {
            val header = response.headers().firstValue("Retry-After").orElse("").javaTrim()
            if (header.isEmpty()) return fallback
            return try {
                minOf(header.toLong() * 1000L, MAX_RETRY_WAIT_MS)
            } catch (_: NumberFormatException) {
                fallback
            }
        }

        private fun decode(body: ByteArray): String {
            if (body.size > 1 && (body[0].toInt() and 0xff) == 0x1f && (body[1].toInt() and 0xff) == 0x8b) {
                try {
                    return GZIPInputStream(ByteArrayInputStream(body)).use { String(it.readAllBytes()) }
                } catch (e: IOException) {
                    throw ApiException("gzip response could not be read: ${e.message}", e)
                }
            }
            return String(body)
        }

        private fun parse(name: String, body: String): JsonObject {
            val parsed = JsonParser.parseString(body)
            if (!parsed.isJsonObject) throw ApiException("$name: response is not a json object")
            return parsed.asJsonObject
        }

        private fun checkOk(name: String, endpoint: Map<String, Any?>, body: JsonObject) {
            val expect = Yml.string(endpoint, "expect", "")!!
            if (expect.javaBlank() || Eval.test(expect, Eval.Element(body))) return
            val message = body.get("message")
            val said = if (message == null || message.isJsonNull) "" else ", message: " + if (message.isJsonPrimitive) message.asString else message.toString()
            throw ApiException("$name: response fails expect \"$expect\"$said")
        }

        private fun sleep(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
