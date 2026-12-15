package r3.graffiti.client

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

/**
 * Portable, single-file, zero-external-dependency Kotlin client for the Graffiti local HTTP + WebSocket API.
 *
 * Compatible with JVM (Java 11+) and Android (API 21+). Uses only standard `java.*` and `kotlin.*` APIs so
 * this file can be copied directly into standalone Kotlin programs or extensions.
 */
class GraffitiApiException(
	message: String,
	val statusCode: Int = -1,
	cause: Throwable? = null
) : RuntimeException(message, cause)

data class ConnectionInfo(
	val url: String,
	val token: String,
	val wsUrl: String? = null,
	val pid: Long? = null
)

data class IdentityEntry(
	val name: String,
	val key: String,
	val peerKey: String,
	val persistent: Boolean = false,
	val ignored: Boolean = false
)

data class CreatedIdentity(
	val name: String,
	val key: String,
	val peerKey: String,
	val persistent: Boolean = false
)

data class PeerEntry(
	val name: String,
	val key: String
)

data class MessageEntry(
	val key: String,
	val author: String,
	val authorKey: String,
	val recipient: String,
	val recipientKey: String,
	val fileTime: Long,
	val hasContent: Boolean,
	val ignored: Boolean,
	val name: String? = null,
	val size: Long? = null,
	val type: String? = null,
	val created: Long? = null
)

data class DecryptedMessageMeta(
	val key: String,
	val name: String,
	val size: Long,
	val type: String,
	val created: Long,
	val fileTime: Long,
	val hasContent: Boolean,
	val ignored: Boolean
)

data class SendResult(
	val key: String? = null,
	val commandId: String? = null,
	val sentTimestamp: Long? = null
)

data class DownloadedContent(
	val bytes: ByteArray,
	val contentType: String
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is DownloadedContent) return false
		return bytes.contentEquals(other.bytes) && contentType == other.contentType
	}

	override fun hashCode(): Int {
		var result = bytes.contentHashCode()
		result = 31 * result + contentType.hashCode()
		return result
	}
}

data class StreamDownloadResult(
	val bytesWritten: Long,
	val contentType: String
)

data class RawHttpResponse(
	val statusCode: Int,
	val headers: Map<String, List<String>>,
	val body: ByteArray
) {
	fun bodyText(): String = body.toString(Charsets.UTF_8)

	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is RawHttpResponse) return false
		return statusCode == other.statusCode &&
			headers == other.headers &&
			body.contentEquals(other.body)
	}

	override fun hashCode(): Int {
		var result = statusCode
		result = 31 * result + headers.hashCode()
		result = 31 * result + body.contentHashCode()
		return result
	}
}

sealed class GraffitiEvent {
	abstract val event: String
	abstract val raw: Map<String, Any?>

	data class Subscribed(
		val topics: List<String>,
		val includeLocal: Boolean,
		val includeMetaOnly: Boolean,
		override val raw: Map<String, Any?>
	) : GraffitiEvent() {
		override val event: String = "subscribed"
	}

	data class MessageReceived(
		val key: String,
		val author: String,
		val authorKey: String,
		val recipient: String,
		val recipientKey: String,
		val fileTime: Long,
		val hasContent: Boolean,
		val ignored: Boolean,
		val local: Boolean,
		val name: String? = null,
		val size: Long? = null,
		val type: String? = null,
		val created: Long? = null,
		override val raw: Map<String, Any?>
	) : GraffitiEvent() {
		override val event: String = "message_received"
	}

	data class Pong(
		val ts: Long,
		override val raw: Map<String, Any?>
	) : GraffitiEvent() {
		override val event: String = "pong"
	}

	data class ServerError(
		val error: String,
		override val raw: Map<String, Any?>
	) : GraffitiEvent() {
		override val event: String = "error"
	}

	data class Unknown(
		override val event: String,
		override val raw: Map<String, Any?>
	) : GraffitiEvent()
}

interface EventSubscription : Closeable {
	val isConnected: Boolean
	fun sendAction(action: Map<String, Any?>): Boolean
	fun subscribe(
		topics: Collection<String>,
		replace: Boolean = false,
		includeLocal: Boolean? = null,
		includeMetaOnly: Boolean? = null
	): Boolean

	fun unsubscribe(topics: Collection<String>? = null): Boolean
	fun listSubscriptions(): Boolean
	fun ping(): Boolean
	override fun close()
}

