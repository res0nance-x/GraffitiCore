package r3.graffiti

import r3.http.WebSocketClient
import r3.http.WebSocketListener
import r3.io.log
import r3.org.json.JSONArray
import r3.org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class ApiEventHub : WebSocketListener {
	data class ClientSubscription(
		val client: WebSocketClient,
		@Volatile var topics: Set<String> = emptySet(),
		@Volatile var includeLocal: Boolean = true,
		@Volatile var includeMetaOnly: Boolean = false
	)

	private val clients = ConcurrentHashMap<String, ClientSubscription>()

	override fun accepts(path: String): Boolean = path == "/api/events"

	override fun onOpen(client: WebSocketClient) {
		val param = client.header.optJSONObject("param")
		val rawTopics = param?.opt("topics")
			?: param?.opt("topic")
			?: param?.opt("recipient")
			?: client.header.opt("topics")
			?: client.header.opt("topic")
			?: client.header.opt("recipient")
		val initialTopics = parseTopics(rawTopics)

		val rawIncludeLocal = param?.opt("includeLocal") ?: client.header.opt("includeLocal")
		val includeLocal = parseBoolean(rawIncludeLocal, default = true)

		val rawIncludeMetaOnly = param?.opt("includeMetaOnly") ?: client.header.opt("includeMetaOnly")
		val includeMetaOnly = parseBoolean(rawIncludeMetaOnly, default = false)

		val sub = ClientSubscription(
			client = client,
			topics = initialTopics,
			includeLocal = includeLocal,
			includeMetaOnly = includeMetaOnly
		)
		clients[client.id] = sub
		client.sendAsync(buildSubscriptionAck(sub).toString())
	}

	override fun onMessage(client: WebSocketClient, text: String) {
		val sub = clients[client.id] ?: return
		val msg = try {
			JSONObject(text)
		} catch (e: Exception) {
			client.sendAsync(
				JSONObject()
					.put("event", "error")
					.put("error", "Invalid JSON message: ${e.message}")
					.toString()
			)
			return
		}

		when (val action = msg.optString("action", "")) {
			"subscribe" -> {
				val replace = msg.optBoolean("replace", false)
				if (msg.has("topics") || msg.has("topic") || msg.has("recipient")) {
					val raw = when {
						msg.has("topics") -> msg.opt("topics")
						msg.has("topic") -> msg.opt("topic")
						else -> msg.opt("recipient")
					}
					val parsed = parseTopics(raw)
					sub.topics = if (replace) parsed else sub.topics + parsed
				} else if (replace) {
					sub.topics = emptySet()
				}
				if (msg.has("includeLocal")) {
					sub.includeLocal = parseBoolean(msg.opt("includeLocal"), sub.includeLocal)
				}
				if (msg.has("includeMetaOnly")) {
					sub.includeMetaOnly = parseBoolean(msg.opt("includeMetaOnly"), sub.includeMetaOnly)
				}
				client.sendAsync(buildSubscriptionAck(sub).toString())
			}

			"unsubscribe" -> {
				if (msg.has("topics") || msg.has("topic") || msg.has("recipient")) {
					val raw = when {
						msg.has("topics") -> msg.opt("topics")
						msg.has("topic") -> msg.opt("topic")
						else -> msg.opt("recipient")
					}
					val toRemove = parseTopics(raw)
					sub.topics = sub.topics - toRemove
				} else {
					sub.topics = emptySet()
				}
				client.sendAsync(buildSubscriptionAck(sub).toString())
			}

			"list_subscriptions" -> {
				client.sendAsync(buildSubscriptionAck(sub).toString())
			}

			"ping" -> {
				client.sendAsync(
					JSONObject()
						.put("event", "pong")
						.put("ts", System.currentTimeMillis())
						.toString()
				)
			}

			else -> {
				client.sendAsync(
					JSONObject()
						.put("event", "error")
						.put("error", "Unknown action '$action'")
						.toString()
				)
			}
		}
	}

	override fun onClose(client: WebSocketClient) {
		clients.remove(client.id)
	}

	fun publishMessageReceived(event: JSONObject) {
		val recipientKey = event.optString("recipientKey", "")
		val hasContent = event.optBoolean("hasContent", false)
		val local = event.optBoolean("local", false)
		val payload = event.toString()

		for (sub in clients.values) {
			if (!sub.client.isOpen) continue
			val topics = sub.topics
			if (topics.isEmpty()) continue
			if ("*" !in topics && recipientKey !in topics) continue
			if (local && !sub.includeLocal) continue
			if (!hasContent && !sub.includeMetaOnly) continue
			try {
				sub.client.sendAsync(payload)
			} catch (e: Exception) {
				log("ApiEventHub: failed sending event to ${sub.client.id}: ${e.message}")
			}
		}
	}

	fun subscriberCount(): Int = clients.size

	private fun buildSubscriptionAck(sub: ClientSubscription): JSONObject {
		return JSONObject()
			.put("event", "subscribed")
			.put("topics", JSONArray(sub.topics.sorted()))
			.put("includeLocal", sub.includeLocal)
			.put("includeMetaOnly", sub.includeMetaOnly)
	}

	private fun parseTopics(raw: Any?): Set<String> {
		val result = LinkedHashSet<String>()
		when (raw) {
			is JSONArray -> {
				for (i in 0 until raw.length()) {
					val item = raw.optString(i, "").trim()
					if (item.isNotEmpty()) {
						item.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { result.add(it) }
					}
				}
			}
			is String -> {
				raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { result.add(it) }
			}
		}
		return result
	}

	private fun parseBoolean(raw: Any?, default: Boolean): Boolean {
		return when (raw) {
			is Boolean -> raw
			is String -> when (raw.trim().lowercase()) {
				"true", "1", "yes" -> true
				"false", "0", "no" -> false
				else -> default
			}
			else -> default
		}
	}
}
