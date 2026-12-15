package r3.graffiti

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import r3.http.HandlerFactory
import r3.http.WebServer
import r3.key.Key128
import r3.org.json.JSONArray
import r3.org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ClientApiEventsTest {

	private class WsInbox : WebSocket.Listener {
		val events = LinkedBlockingQueue<JSONObject>()
		private val buf = StringBuilder()

		override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*> {
			buf.append(data)
			if (last) {
				events.offer(JSONObject(buf.toString()))
				buf.clear()
			}
			webSocket.request(1)
			return CompletableFuture.completedFuture(null)
		}

		fun takeEvent(timeoutSec: Long = 5): JSONObject {
			return events.poll(timeoutSec, TimeUnit.SECONDS)
				?: throw AssertionError("Timed out waiting for WebSocket event")
		}

		fun takeMatching(timeoutSec: Long = 5, predicate: (JSONObject) -> Boolean): JSONObject {
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
			while (System.nanoTime() < deadline) {
				val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
				val evt = events.poll(remainingMs, TimeUnit.MILLISECONDS) ?: break
				if (predicate(evt)) return evt
			}
			throw AssertionError("Timed out waiting for matching WebSocket event")
		}
	}

	@Test
	fun testTopicSubscriptionsFiltersAndZeroByteUploads(@TempDir tempDir: File) {
		val token = "test-api-token"
		val p2p = GraffitiP2P(tempDir)
		val server = WebServer("localhost", 0, p2p.tmpDir)
		val auth = HandlerFactory.createAuthHandler(Key128.randomKey(), apiTokens = setOf(token))
		val api = GraffitiAPI(p2p) { json ->
			server.sendToAllWebSockets(json.toString())
		}
		server.handlers.add(HandlerFactory.createHostOriginHandler())
		server.handlers.add(auth)
		server.handlers.add(api)
		server.webSocketListeners.add(api.eventHub)

		server.start(0, false)
		val port = server.listeningPort
		val baseUrl = "http://localhost:$port"
		val http = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(5))
			.build()

		fun postJson(path: String, body: String = ""): JSONObject {
			val req = HttpRequest.newBuilder(URI("$baseUrl$path"))
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build()
			val res = http.send(req, HttpResponse.BodyHandlers.ofString())
			assertEquals(200, res.statusCode())
			return JSONObject(res.body())
		}

		fun getJson(path: String): JSONObject {
			val req = HttpRequest.newBuilder(URI("$baseUrl$path"))
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.GET()
				.build()
			val res = http.send(req, HttpResponse.BodyHandlers.ofString())
			assertEquals(200, res.statusCode())
			return JSONObject(res.body())
		}

		try {
			// 1. Create identities via HTTP API and verify string keys + peerKey
			val senderRes = postJson("/api/identity/create", "{\"persistent\":true}")
			assertTrue(senderRes.getBoolean("ok"))
			val senderKey = senderRes.getString("key")
			assertTrue(senderKey.isNotEmpty())
			assertTrue(senderRes.getString("peerKey").isNotEmpty())
			assertTrue(senderRes.getBoolean("persistent"))

			val topicARes = postJson("/api/identity/create", "{\"persistent\":true}")
			val topicAKey = topicARes.getString("key")
			val topicAPeerKey = topicARes.getString("peerKey")

			val topicBRes = postJson("/api/identity/create", "{\"persistent\":true}")
			val topicBKey = topicBRes.getString("key")
			val topicBPeerKey = topicBRes.getString("peerKey")

			// 2. Unauthorized WebSocket connection to /api/events fails
			val unauthFuture = http.newWebSocketBuilder()
				.buildAsync(URI("ws://localhost:$port/api/events?topics=$topicAKey"), WsInbox())
			val unauthEx = assertThrows(ExecutionException::class.java) {
				unauthFuture.get(5, TimeUnit.SECONDS)
			}
			assertNotNull(unauthEx.cause)

			// 3. Connect two authorized WebSockets:
			//    wsA: subscribed to topicA (includeLocal = true)
			//    wsNoLocal: subscribed to * with includeLocal = false
			val inboxA = WsInbox()
			val wsA = http.newWebSocketBuilder()
				.header("Authorization", "Bearer $token")
				.buildAsync(URI("ws://localhost:$port/api/events?topics=${URLEncoder.encode(topicAKey, StandardCharsets.UTF_8)}"), inboxA)
				.get(5, TimeUnit.SECONDS)

			val inboxNoLocal = WsInbox()
			val wsNoLocal = http.newWebSocketBuilder()
				.header("Authorization", "Bearer $token")
				.buildAsync(URI("ws://localhost:$port/api/events?topics=*&includeLocal=false"), inboxNoLocal)
				.get(5, TimeUnit.SECONDS)

			val subAckA = inboxA.takeEvent()
			assertEquals("subscribed", subAckA.getString("event"))
			assertEquals(listOf(topicAKey), (0 until subAckA.getJSONArray("topics").length()).map { subAckA.getJSONArray("topics").getString(it) })
			assertTrue(subAckA.getBoolean("includeLocal"))

			val subAckNoLocal = inboxNoLocal.takeEvent()
			assertEquals("subscribed", subAckNoLocal.getString("event"))
			assertFalse(subAckNoLocal.getBoolean("includeLocal"))

			// 4. Send message to topicB -> wsA must NOT receive it
			val sendBReq = HttpRequest.newBuilder(
				URI("$baseUrl/api/message/send/text?identityKey=${URLEncoder.encode(senderKey, StandardCharsets.UTF_8)}&peerKey=${URLEncoder.encode(topicBPeerKey, StandardCharsets.UTF_8)}")
			)
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.POST(HttpRequest.BodyPublishers.ofString("hello topic B"))
				.build()
			val sendBRes = JSONObject(http.send(sendBReq, HttpResponse.BodyHandlers.ofString()).body())
			assertTrue(sendBRes.getBoolean("ok"))

			// 5. Send file with spaces & '+' in filename to topicA -> wsA receives it immediately
			val specialFileName = "a+b (1).txt"
			val encodedFileName = URLEncoder.encode(specialFileName, StandardCharsets.UTF_8).replace("+", "%20")
			val fileBytes = "payload-for-topic-a".toByteArray(StandardCharsets.UTF_8)
			val sendAReq = HttpRequest.newBuilder(
				URI("$baseUrl/api/message/send/file?identityKey=${URLEncoder.encode(senderKey, StandardCharsets.UTF_8)}&peerKey=${URLEncoder.encode(topicAPeerKey, StandardCharsets.UTF_8)}&file=$encodedFileName")
			)
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.header("Content-Type", "text/plain")
				.POST(HttpRequest.BodyPublishers.ofByteArray(fileBytes))
				.build()
			val sendARes = JSONObject(http.send(sendAReq, HttpResponse.BodyHandlers.ofString()).body())
			assertTrue(sendARes.getBoolean("ok"))
			val msgAKey = sendARes.getString("key")

			val evtA = inboxA.takeEvent()
			assertEquals("message_received", evtA.getString("event"))
			assertEquals(msgAKey, evtA.getString("key"))
			assertEquals(topicAKey, evtA.getString("recipientKey"))
			assertEquals(specialFileName, evtA.getString("name"))
			assertEquals(fileBytes.size.toLong(), evtA.getLong("size"))
			assertTrue(evtA.getBoolean("hasContent"))
			assertTrue(evtA.getBoolean("local"))

			// Download content back and verify exact bytes
			val dlReq = HttpRequest.newBuilder(URI("$baseUrl/api/content?key=${URLEncoder.encode(msgAKey, StandardCharsets.UTF_8)}"))
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.GET()
				.build()
			val dlRes = http.send(dlReq, HttpResponse.BodyHandlers.ofByteArray())
			assertEquals(200, dlRes.statusCode())
			assertArrayEquals(fileBytes, dlRes.body())

			// 6. Send 0-byte file to topicA
			val zeroReq = HttpRequest.newBuilder(
				URI("$baseUrl/api/message/send/file?identityKey=${URLEncoder.encode(senderKey, StandardCharsets.UTF_8)}&peerKey=${URLEncoder.encode(topicAPeerKey, StandardCharsets.UTF_8)}&file=empty.bin")
			)
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.POST(HttpRequest.BodyPublishers.noBody())
				.build()
			val zeroHttpRes = http.send(zeroReq, HttpResponse.BodyHandlers.ofString())
			assertEquals(200, zeroHttpRes.statusCode())
			val zeroJson = JSONObject(zeroHttpRes.body())
			assertTrue(zeroJson.getBoolean("ok"))
			val zeroKey = zeroJson.getString("key")

			val evtZero = inboxA.takeEvent()
			assertEquals(zeroKey, evtZero.getString("key"))
			assertEquals("empty.bin", evtZero.getString("name"))
			assertEquals(0L, evtZero.getLong("size"))
			assertTrue(evtZero.getBoolean("hasContent"))

			val dlZeroReq = HttpRequest.newBuilder(URI("$baseUrl/api/content?key=${URLEncoder.encode(zeroKey, StandardCharsets.UTF_8)}"))
				.timeout(Duration.ofSeconds(10))
				.header("Authorization", "Bearer $token")
				.GET()
				.build()
			val dlZeroRes = http.send(dlZeroReq, HttpResponse.BodyHandlers.ofByteArray())
			assertEquals(200, dlZeroRes.statusCode())
			assertEquals(0, dlZeroRes.body().size)

			// Verify wsNoLocal received NO message_received events for local sends
			assertNull(inboxNoLocal.events.poll(200, TimeUnit.MILLISECONDS))

			// 7. Dynamic WebSocket actions: ping, subscribe topicB, unsubscribe topicA
			wsA.sendText(JSONObject().put("action", "ping").toString(), true).get(5, TimeUnit.SECONDS)
			val pong = inboxA.takeMatching { it.optString("event") == "pong" }
			assertTrue(pong.getLong("ts") > 0)

			wsA.sendText(
				JSONObject()
					.put("action", "subscribe")
					.put("topics", JSONArray().put(topicBKey))
					.toString(),
				true
			).get(5, TimeUnit.SECONDS)
			val sub2 = inboxA.takeMatching { it.optString("event") == "subscribed" }
			val topics2 = (0 until sub2.getJSONArray("topics").length()).map { sub2.getJSONArray("topics").getString(it) }.toSet()
			assertEquals(setOf(topicAKey, topicBKey), topics2)

			wsA.sendText(
				JSONObject()
					.put("action", "unsubscribe")
					.put("topics", JSONArray().put(topicAKey))
					.toString(),
				true
			).get(5, TimeUnit.SECONDS)
			val sub3 = inboxA.takeMatching { it.optString("event") == "subscribed" }
			val topics3 = (0 until sub3.getJSONArray("topics").length()).map { sub3.getJSONArray("topics").getString(it) }.toSet()
			assertEquals(setOf(topicBKey), topics3)

			// 8. Filtered /api/messages queries
			val filteredA = getJson(
				"/api/messages?recipient=${URLEncoder.encode(topicAKey, StandardCharsets.UTF_8)}&hasContent=true&includeMeta=true"
			)
			assertTrue(filteredA.getBoolean("ok"))
			val msgsA = filteredA.getJSONArray("messages")
			assertEquals(2, msgsA.length())
			assertEquals(specialFileName, msgsA.getJSONObject(0).getString("name"))
			assertEquals("empty.bin", msgsA.getJSONObject(1).getString("name"))

			val firstTime = msgsA.getJSONObject(0).getLong("fileTime")
			val sinceA = getJson(
				"/api/messages?recipient=${URLEncoder.encode(topicAKey, StandardCharsets.UTF_8)}&since=$firstTime&includeMeta=true"
			)
			val msgsSince = sinceA.getJSONArray("messages")
			assertEquals(1, msgsSince.length())
			assertEquals(zeroKey, msgsSince.getJSONObject(0).getString("key"))

			val limitA = getJson(
				"/api/messages?recipient=${URLEncoder.encode(topicAKey, StandardCharsets.UTF_8)}&limit=1&includeMeta=true"
			)
			val msgsLimit = limitA.getJSONArray("messages")
			assertEquals(1, msgsLimit.length())
			assertEquals(zeroKey, msgsLimit.getJSONObject(0).getString("key"))

			wsA.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS)
			wsNoLocal.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS)
		} finally {
			server.stop()
		}
	}
}