class GraffitiClient(
	private val explicitUrl: String? = null,
	private val explicitToken: String? = null,
	private val dir: File? = null,
	val connectTimeoutMs: Int = 10_000,
	val readTimeoutMs: Int = 30_000
) {
	@Volatile
	var url: String
		private set

	@Volatile
	var token: String
		private set

	init {
		val resolved = resolveConnection(explicitUrl, explicitToken, dir)
		url = resolved.url
		token = resolved.token
	}

	fun refreshConnection(): ConnectionInfo {
		val resolved = resolveConnection(explicitUrl, explicitToken, dir)
		url = resolved.url
		token = resolved.token
		return resolved
	}

	// ── Raw HTTP Escape Hatches ─────────────────────────────────────────────

	fun requestBytes(
		method: String,
		endpoint: String,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap(),
		body: ByteArray? = null,
		contentType: String? = null
	): RawHttpResponse {
		return executeStreaming(
			method = method,
			endpoint = endpoint,
			query = query,
			headers = headers,
			contentType = contentType,
			bodyLength = body?.size?.toLong(),
			bodyWriter = body?.let { bytes -> { out -> out.write(bytes) } }
		) { conn, status ->
			val respBody = readResponseBytes(conn, status)
			RawHttpResponse(
				statusCode = status,
				headers = normalizeHeaders(conn),
				body = respBody
			)
		}
	}

	fun requestJson(
		method: String = "GET",
		endpoint: String,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap(),
		jsonBody: Map<String, Any?>? = null,
		rawBody: ByteArray? = null,
		contentType: String? = null
	): Map<String, Any?> {
		val effectiveBody: ByteArray?
		val effectiveContentType: String?
		when {
			jsonBody != null -> {
				effectiveBody = MiniJson.stringify(jsonBody).toByteArray(Charsets.UTF_8)
				effectiveContentType = contentType ?: "application/json; charset=utf-8"
			}
			rawBody != null -> {
				effectiveBody = rawBody
				effectiveContentType = contentType
			}
			else -> {
				effectiveBody = null
				effectiveContentType = contentType
			}
		}

		val res = requestBytes(
			method = method,
			endpoint = endpoint,
			query = query,
			headers = headers,
			body = effectiveBody,
			contentType = effectiveContentType
		)
		return parseJsonApiResponse(endpoint, res.statusCode, res.bodyText())
	}

	fun getJson(
		endpoint: String,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap()
	): Map<String, Any?> = requestJson("GET", endpoint, query = query, headers = headers)

	fun postJson(
		endpoint: String,
		jsonBody: Map<String, Any?>? = null,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap()
	): Map<String, Any?> = requestJson("POST", endpoint, query = query, headers = headers, jsonBody = jsonBody)

	fun putJson(
		endpoint: String,
		jsonBody: Map<String, Any?>? = null,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap()
	): Map<String, Any?> = requestJson("PUT", endpoint, query = query, headers = headers, jsonBody = jsonBody)

	fun deleteJson(
		endpoint: String,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap()
	): Map<String, Any?> = requestJson("DELETE", endpoint, query = query, headers = headers)

	// ── Identities & Peers ──────────────────────────────────────────────────

	fun listIdentities(): List<IdentityEntry> {
		val data = getJson("/api/identities")
		return data.listProp("identities").map { item ->
			val obj = item.asJsonObject("identity entry")
			IdentityEntry(
				name = obj.str("name"),
				key = obj.str("key"),
				peerKey = obj.str("peerKey"),
				persistent = obj.bool("persistent", false),
				ignored = obj.bool("ignored", false)
			)
		}
	}

	fun createIdentity(persistent: Boolean = true): CreatedIdentity {
		val data = postJson("/api/identity/create", mapOf("persistent" to persistent))
		return CreatedIdentity(
			name = data.str("name"),
			key = data.str("key"),
			peerKey = data.str("peerKey"),
			persistent = data.bool("persistent", persistent)
		)
	}

	fun listPeers(): List<PeerEntry> {
		val data = getJson("/api/peers")
		return data.listProp("peers").map { item ->
			val obj = item.asJsonObject("peer entry")
			PeerEntry(
				name = obj.str("name"),
				key = obj.str("key")
			)
		}
	}

	// ── Messages & Content ──────────────────────────────────────────────────

	fun listMessages(
		recipient: String? = null,
		recipients: Collection<String>? = null,
		author: String? = null,
		authors: Collection<String>? = null,
		since: Long? = null,
		hasContent: Boolean? = null,
		includeMeta: Boolean? = null,
		limit: Int? = null
	): List<MessageEntry> {
		val query = LinkedHashMap<String, String?>()
		val recipientFilter = mergeFilter(recipient, recipients)
		if (recipientFilter != null) query["recipient"] = recipientFilter
		val authorFilter = mergeFilter(author, authors)
		if (authorFilter != null) query["author"] = authorFilter
		if (since != null) query["since"] = since.toString()
		if (hasContent != null) query["hasContent"] = hasContent.toString()
		if (includeMeta != null) query["includeMeta"] = includeMeta.toString()
		if (limit != null) query["limit"] = limit.toString()

		val data = getJson("/api/messages", query = query)
		return data.listProp("messages").map { item ->
			val obj = item.asJsonObject("message entry")
			MessageEntry(
				key = obj.str("key"),
				author = obj.str("author"),
				authorKey = obj.str("authorKey"),
				recipient = obj.str("recipient"),
				recipientKey = obj.str("recipientKey"),
				fileTime = obj.long("fileTime", 0L),
				hasContent = obj.bool("hasContent", false),
				ignored = obj.bool("ignored", false),
				name = obj.optStr("name"),
				size = obj.optLong("size"),
				type = obj.optStr("type"),
				created = obj.optLong("created")
			)
		}
	}

	fun getMessageMeta(key: String): DecryptedMessageMeta {
		val data = getJson("/api/message/meta", query = mapOf("key" to key))
		val meta = data["meta"]?.asJsonObject("meta")
			?: throw GraffitiApiException("Missing 'meta' object in response from /api/message/meta")
		return DecryptedMessageMeta(
			key = meta.str("key"),
			name = meta.str("name"),
			size = meta.long("size", 0L),
			type = meta.str("type"),
			created = meta.long("created", 0L),
			fileTime = meta.long("fileTime", 0L),
			hasContent = meta.bool("hasContent", false),
			ignored = meta.bool("ignored", false)
		)
	}

	fun downloadContent(key: String): DownloadedContent {
		val res = requestBytes("GET", "/api/content", query = mapOf("key" to key))
		if (res.statusCode !in 200..299) {
			throw GraffitiApiException(
				"HTTP ${res.statusCode} downloading content $key: ${res.bodyText().take(200)}",
				res.statusCode
			)
		}
		val contentType = headerFirstValue(res.headers, "content-type") ?: "application/octet-stream"
		return DownloadedContent(bytes = res.body, contentType = contentType)
	}

	fun downloadContentTo(key: String, output: OutputStream): StreamDownloadResult {
		return executeStreaming(
			method = "GET",
			endpoint = "/api/content",
			query = mapOf("key" to key)
		) { conn, status ->
			if (status !in 200..299) {
				val msg = readResponseBytes(conn, status).toString(Charsets.UTF_8).take(200)
				throw GraffitiApiException("HTTP $status downloading content $key: $msg", status)
			}
			val contentType = conn.contentType ?: "application/octet-stream"
			val bytesWritten = (conn.inputStream ?: ByteArray(0).inputStream()).use { inp ->
				copyStream(inp, output)
			}
			StreamDownloadResult(bytesWritten = bytesWritten, contentType = contentType)
		}
	}

	fun downloadContentTo(key: String, file: File): StreamDownloadResult {
		file.parentFile?.mkdirs()
		return FileOutputStream(file).buffered().use { out ->
			downloadContentTo(key, out)
		}
	}

	fun sendText(
		identityKey: String,
		peerKey: String,
		text: String,
		async: Boolean = false
	): SendResult {
		val query = LinkedHashMap<String, String?>()
		query["identityKey"] = identityKey
		query["peerKey"] = peerKey
		if (async) query["async"] = "true"

		val data = requestJson(
			method = "POST",
			endpoint = "/api/message/send/text",
			query = query,
			rawBody = text.toByteArray(Charsets.UTF_8),
			contentType = "text/plain; charset=utf-8"
		)
		return SendResult(
			key = data.optStr("key"),
			commandId = data.optStr("commandId"),
			sentTimestamp = data.optLong("sentTimestamp")
		)
	}

	fun sendFile(
		identityKey: String,
		peerKey: String,
		fileName: String,
		data: ByteArray,
		contentType: String = "application/octet-stream",
		async: Boolean = false
	): SendResult {
		val query = LinkedHashMap<String, String?>()
		query["identityKey"] = identityKey
		query["peerKey"] = peerKey
		query["file"] = fileName
		if (async) query["async"] = "true"

		val res = requestJson(
			method = "POST",
			endpoint = "/api/message/send/file",
			query = query,
			rawBody = data,
			contentType = contentType
		)
		return SendResult(
			key = res.optStr("key"),
			commandId = res.optStr("commandId"),
			sentTimestamp = res.optLong("sentTimestamp")
		)
	}

	fun sendFile(
		identityKey: String,
		peerKey: String,
		file: File,
		fileName: String = file.name,
		contentType: String = "application/octet-stream",
		async: Boolean = false
	): SendResult {
		if (!file.exists() || !file.isFile) {
			throw GraffitiApiException("File does not exist: ${file.absolutePath}")
		}
		val query = LinkedHashMap<String, String?>()
		query["identityKey"] = identityKey
		query["peerKey"] = peerKey
		query["file"] = fileName
		if (async) query["async"] = "true"

		val length = file.length()
		val raw = executeStreaming(
			method = "POST",
			endpoint = "/api/message/send/file",
			query = query,
			contentType = contentType,
			bodyLength = length,
			bodyWriter = { out ->
				FileInputStream(file).use { inp ->
					copyStream(inp, out)
				}
			}
		) { conn, status ->
			RawHttpResponse(
				statusCode = status,
				headers = normalizeHeaders(conn),
				body = readResponseBytes(conn, status)
			)
		}
		val parsed = parseJsonApiResponse("/api/message/send/file", raw.statusCode, raw.bodyText())
		return SendResult(
			key = parsed.optStr("key"),
			commandId = parsed.optStr("commandId"),
			sentTimestamp = parsed.optLong("sentTimestamp")
		)
	}

	fun sendFile(
		identityKey: String,
		peerKey: String,
		fileName: String,
		input: InputStream,
		contentLength: Long = -1L,
		contentType: String = "application/octet-stream",
		async: Boolean = false
	): SendResult {
		if (contentLength < 0L) {
			return sendFile(
				identityKey = identityKey,
				peerKey = peerKey,
				fileName = fileName,
				data = input.readBytes(),
				contentType = contentType,
				async = async
			)
		}

		val query = LinkedHashMap<String, String?>()
		query["identityKey"] = identityKey
		query["peerKey"] = peerKey
		query["file"] = fileName
		if (async) query["async"] = "true"

		val raw = executeStreaming(
			method = "POST",
			endpoint = "/api/message/send/file",
			query = query,
			contentType = contentType,
			bodyLength = contentLength,
			bodyWriter = { out ->
				copyExact(input, out, contentLength)
			}
		) { conn, status ->
			RawHttpResponse(
				statusCode = status,
				headers = normalizeHeaders(conn),
				body = readResponseBytes(conn, status)
			)
		}
		val parsed = parseJsonApiResponse("/api/message/send/file", raw.statusCode, raw.bodyText())
		return SendResult(
			key = parsed.optStr("key"),
			commandId = parsed.optStr("commandId"),
			sentTimestamp = parsed.optLong("sentTimestamp")
		)
	}

	// ── Real-Time Topic Events (/api/events WebSocket) ──────────────────────

	fun subscribeEvents(
		topics: Collection<String> = listOf("*"),
		includeLocal: Boolean = true,
		includeMetaOnly: Boolean = false,
		pingIntervalMs: Long = 30_000L,
		autoReconnect: Boolean = true,
		onOpen: ((EventSubscription) -> Unit)? = null,
		onEvent: (GraffitiEvent) -> Unit,
		onClose: ((code: Int, reason: String) -> Unit)? = null,
		onError: ((Throwable) -> Unit)? = null
	): EventSubscription {
		val sub = EventSubscriptionImpl(
			client = this,
			topics = if (topics.isEmpty()) listOf("*") else topics.toList(),
			includeLocal = includeLocal,
			includeMetaOnly = includeMetaOnly,
			pingIntervalMs = pingIntervalMs,
			autoReconnect = autoReconnect,
			onOpen = onOpen,
			onEvent = onEvent,
			onClose = onClose,
			onError = onError
		)
		sub.start()
		return sub
	}

	// ── Internal HTTP Helpers ───────────────────────────────────────────────

	private fun <T> executeStreaming(
		method: String,
		endpoint: String,
		query: Map<String, String?> = emptyMap(),
		headers: Map<String, String> = emptyMap(),
		contentType: String? = null,
		bodyLength: Long? = null,
		bodyWriter: ((OutputStream) -> Unit)? = null,
		responseHandler: (HttpURLConnection, Int) -> T
	): T {
		val targetUrl = buildHttpUrl(url, endpoint, query)
		val conn = (URI(targetUrl).toURL().openConnection() as HttpURLConnection)
		conn.requestMethod = method.uppercase(Locale.US)
		conn.connectTimeout = connectTimeoutMs
		conn.readTimeout = readTimeoutMs
		conn.useCaches = false
		conn.instanceFollowRedirects = false
		conn.setRequestProperty("Authorization", "Bearer $token")

		for ((k, v) in headers) {
			conn.setRequestProperty(k, v)
		}
		if (contentType != null) {
			conn.setRequestProperty("Content-Type", contentType)
		}

		val upperMethod = conn.requestMethod
		val hasBodyMethod = upperMethod == "POST" || upperMethod == "PUT" || upperMethod == "PATCH"
		if (bodyLength != null) {
			conn.doOutput = true
			conn.setFixedLengthStreamingMode(bodyLength)
			conn.outputStream.use { out ->
				if (bodyLength > 0L) {
					bodyWriter?.invoke(out)
				}
				out.flush()
			}
		} else if (hasBodyMethod) {
			// NanoHTTPD reads Content-Length directly and does not support chunked requests.
			conn.doOutput = true
			conn.setFixedLengthStreamingMode(0L)
			conn.outputStream.use { it.flush() }
		}

		try {
			val status = conn.responseCode
			return responseHandler(conn, status)
		} finally {
			conn.disconnect()
		}
	}

	private fun readResponseBytes(conn: HttpURLConnection, status: Int): ByteArray {
		val stream = if (status >= 400) {
			conn.errorStream
		} else {
			try {
				conn.inputStream
			} catch (_: IOException) {
				conn.errorStream
			}
		}
		return stream?.use { it.readBytes() } ?: ByteArray(0)
	}

	private fun normalizeHeaders(conn: HttpURLConnection): Map<String, List<String>> {
		val result = LinkedHashMap<String, List<String>>()
		for ((k, v) in conn.headerFields) {
			if (k != null && v != null) {
				result[k.lowercase(Locale.US)] = v.toList()
			}
		}
		return result
	}

	private fun headerFirstValue(headers: Map<String, List<String>>, name: String): String? {
		return headers[name.lowercase(Locale.US)]?.firstOrNull()
	}

	private fun parseJsonApiResponse(endpoint: String, statusCode: Int, text: String): Map<String, Any?> {
		val parsed = try {
			MiniJson.parseObject(text)
		} catch (e: Exception) {
			throw GraffitiApiException(
				"HTTP $statusCode from $endpoint: ${text.take(200)}",
				statusCode = statusCode,
				cause = e
			)
		}
		val ok = parsed["ok"] as? Boolean
		if (statusCode !in 200..299 || ok == false) {
			val errMsg = parsed.optStr("error")?.takeIf { it.isNotEmpty() }
				?: "HTTP $statusCode from $endpoint"
			throw GraffitiApiException(errMsg, statusCode = statusCode)
		}
		return parsed
	}

	companion object {
		fun fromDir(
			dir: File,
			connectTimeoutMs: Int = 10_000,
			readTimeoutMs: Int = 30_000
		): GraffitiClient = GraffitiClient(
			dir = dir,
			connectTimeoutMs = connectTimeoutMs,
			readTimeoutMs = readTimeoutMs
		)

		fun fromDir(
			dirPath: String,
			connectTimeoutMs: Int = 10_000,
			readTimeoutMs: Int = 30_000
		): GraffitiClient = fromDir(
			dir = File(dirPath),
			connectTimeoutMs = connectTimeoutMs,
			readTimeoutMs = readTimeoutMs
		)

		fun fromEnv(
			connectTimeoutMs: Int = 10_000,
			readTimeoutMs: Int = 30_000
		): GraffitiClient = GraffitiClient(
			connectTimeoutMs = connectTimeoutMs,
			readTimeoutMs = readTimeoutMs
		)

		fun resolveConnection(
			url: String? = null,
			token: String? = null,
			dir: File? = null
		): ConnectionInfo {
			val envUrl = System.getenv("GRAFFITI_API_URL")?.takeIf { it.isNotBlank() }
			val envToken = System.getenv("GRAFFITI_API_TOKEN")?.takeIf { it.isNotBlank() }

			var baseUrl = url?.takeIf { it.isNotBlank() } ?: envUrl
			var authToken = token?.takeIf { it.isNotBlank() } ?: envToken
			var wsUrl: String? = null
			var pid: Long? = null

			if ((baseUrl == null || authToken == null) && dir != null) {
				val apiJsonFile = File(dir, "api.json")
				if (!apiJsonFile.exists()) {
					throw GraffitiApiException("Discovery file not found: ${apiJsonFile.absolutePath}")
				}
				val info = MiniJson.parseObject(apiJsonFile.readText(Charsets.UTF_8))
				if (baseUrl == null) {
					val infoUrl = info.optStr("url")?.takeIf { it.isNotBlank() }
					val infoPort = info.optLong("port")
					baseUrl = infoUrl ?: infoPort?.let { "http://localhost:$it" }
				}
				if (authToken == null) {
					authToken = info.optStr("token")?.takeIf { it.isNotBlank() }
				}
				wsUrl = info.optStr("wsUrl")?.takeIf { it.isNotBlank() }
				pid = info.optLong("pid")
			}

			if (baseUrl.isNullOrBlank()) {
				throw GraffitiApiException(
					"Missing Graffiti API URL (pass url, dir, or set GRAFFITI_API_URL)"
				)
			}
			if (authToken.isNullOrBlank()) {
				throw GraffitiApiException(
					"Missing Graffiti API token (pass token, dir, or set GRAFFITI_API_TOKEN)"
				)
			}

			return ConnectionInfo(
				url = baseUrl.trimEnd('/'),
				token = authToken,
				wsUrl = wsUrl,
				pid = pid
			)
		}
	}
}

