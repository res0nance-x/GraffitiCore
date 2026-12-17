package r3.graffiti

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import r3.graffiti.client.GraffitiApiException
import r3.graffiti.client.GraffitiClient
import r3.graffiti.client.GraffitiEvent
import r3.http.HandlerFactory
import r3.http.WebServer
import r3.key.Key128
import r3.org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class GraffitiClientTest {

	private data class RunningServer(
		val p2p: GraffitiP2P,
		val server: WebServer,
		val port: Int,
		val token: String
	) {
		fun stop() {
			server.stop()
			p2p.shutdown()
		}
	}

	private fun startTestServer(dataDir: File, token: String = "test-kotlin-client-token"): RunningServer {
		dataDir.mkdirs()
		val p2p = GraffitiP2P(dataDir)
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
		return RunningServer(p2p, server, server.listeningPort, token)
	}

	private fun writeApiJson(dir: File, port: Int, token: String) {
		val obj = JSONObject()
			.put("port", port)
			.put("url", "http://localhost:$port/")
			.put("wsUrl", "ws://localhost:$port/api/events")
			.put("token", token)
			.put("pid", ProcessHandle.current().pid())
		File(dir, "api.json").writeText(obj.toString(2), Charsets.UTF_8)
	}

	private fun <T> pollMatching(
		queue: LinkedBlockingQueue<T>,
		timeoutSec: Long = 10,
		predicate: (T) -> Boolean
	): T {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
		while (System.nanoTime() < deadline) {
			val remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
			val item = queue.poll(remMs, TimeUnit.MILLISECONDS) ?: break
			if (predicate(item)) return item
		}
		throw AssertionError("Timed out waiting for matching item in queue")
	}

	@Test
	fun testConnectionResolutionAndRefresh(@TempDir tempDir: File) {
		// Missing dir / api.json
		assertThrows(GraffitiApiException::class.java) {
			GraffitiClient.fromDir(tempDir)
		}

		// Missing URL or token
		assertThrows(GraffitiApiException::class.java) {
			GraffitiClient(explicitUrl = "http://localhost:8080")
		}
		assertThrows(GraffitiApiException::class.java) {
			GraffitiClient(explicitToken = "secret")
		}

		// Explicit URL strips trailing slash
		val explicit = GraffitiClient(explicitUrl = "http://localhost:9999///", explicitToken = "abc")
		assertEquals("http://localhost:9999", explicit.url)
		assertEquals("abc", explicit.token)

		// Discovery via api.json & refreshConnection()
		writeApiJson(tempDir, 8765, "tok-1")
		val client = GraffitiClient.fromDir(tempDir)
		assertEquals("http://localhost:8765", client.url)
		assertEquals("tok-1", client.token)

		writeApiJson(tempDir, 9876, "tok-2")
		val refreshed = client.refreshConnection()
		assertEquals("http://localhost:9876", refreshed.url)
		assertEquals("tok-2", refreshed.token)
		assertEquals("http://localhost:9876", client.url)
		assertEquals("tok-2", client.token)
	}

	@Test
	fun testUnauthorizedHttpAndWebSocket(@TempDir tempDir: File) {
		val srv = startTestServer(File(tempDir, "node"), token = "correct-token")
		try {
			val badClient = GraffitiClient(
				explicitUrl = "http://localhost:${srv.port}",
				explicitToken = "wrong-token"
			)

			val ex = assertThrows(GraffitiApiException::class.java) {
				badClient.listIdentities()
			}
			assertEquals(401, ex.statusCode)

			val errorLatch = CountDownLatch(1)
			var capturedError: Throwable? = null
			val sub = badClient.subscribeEvents(
				autoReconnect = false,
				onEvent = {},
				onError = { err ->
					capturedError = err
					errorLatch.countDown()
				}
			)
			try {
				assertTrue(errorLatch.await(5, TimeUnit.SECONDS))
				assertNotNull(capturedError)
			} finally {
				sub.close()
			}
		} finally {
			srv.stop()
		}
	}

	@Test
	fun testHttpCrudStreamingAndJsonEdgeCases(@TempDir tempDir: File) {
		val dataDir = File(tempDir, "node")
		val srv = startTestServer(dataDir)
		writeApiJson(dataDir, srv.port, srv.token)
		val client = GraffitiClient.fromDir(dataDir)

		try {
			// Identities & Peers
			val sender = client.createIdentity(persistent = true)
			assertTrue(sender.key.isNotEmpty())
			assertTrue(sender.peerKey.isNotEmpty())
			assertTrue(sender.persistent)

			val topicA = client.createIdentity(persistent = true)
			val topicB = client.createIdentity(persistent = false)
			assertFalse(topicB.persistent)

			val identities = client.listIdentities()
			assertEquals(3, identities.size)
			assertTrue(identities.any { it.key == sender.key && it.peerKey == sender.peerKey })
			assertTrue(identities.any { it.key == topicA.key && it.persistent })

			// Convert identity to peer via raw HTTP escape hatch, then listPeers
			val toPeerRes = client.getJson("/api/identity/to-peer", query = mapOf("key" to topicA.key))
			assertEquals(true, toPeerRes["ok"])
			val peers = client.listPeers()
			assertTrue(peers.any { it.key == topicA.peerKey })

			// Raw HTTP escape hatches
			val nodeInfo = client.getJson("/api/node/info")
			assertEquals(true, nodeInfo["ok"])
			assertTrue((nodeInfo["peerKey"] as String).isNotEmpty())

			val rawStatus = client.requestBytes("GET", "/api/server/status")
			assertEquals(200, rawStatus.statusCode)
			assertTrue(rawStatus.bodyText().contains("\"ok\""))

			val apiErr = assertThrows(GraffitiApiException::class.java) {
				client.getJson("/api/message/meta", query = mapOf("key" to "nonexistent-key"))
			}
			assertEquals(200, apiErr.statusCode)
			assertTrue(apiErr.message!!.isNotEmpty())

			// sendText with tricky JSON characters, Unicode, and emoji surrogate pairs
			val trickyText = "Line1\nLine2\t\"quoted\" \\ backslash \u00e9 café 🚀"
			val textSend = client.sendText(sender.key, topicA.peerKey, trickyText)
			val textKey = textSend.key!!
			assertTrue(textKey.isNotEmpty())

			val dlText = client.downloadContent(textKey)
			assertEquals(trickyText, dlText.bytes.toString(Charsets.UTF_8))

			// sendFile (ByteArray) with special chars in filename
			val specialFileName = "a+b (1) \u2603.txt"
			val bytePayload = "binary-\u0000-payload-123".toByteArray(Charsets.UTF_8)
			val fileSend = client.sendContent(sender.key, topicA.peerKey, specialFileName, bytePayload, "text/plain")
			val fileKey = fileSend.key!!
			assertArrayEquals(bytePayload, client.downloadContent(fileKey).bytes)

			// sendFile (0-byte)
			val zeroSend = client.sendContent(sender.key, topicA.peerKey, "empty.bin", ByteArray(0))
			val zeroKey = zeroSend.key!!
			assertEquals(0, client.downloadContent(zeroKey).bytes.size)

			// sendFile (File streaming) and downloadContentTo(File)
			val srcFile = File(tempDir, "upload-source.bin")
			val largeBytes = ByteArray(128 * 1024) { idx -> (idx * 31).toByte() }
			srcFile.writeBytes(largeBytes)
			val streamedFileKey = client.sendContent(sender.key, topicA.peerKey, srcFile).key!!

			val dstFile = File(tempDir, "nested/downloaded-source.bin")
			val dlStreamRes = client.downloadContentTo(streamedFileKey, dstFile)
			assertEquals(largeBytes.size.toLong(), dlStreamRes.bytesWritten)
			assertArrayEquals(largeBytes, dstFile.readBytes())

			// sendFile (InputStream with known length and unknown length)
			val knownStreamBytes = "known-stream-content".toByteArray(Charsets.UTF_8)
			val knownKey = client.sendContent(
				identityKey = sender.key,
				peerKey = topicA.peerKey,
				name = "known.txt",
				input = ByteArrayInputStream(knownStreamBytes),
				contentLength = knownStreamBytes.size.toLong()
			).key!!
			assertArrayEquals(knownStreamBytes, client.downloadContent(knownKey).bytes)

			val unknownStreamBytes = "unknown-stream-content".toByteArray(Charsets.UTF_8)
			val unknownKey = client.sendContent(
				identityKey = sender.key,
				peerKey = topicA.peerKey,
				name = "unknown.txt",
				input = ByteArrayInputStream(unknownStreamBytes),
				contentLength = -1L
			).key!!
			assertArrayEquals(unknownStreamBytes, client.downloadContent(unknownKey).bytes)

			// Send one message to topicB to verify recipient filtering
			val topicBKey = client.sendText(sender.key, topicB.peerKey, "for topic B").key!!
			assertTrue(topicBKey.isNotEmpty())

			// listMessages filters & getMessageMeta
			val msgsA = client.listMessages(recipient = topicA.key, hasContent = true, includeMeta = true)
			assertEquals(6, msgsA.size)
			val specialEntry = msgsA.first { it.key == fileKey }
			assertEquals(specialFileName, specialEntry.name)
			assertEquals(bytePayload.size.toLong(), specialEntry.size)
			assertTrue(specialEntry.hasContent)

			val meta = client.getMessageMeta(fileKey)
			assertEquals(fileKey, meta.key)
			assertEquals(specialFileName, meta.name)
			assertEquals(bytePayload.size.toLong(), meta.size)

			val multiRecipient = client.listMessages(recipients = listOf(topicA.key, topicB.key))
			assertEquals(7, multiRecipient.size)

			val sinceFirst = client.listMessages(recipient = topicA.key, since = msgsA.first().fileTime)
			assertEquals(5, sinceFirst.size)

			val limited = client.listMessages(recipient = topicA.key, limit = 2)
			assertEquals(2, limited.size)
			assertEquals(msgsA.takeLast(2).map { it.key }, limited.map { it.key })
		} finally {
			srv.stop()
		}
	}

	@Test
	fun testWebSocketEventsFiltersActionsAndReconnect(@TempDir tempDir: File) {
		val dataDir = File(tempDir, "node")
		var srv = startTestServer(dataDir)
		writeApiJson(dataDir, srv.port, srv.token)
		val client = GraffitiClient.fromDir(dataDir)

		val eventsA = LinkedBlockingQueue<GraffitiEvent>()
		val eventsNoLocal = LinkedBlockingQueue<GraffitiEvent>()
		val openCountA = CountDownLatch(1)
		val reconnectOpenLatch = CountDownLatch(2)

		var subA: r3.graffiti.client.EventSubscription? = null
		var subNoLocal: r3.graffiti.client.EventSubscription? = null

		try {
			val sender = client.createIdentity(persistent = true)
			val topicA = client.createIdentity(persistent = true)
			val topicB = client.createIdentity(persistent = true)

			subA = client.subscribeEvents(
				topics = listOf(topicA.key),
				includeLocal = true,
				includeMetaOnly = false,
				pingIntervalMs = 0L,
				autoReconnect = true,
				onOpen = {
					openCountA.countDown()
					reconnectOpenLatch.countDown()
				},
				onEvent = { evt -> eventsA.offer(evt) },
				onError = { err -> err.printStackTrace() }
			)

			subNoLocal = client.subscribeEvents(
				topics = listOf("*"),
				includeLocal = false,
				includeMetaOnly = false,
				pingIntervalMs = 0L,
				autoReconnect = false,
				onEvent = { evt -> eventsNoLocal.offer(evt) }
			)

			assertTrue(openCountA.await(5, TimeUnit.SECONDS))
			val ackA = pollMatching(eventsA) { it is GraffitiEvent.Subscribed } as GraffitiEvent.Subscribed
			assertEquals(listOf(topicA.key), ackA.topics)
			assertTrue(ackA.includeLocal)

			val ackNoLocal = pollMatching(eventsNoLocal) { it is GraffitiEvent.Subscribed } as GraffitiEvent.Subscribed
			assertEquals(listOf("*"), ackNoLocal.topics)
			assertFalse(ackNoLocal.includeLocal)

			// Message to topicB should NOT reach subA
			client.sendText(sender.key, topicB.peerKey, "ignored by A")

			// Message to topicA MUST reach subA
			val sentA = client.sendContent(sender.key, topicA.peerKey, "hello.txt", "hi-a".toByteArray())
			val msgEvt = pollMatching(eventsA) { it is GraffitiEvent.MessageReceived } as GraffitiEvent.MessageReceived
			assertEquals(sentA.key, msgEvt.key)
			assertEquals(topicA.key, msgEvt.recipientKey)
			assertEquals("hello.txt", msgEvt.name)
			assertEquals(4L, msgEvt.size)
			assertTrue(msgEvt.hasContent)
			assertTrue(msgEvt.local)

			// subNoLocal must not receive local sends
			assertNull(eventsNoLocal.poll(250, TimeUnit.MILLISECONDS))

			// Dynamic WebSocket actions: ping, subscribe, listSubscriptions, unsubscribe
			assertTrue(subA.ping())
			val pong = pollMatching(eventsA) { it is GraffitiEvent.Pong } as GraffitiEvent.Pong
			assertTrue(pong.ts > 0L)

			assertTrue(subA.subscribe(listOf(topicB.key)))
			val sub2 = pollMatching(eventsA) { it is GraffitiEvent.Subscribed } as GraffitiEvent.Subscribed
			assertEquals(setOf(topicA.key, topicB.key), sub2.topics.toSet())

			assertTrue(subA.listSubscriptions())
			val listed = pollMatching(eventsA) { it is GraffitiEvent.Subscribed } as GraffitiEvent.Subscribed
			assertEquals(setOf(topicA.key, topicB.key), listed.topics.toSet())

			assertTrue(subA.unsubscribe(listOf(topicA.key)))
			val unsub = pollMatching(eventsA) { it is GraffitiEvent.Subscribed } as GraffitiEvent.Subscribed
			assertEquals(listOf(topicB.key), unsub.topics)

			// Auto-reconnect across server restart on a new port & token
			srv.stop()
			srv = startTestServer(dataDir, token = "restarted-token")
			writeApiJson(dataDir, srv.port, srv.token)

			assertTrue(reconnectOpenLatch.await(10, TimeUnit.SECONDS))
			val reAck = pollMatching(eventsA) { it is GraffitiEvent.Subscribed } as GraffitiEvent.Subscribed
			assertEquals(listOf(topicA.key), reAck.topics)

			val sentAfterRestart = client.sendText(sender.key, topicA.peerKey, "after restart")
			val evtAfterRestart = pollMatching(eventsA) {
				it is GraffitiEvent.MessageReceived && it.key == sentAfterRestart.key
			} as GraffitiEvent.MessageReceived
			assertEquals(sentAfterRestart.key, evtAfterRestart.key)
		} finally {
			subA?.close()
			subNoLocal?.close()
			srv.stop()
		}
	}
}