// ── Event Subscription & Minimal RFC 6455 WebSocket ─────────────────────────

private class EventSubscriptionImpl(
	private val client: GraffitiClient,
	private val topics: List<String>,
	private val includeLocal: Boolean,
	private val includeMetaOnly: Boolean,
	private val pingIntervalMs: Long,
	private val autoReconnect: Boolean,
	private val onOpen: ((EventSubscription) -> Unit)?,
	private val onEvent: (GraffitiEvent) -> Unit,
	private val onClose: ((code: Int, reason: String) -> Unit)?,
	private val onError: ((Throwable) -> Unit)?
) : EventSubscription {

	private val stopped = AtomicBoolean(false)
	private val stopLatch = CountDownLatch(1)
	private val socketLock = Any()

	@Volatile
	private var activeSocket: MinimalWebSocket? = null

	@Volatile
	private var workerThread: Thread? = null

	private var pingExecutor: ScheduledExecutorService? = null

	override val isConnected: Boolean
		get() = activeSocket?.isOpen == true

	fun start() {
		if (pingIntervalMs > 0L) {
			pingExecutor = Executors.newSingleThreadScheduledExecutor { r ->
				Thread(r, "GraffitiClient-WsPing").apply { isDaemon = true }
			}
		}
		val thread = Thread({ runLoop() }, "GraffitiClient-Events").apply {
			isDaemon = true
		}
		workerThread = thread
		thread.start()
	}

	private fun runLoop() {
		var backoffMs = 500L
		var pingFuture: ScheduledFuture<*>? = null

		while (!stopped.get()) {
			try {
				client.refreshConnection()
			} catch (t: Throwable) {
				safeOnError(t)
				if (!autoReconnect) break
				if (awaitBackoff(backoffMs)) break
				backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
				continue
			}

			val wsUrl = buildWsUrl(
				baseHttpUrl = client.url,
				endpoint = "/api/events",
				query = mapOf(
					"topics" to topics.joinToString(","),
					"includeLocal" to includeLocal.toString(),
					"includeMetaOnly" to includeMetaOnly.toString()
				)
			)

			var ws: MinimalWebSocket? = null
			var closeCode = 1006
			var closeReason = ""

			try {
				ws = MinimalWebSocket.connect(
					wsUrl = wsUrl,
					headers = mapOf("Authorization" to "Bearer ${client.token}"),
					connectTimeoutMs = client.connectTimeoutMs,
					readTimeoutMs = 0
				)
				if (stopped.get()) {
					ws.close(1000, "client shutdown")
					break
				}
				synchronized(socketLock) {
					activeSocket = ws
				}
				backoffMs = 500L

				if (pingIntervalMs > 0L) {
					val currentWs = ws
					pingFuture = pingExecutor?.scheduleWithFixedDelay(
						{
							if (!stopped.get() && currentWs.isOpen) {
								try {
									currentWs.sendText(MiniJson.stringify(mapOf("action" to "ping")))
								} catch (_: Throwable) {
								}
							}
						},
						pingIntervalMs,
						pingIntervalMs,
						TimeUnit.MILLISECONDS
					)
				}

				onOpen?.invoke(this)

				ws.readLoop(
					onText = { text ->
						try {
							val obj = MiniJson.parseObject(text)
							onEvent(parseGraffitiEvent(obj))
						} catch (t: Throwable) {
							safeOnError(t)
						}
					},
					onClosed = { code, reason ->
						closeCode = code
						closeReason = reason
					}
				)
			} catch (t: Throwable) {
				if (!stopped.get()) {
					safeOnError(t)
				}
			} finally {
				pingFuture?.cancel(false)
				pingFuture = null
				synchronized(socketLock) {
					if (activeSocket === ws) {
						activeSocket = null
					}
				}
				try {
					ws?.closeQuietly()
				} catch (_: Throwable) {
				}
				if (!stopped.get()) {
					try {
						onClose?.invoke(closeCode, closeReason)
					} catch (_: Throwable) {
					}
				}
			}

			if (!autoReconnect || stopped.get()) break
			if (awaitBackoff(backoffMs)) break
			backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
		}
	}

	private fun awaitBackoff(millis: Long): Boolean {
		return try {
			stopLatch.await(millis, TimeUnit.MILLISECONDS)
		} catch (_: InterruptedException) {
			true
		}
	}

	private fun safeOnError(t: Throwable) {
		try {
			onError?.invoke(t)
		} catch (_: Throwable) {
		}
	}

	override fun sendAction(action: Map<String, Any?>): Boolean {
		val ws = activeSocket ?: return false
		if (!ws.isOpen) return false
		return try {
			ws.sendText(MiniJson.stringify(action))
			true
		} catch (_: Throwable) {
			false
		}
	}

	override fun subscribe(
		topics: Collection<String>,
		replace: Boolean,
		includeLocal: Boolean?,
		includeMetaOnly: Boolean?
	): Boolean {
		val action = LinkedHashMap<String, Any?>()
		action["action"] = "subscribe"
		action["topics"] = topics.toList()
		action["replace"] = replace
		if (includeLocal != null) action["includeLocal"] = includeLocal
		if (includeMetaOnly != null) action["includeMetaOnly"] = includeMetaOnly
		return sendAction(action)
	}

	override fun unsubscribe(topics: Collection<String>?): Boolean {
		val action = LinkedHashMap<String, Any?>()
		action["action"] = "unsubscribe"
		if (topics != null) {
			action["topics"] = topics.toList()
		}
		return sendAction(action)
	}

	override fun listSubscriptions(): Boolean =
		sendAction(mapOf("action" to "list_subscriptions"))

	override fun ping(): Boolean =
		sendAction(mapOf("action" to "ping"))

	override fun close() {
		if (!stopped.compareAndSet(false, true)) return
		stopLatch.countDown()
		val ws = synchronized(socketLock) {
			activeSocket.also { activeSocket = null }
		}
		if (ws != null) {
			try {
				ws.close(1000, "client shutdown")
			} catch (_: Throwable) {
				ws.closeQuietly()
			}
		}
		pingExecutor?.shutdownNow()
		workerThread?.interrupt()
	}
}

private class MinimalWebSocket private constructor(
	private val socket: Socket,
	private val input: BufferedInputStream,
	private val output: OutputStream
) {
	private val closed = AtomicBoolean(false)
	private val closeSent = AtomicBoolean(false)
	private val writeLock = Any()
	private val random = SecureRandom()

	val isOpen: Boolean
		get() = !closed.get() && !socket.isClosed

	fun sendText(text: String) {
		sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
	}

	fun sendPong(payload: ByteArray) {
		sendFrame(OPCODE_PONG, payload)
	}

	fun close(code: Int = 1000, reason: String = "") {
		if (!closed.get() && closeSent.compareAndSet(false, true)) {
			try {
				val reasonBytes = reason.toByteArray(Charsets.UTF_8)
				val payload = ByteArray(2 + reasonBytes.size)
				payload[0] = ((code ushr 8) and 0xFF).toByte()
				payload[1] = (code and 0xFF).toByte()
				if (reasonBytes.isNotEmpty()) {
					System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
				}
				sendFrame(OPCODE_CLOSE, payload)
			} catch (_: Throwable) {
			}
		}
		closeQuietly()
	}

	fun closeQuietly() {
		closed.set(true)
		try {
			socket.close()
		} catch (_: Throwable) {
		}
	}

	private fun sendFrame(opcode: Int, payload: ByteArray) {
		if (closed.get()) throw IOException("WebSocket is closed")
		val mask = ByteArray(4)
		random.nextBytes(mask)

		synchronized(writeLock) {
			if (closed.get()) throw IOException("WebSocket is closed")
			val len = payload.size
			val header = ByteArrayOutputStream(14)
			header.write(0x80 or (opcode and 0x0F))
			when {
				len <= 125 -> {
					header.write(0x80 or len)
				}
				len <= 65_535 -> {
					header.write(0x80 or 126)
					header.write((len ushr 8) and 0xFF)
					header.write(len and 0xFF)
				}
				else -> {
					header.write(0x80 or 127)
					val longLen = len.toLong()
					for (shift in 56 downTo 0 step 8) {
						header.write(((longLen ushr shift) and 0xFF).toInt())
					}
				}
			}
			header.write(mask)
			output.write(header.toByteArray())

			if (len > 0) {
				val masked = ByteArray(len)
				for (i in 0 until len) {
					masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
				}
				output.write(masked)
			}
			output.flush()
		}
	}

	fun readLoop(
		onText: (String) -> Unit,
		onClosed: (code: Int, reason: String) -> Unit
	) {
		var fragmentedOpcode = -1
		val fragmentBuffer = ByteArrayOutputStream()

		while (isOpen) {
			val b0 = input.read()
			if (b0 == -1) {
				onClosed(1006, "EOF")
				return
			}
			val b1 = readByteOrEof(input)

			val fin = (b0 and 0x80) != 0
			val opcode = b0 and 0x0F
			val masked = (b1 and 0x80) != 0
			var payloadLen = (b1 and 0x7F).toLong()

			if (payloadLen == 126L) {
				val hi = readByteOrEof(input)
				val lo = readByteOrEof(input)
				payloadLen = ((hi shl 8) or lo).toLong()
			} else if (payloadLen == 127L) {
				var len = 0L
				for (i in 0 until 8) {
					len = (len shl 8) or readByteOrEof(input).toLong()
				}
				payloadLen = len
			}

			if (payloadLen < 0L || payloadLen > MAX_FRAME_BYTES) {
				throw IOException("WebSocket frame too large: $payloadLen")
			}

			val maskKey = if (masked) readExact(input, 4) else null
			val payload = readExact(input, payloadLen.toInt())
			if (maskKey != null) {
				for (i in payload.indices) {
					payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
				}
			}

			when (opcode) {
				OPCODE_PING -> {
					if (isOpen) {
						try {
							sendPong(payload)
						} catch (_: Throwable) {
						}
					}
				}
				OPCODE_PONG -> {
					// Keep-alive acknowledged
				}
				OPCODE_CLOSE -> {
					var code = 1000
					var reason = ""
					if (payload.size >= 2) {
						code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
						if (payload.size > 2) {
							reason = payload.copyOfRange(2, payload.size).toString(Charsets.UTF_8)
						}
					}
					if (closeSent.compareAndSet(false, true) && !socket.isClosed) {
						try {
							sendFrame(OPCODE_CLOSE, payload)
						} catch (_: Throwable) {
						}
					}
					closeQuietly()
					onClosed(code, reason)
					return
				}
				OPCODE_TEXT, OPCODE_BINARY -> {
					if (fin) {
						if (opcode == OPCODE_TEXT) {
							onText(payload.toString(Charsets.UTF_8))
						}
					} else {
						fragmentedOpcode = opcode
						fragmentBuffer.reset()
						fragmentBuffer.write(payload)
					}
				}
				OPCODE_CONTINUATION -> {
					if (fragmentedOpcode == -1) {
						throw IOException("Unexpected WebSocket continuation frame")
					}
					fragmentBuffer.write(payload)
					if (fin) {
						val complete = fragmentBuffer.toByteArray()
						val finalOpcode = fragmentedOpcode
						fragmentedOpcode = -1
						fragmentBuffer.reset()
						if (finalOpcode == OPCODE_TEXT) {
							onText(complete.toString(Charsets.UTF_8))
						}
					}
				}
			}
		}
	}

	companion object {
		private const val OPCODE_CONTINUATION = 0x0
		private const val OPCODE_TEXT = 0x1
		private const val OPCODE_BINARY = 0x2
		private const val OPCODE_CLOSE = 0x8
		private const val OPCODE_PING = 0x9
		private const val OPCODE_PONG = 0xA
		private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
		private const val MAX_FRAME_BYTES = 16 * 1024 * 1024L

		fun connect(
			wsUrl: String,
			headers: Map<String, String> = emptyMap(),
			connectTimeoutMs: Int = 10_000,
			readTimeoutMs: Int = 0
		): MinimalWebSocket {
			val uri = URI(wsUrl)
			val isTls = uri.scheme.equals("wss", ignoreCase = true)
			val host = uri.host ?: throw GraffitiApiException("Invalid WebSocket URL: $wsUrl")
			val port = if (uri.port != -1) uri.port else if (isTls) 443 else 80
			val pathAndQuery = buildString {
				val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
				append(rawPath)
				if (!uri.rawQuery.isNullOrEmpty()) {
					append('?').append(uri.rawQuery)
				}
			}

			val rawSocket = Socket()
			rawSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)
			val socket: Socket = if (isTls) {
				(SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(rawSocket, host, port, true)
			} else {
				rawSocket
			}

			try {
				socket.soTimeout = connectTimeoutMs
				val input = BufferedInputStream(socket.getInputStream())
				val output = socket.getOutputStream()

				val keyBytes = ByteArray(16)
				SecureRandom().nextBytes(keyBytes)
				val secKey = base64Encode(keyBytes)

				val hostHeader = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
				val hostWithPort = if ((isTls && port == 443) || (!isTls && port == 80)) {
					hostHeader
				} else {
					"$hostHeader:$port"
				}

				val req = StringBuilder()
					.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
					.append("Host: ").append(hostWithPort).append("\r\n")
					.append("Upgrade: websocket\r\n")
					.append("Connection: Upgrade\r\n")
					.append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
					.append("Sec-WebSocket-Version: 13\r\n")
				for ((k, v) in headers) {
					req.append(k).append(": ").append(v).append("\r\n")
				}
				req.append("\r\n")

				output.write(req.toString().toByteArray(Charsets.ISO_8859_1))
				output.flush()

				val statusLine = readHttpLine(input)
					?: throw GraffitiApiException("WebSocket handshake closed before status line")
				val statusCode = parseHttpStatusCode(statusLine)
				val respHeaders = LinkedHashMap<String, String>()
				while (true) {
					val line = readHttpLine(input)
						?: throw GraffitiApiException("WebSocket handshake closed before headers completed")
					if (line.isEmpty()) break
					val colon = line.indexOf(':')
					if (colon > 0) {
						val name = line.substring(0, colon).trim().lowercase(Locale.US)
						val value = line.substring(colon + 1).trim()
						respHeaders[name] = value
					}
				}

				if (statusCode != 101) {
					throw GraffitiApiException(
						"WebSocket handshake failed: HTTP $statusCode ($statusLine)",
						statusCode = statusCode
					)
				}

				val expectedAccept = computeWebSocketAccept(secKey)
				val actualAccept = respHeaders["sec-websocket-accept"]
				if (actualAccept != expectedAccept) {
					throw GraffitiApiException(
						"Invalid Sec-WebSocket-Accept from server (expected $expectedAccept, got $actualAccept)"
					)
				}

				socket.soTimeout = readTimeoutMs
				return MinimalWebSocket(socket, input, output)
			} catch (t: Throwable) {
				try {
					socket.close()
				} catch (_: Throwable) {
				}
				throw t
			}
		}

		private fun computeWebSocketAccept(secKey: String): String {
			val digest = MessageDigest.getInstance("SHA-1")
			val bytes = (secKey + WS_GUID).toByteArray(Charsets.ISO_8859_1)
			return base64Encode(digest.digest(bytes))
		}

		private fun readHttpLine(input: BufferedInputStream): String? {
			val baos = ByteArrayOutputStream()
			var sawAny = false
			while (true) {
				val b = input.read()
				if (b == -1) {
					return if (!sawAny) null else baos.toByteArray().toString(Charsets.ISO_8859_1)
				}
				sawAny = true
				if (b == '\n'.code) {
					val bytes = baos.toByteArray()
					val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
						bytes.size - 1
					} else {
						bytes.size
					}
					return String(bytes, 0, len, Charsets.ISO_8859_1)
				}
				baos.write(b)
			}
		}

		private fun parseHttpStatusCode(statusLine: String): Int {
			val parts = statusLine.split(' ')
			if (parts.size < 2) return -1
			return parts[1].toIntOrNull() ?: -1
		}

		private fun readByteOrEof(input: InputStream): Int {
			val b = input.read()
			if (b == -1) throw EOFException("Unexpected end of WebSocket stream")
			return b
		}

		private fun readExact(input: InputStream, count: Int): ByteArray {
			if (count == 0) return ByteArray(0)
			val buf = ByteArray(count)
			var offset = 0
			while (offset < count) {
				val read = input.read(buf, offset, count - offset)
				if (read == -1) throw EOFException("Unexpected end of WebSocket frame")
				offset += read
			}
			return buf
		}
	}
}

// ── Event & URL Utilities ───────────────────────────────────────────────────

private fun parseGraffitiEvent(obj: Map<String, Any?>): GraffitiEvent {
	return when (val eventName = obj.optStr("event") ?: "") {
		"subscribed" -> {
			val topics = (obj["topics"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
			GraffitiEvent.Subscribed(
				topics = topics,
				includeLocal = obj.bool("includeLocal", true),
				includeMetaOnly = obj.bool("includeMetaOnly", false),
				raw = obj
			)
		}
		"message_received" -> GraffitiEvent.MessageReceived(
			key = obj.str("key"),
			author = obj.optStr("author") ?: "",
			authorKey = obj.optStr("authorKey") ?: "",
			recipient = obj.optStr("recipient") ?: "",
			recipientKey = obj.optStr("recipientKey") ?: "",
			fileTime = obj.long("fileTime", 0L),
			hasContent = obj.bool("hasContent", false),
			ignored = obj.bool("ignored", false),
			local = obj.bool("local", false),
			name = obj.optStr("name"),
			size = obj.optLong("size"),
			type = obj.optStr("type"),
			created = obj.optLong("created"),
			raw = obj
		)
		"pong" -> GraffitiEvent.Pong(
			ts = obj.long("ts", 0L),
			raw = obj
		)
		"error" -> GraffitiEvent.ServerError(
			error = obj.optStr("error") ?: "Unknown server error",
			raw = obj
		)
		else -> GraffitiEvent.Unknown(
			event = eventName,
			raw = obj
		)
	}
}

private fun mergeFilter(single: String?, multiple: Collection<String>?): String? {
	val items = LinkedHashSet<String>()
	if (!single.isNullOrBlank()) {
		items.add(single.trim())
	}
	if (multiple != null) {
		for (item in multiple) {
			if (item.isNotBlank()) items.add(item.trim())
		}
	}
	return if (items.isEmpty()) null else items.joinToString(",")
}

private fun buildHttpUrl(baseUrl: String, endpoint: String, query: Map<String, String?>): String {
	val cleanBase = baseUrl.trimEnd('/')
	val cleanEndpoint = if (endpoint.startsWith("/")) endpoint else "/$endpoint"
	val qs = encodeQuery(query)
	return if (qs.isEmpty()) "$cleanBase$cleanEndpoint" else "$cleanBase$cleanEndpoint?$qs"
}

private fun buildWsUrl(baseHttpUrl: String, endpoint: String, query: Map<String, String?>): String {
	val uri = URI(baseHttpUrl.trimEnd('/'))
	val scheme = if (uri.scheme.equals("https", ignoreCase = true)) "wss" else "ws"
	val host = uri.host ?: throw GraffitiApiException("Invalid API URL: $baseHttpUrl")
	val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
	val portPart = if (uri.port != -1) ":${uri.port}" else ""
	val basePath = uri.rawPath?.trimEnd('/') ?: ""
	val cleanEndpoint = if (endpoint.startsWith("/")) endpoint else "/$endpoint"
	val qs = encodeQuery(query)
	val baseWs = "$scheme://$hostPart$portPart$basePath$cleanEndpoint"
	return if (qs.isEmpty()) baseWs else "$baseWs?$qs"
}

private fun encodeQuery(query: Map<String, String?>): String {
	if (query.isEmpty()) return ""
	val sb = StringBuilder()
	for ((k, v) in query) {
		if (v == null) continue
		if (sb.isNotEmpty()) sb.append('&')
		sb.append(urlEncode(k)).append('=').append(urlEncode(v))
	}
	return sb.toString()
}

private fun urlEncode(value: String): String =
	URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun copyStream(input: InputStream, output: OutputStream): Long {
	val buffer = ByteArray(16 * 1024)
	var total = 0L
	while (true) {
		val read = input.read(buffer)
		if (read == -1) break
		output.write(buffer, 0, read)
		total += read
	}
	return total
}

private fun copyExact(input: InputStream, output: OutputStream, expectedBytes: Long) {
	val buffer = ByteArray(16 * 1024)
	var remaining = expectedBytes
	while (remaining > 0L) {
		val toRead = if (remaining < buffer.size) remaining.toInt() else buffer.size
		val read = input.read(buffer, 0, toRead)
		if (read == -1) {
			throw EOFException("Stream ended after ${expectedBytes - remaining} bytes (expected $expectedBytes)")
		}
		output.write(buffer, 0, read)
		remaining -= read
	}
}

private val BASE64_ALPHABET =
	"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()

private fun base64Encode(data: ByteArray): String {
	if (data.isEmpty()) return ""
	val out = CharArray(((data.size + 2) / 3) * 4)
	var outIdx = 0
	var i = 0
	while (i < data.size) {
		val b0 = data[i++].toInt() and 0xFF
		val hasB1 = i < data.size
		val b1 = if (hasB1) data[i++].toInt() and 0xFF else 0
		val hasB2 = i < data.size
		val b2 = if (hasB2) data[i++].toInt() and 0xFF else 0

		out[outIdx++] = BASE64_ALPHABET[b0 ushr 2]
		out[outIdx++] = BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)]
		out[outIdx++] = if (hasB1) BASE64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '='
		out[outIdx++] = if (hasB2) BASE64_ALPHABET[b2 and 0x3F] else '='
	}
	return String(out)
}

// ── JSON Map Accessors ──────────────────────────────────────────────────────

@Suppress("UNCHECKED_CAST")
private fun Any?.asJsonObject(label: String): Map<String, Any?> {
	return this as? Map<String, Any?>
		?: throw GraffitiApiException("Expected JSON object for $label")
}

private fun Map<String, Any?>.listProp(key: String): List<Any?> {
	return this[key] as? List<*> ?: emptyList()
}

private fun Map<String, Any?>.optStr(key: String): String? {
	val v = this[key] ?: return null
	return v.toString()
}

private fun Map<String, Any?>.str(key: String): String {
	return optStr(key) ?: ""
}

private fun Map<String, Any?>.optLong(key: String): Long? {
	return when (val v = this[key]) {
		is Number -> v.toLong()
		is String -> v.toLongOrNull()
		else -> null
	}
}

private fun Map<String, Any?>.long(key: String, default: Long): Long =
	optLong(key) ?: default

private fun Map<String, Any?>.bool(key: String, default: Boolean): Boolean {
	return when (val v = this[key]) {
		is Boolean -> v
		is String -> when (v.lowercase(Locale.US)) {
			"true" -> true
			"false" -> false
			else -> default
		}
		else -> default
	}
}

// ── Embedded Zero-Dependency RFC 8259 JSON Parser & Serializer ──────────────

private object MiniJson {
	fun parseObject(json: String): Map<String, Any?> {
		val parser = Parser(json)
		val value = parser.parseRoot()
		val map = value as? Map<*, *>
			?: throw IllegalArgumentException("Expected JSON object")
		return map.entries.associate { (k, v) -> k.toString() to v }
	}

	fun stringify(value: Any?): String {
		val sb = StringBuilder()
		writeValue(sb, value)
		return sb.toString()
	}

	private fun writeValue(sb: StringBuilder, value: Any?) {
		when (value) {
			null -> sb.append("null")
			is Boolean -> sb.append(if (value) "true" else "false")
			is Number -> {
				if (value is Double && (value.isNaN() || value.isInfinite())) {
					sb.append("null")
				} else if (value is Float && (value.isNaN() || value.isInfinite())) {
					sb.append("null")
				} else {
					sb.append(value.toString())
				}
			}
			is String -> writeString(sb, value)
			is Char -> writeString(sb, value.toString())
			is Map<*, *> -> {
				sb.append('{')
				var first = true
				for ((k, v) in value) {
					if (k == null) continue
					if (!first) sb.append(',')
					first = false
					writeString(sb, k.toString())
					sb.append(':')
					writeValue(sb, v)
				}
				sb.append('}')
			}
			is Iterable<*> -> {
				sb.append('[')
				var first = true
				for (item in value) {
					if (!first) sb.append(',')
					first = false
					writeValue(sb, item)
				}
				sb.append(']')
			}
			is Array<*> -> {
				sb.append('[')
				for (i in value.indices) {
					if (i > 0) sb.append(',')
					writeValue(sb, value[i])
				}
				sb.append(']')
			}
			else -> writeString(sb, value.toString())
		}
	}

	private fun writeString(sb: StringBuilder, s: String) {
		sb.append('"')
		for (i in s.indices) {
			when (val ch = s[i]) {
				'"' -> sb.append("\\\"")
				'\\' -> sb.append("\\\\")
				'\b' -> sb.append("\\b")
				'\u000C' -> sb.append("\\f")
				'\n' -> sb.append("\\n")
				'\r' -> sb.append("\\r")
				'\t' -> sb.append("\\t")
				else -> {
					if (ch.code < 0x20) {
						sb.append("\\u")
						val hex = ch.code.toString(16).padStart(4, '0')
						sb.append(hex)
					} else {
						sb.append(ch)
					}
				}
			}
		}
		sb.append('"')
	}

	private class Parser(private val src: String) {
		private var pos = 0

		fun parseRoot(): Any? {
			skipWhitespace()
			val result = parseValue()
			skipWhitespace()
			if (pos < src.length) {
				throw IllegalArgumentException("Unexpected trailing character '${src[pos]}' at index $pos")
			}
			return result
		}

		private fun parseValue(): Any? {
			skipWhitespace()
			if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON at index $pos")
			return when (val ch = src[pos]) {
				'{' -> parseObject()
				'[' -> parseArray()
				'"' -> parseString()
				't' -> parseLiteral("true", true)
				'f' -> parseLiteral("false", false)
				'n' -> parseLiteral("null", null)
				'-', in '0'..'9' -> parseNumber()
				else -> throw IllegalArgumentException("Unexpected character '$ch' at index $pos")
			}
		}

		private fun parseObject(): Map<String, Any?> {
			expect('{')
			skipWhitespace()
			val map = LinkedHashMap<String, Any?>()
			if (peek() == '}') {
				pos++
				return map
			}
			while (true) {
				skipWhitespace()
				if (peek() != '"') {
					throw IllegalArgumentException("Expected object key string at index $pos")
				}
				val key = parseString()
				skipWhitespace()
				expect(':')
				val value = parseValue()
				map[key] = value
				skipWhitespace()
				when (val next = peek()) {
					',' -> pos++
					'}' -> {
						pos++
						return map
					}
					else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos, found '$next'")
				}
			}
		}

		private fun parseArray(): List<Any?> {
			expect('[')
			skipWhitespace()
			val list = ArrayList<Any?>()
			if (peek() == ']') {
				pos++
				return list
			}
			while (true) {
				list.add(parseValue())
				skipWhitespace()
				when (val next = peek()) {
					',' -> pos++
					']' -> {
						pos++
						return list
					}
					else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos, found '$next'")
				}
			}
		}

		private fun parseString(): String {
			expect('"')
			val sb = StringBuilder()
			while (pos < src.length) {
				val ch = src[pos++]
				when (ch) {
					'"' -> return sb.toString()
					'\\' -> {
						if (pos >= src.length) throw IllegalArgumentException("Unterminated escape sequence")
						when (val esc = src[pos++]) {
							'"' -> sb.append('"')
							'\\' -> sb.append('\\')
							'/' -> sb.append('/')
							'b' -> sb.append('\b')
							'f' -> sb.append('\u000C')
							'n' -> sb.append('\n')
							'r' -> sb.append('\r')
							't' -> sb.append('\t')
							'u' -> {
								if (pos + 4 > src.length) {
									throw IllegalArgumentException("Incomplete \\u escape at index $pos")
								}
								val hex = src.substring(pos, pos + 4)
								val codePoint = hex.toIntOrNull(16)
									?: throw IllegalArgumentException("Invalid \\u escape '\\u$hex'")
								sb.append(codePoint.toChar())
								pos += 4
							}
							else -> throw IllegalArgumentException("Invalid escape '\\$esc' at index ${pos - 1}")
						}
					}
					else -> {
						if (ch.code < 0x20) {
							throw IllegalArgumentException("Unescaped control character in JSON string at index ${pos - 1}")
						}
						sb.append(ch)
					}
				}
			}
			throw IllegalArgumentException("Unterminated JSON string")
		}

		private fun parseNumber(): Number {
			val start = pos
			if (src[pos] == '-') pos++
			if (pos >= src.length || src[pos] !in '0'..'9') {
				throw IllegalArgumentException("Invalid JSON number at index $start")
			}
			if (src[pos] == '0') {
				pos++
			} else {
				while (pos < src.length && src[pos] in '0'..'9') pos++
			}
			var isFloat = false
			if (pos < src.length && src[pos] == '.') {
				isFloat = true
				pos++
				if (pos >= src.length || src[pos] !in '0'..'9') {
					throw IllegalArgumentException("Invalid fraction in JSON number at index $pos")
				}
				while (pos < src.length && src[pos] in '0'..'9') pos++
			}
			if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
				isFloat = true
				pos++
				if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
				if (pos >= src.length || src[pos] !in '0'..'9') {
					throw IllegalArgumentException("Invalid exponent in JSON number at index $pos")
				}
				while (pos < src.length && src[pos] in '0'..'9') pos++
			}
			val numStr = src.substring(start, pos)
			return if (isFloat) {
				numStr.toDouble()
			} else {
				numStr.toLongOrNull() ?: numStr.toDouble()
			}
		}

		private fun parseLiteral(expected: String, value: Any?): Any? {
			if (!src.startsWith(expected, pos)) {
				throw IllegalArgumentException("Expected '$expected' at index $pos")
			}
			pos += expected.length
			return value
		}

		private fun skipWhitespace() {
			while (pos < src.length) {
				when (src[pos]) {
					' ', '\t', '\r', '\n' -> pos++
					else -> return
				}
			}
		}

		private fun peek(): Char? = if (pos < src.length) src[pos] else null

		private fun expect(expected: Char) {
			if (pos >= src.length || src[pos] != expected) {
				val found = if (pos < src.length) src[pos].toString() else "EOF"
				throw IllegalArgumentException("Expected '$expected' at index $pos, found '$found'")
			}
			pos++
		}
	}
}
