package r3.graffiti

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import r3.io.serialize
import r3.source.ListWritable
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SyncConsistencyAuditTest {

	@Test
	fun testCommandQueueWatermarkPreventsOffByOneSkip(@TempDir tempDir: File) {
		val serverDir = File(tempDir, "server").also { it.mkdirs() }
		val clientDir = File(tempDir, "client").also { it.mkdirs() }

		val serverP2P = GraffitiP2P(serverDir, relayEnabledAtStartup = true)
		val clientP2P = GraffitiP2P(clientDir)

		val alice = clientP2P.createIdentity()
		val bob = serverP2P.createIdentity()
		serverP2P.savePeer(alice.asPeer(), resetQueryTimes = false)
		clientP2P.savePeer(bob.asPeer(), resetQueryTimes = false)

		val pendingTs = serverP2P.nextMonotonicTimestamp() + 1_000L
		val activeWm = AtomicBoolean(true)
		serverP2P.activeWatermarkSupplier = { if (activeWm.get()) pendingTs else null }

		val freePort = ServerSocket(0).use { it.localPort }
		serverP2P.startTCPServer(freePort)
		val clientNode = clientP2P.getTCPNode(InetSocketAddress("127.0.0.1", freePort))

		val deadline1 = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline1 && clientP2P.getPeerQueryTime(clientNode) == 0L) {
			Thread.sleep(25)
		}
		val servedWatermark = clientP2P.getPeerQueryTime(clientNode)
		assertTrue(servedWatermark > 0L, "Client should receive a non-zero watermark")
		assertTrue(
			servedWatermark < pendingTs,
			"Watermark ($servedWatermark) must be strictly less than active command timestamp ($pendingTs)"
		)

		// Finish encrypting the command with timestamp == pendingTs while client is disconnected.
		clientNode.close()
		Thread.sleep(100)
		activeWm.set(false)
		val msgKey = serverP2P.pkeEncrypt(
			TestStringContent("Off-by-one protected message"),
			bob,
			alice.asPeer(),
			timestamp = pendingTs
		)
		assertEquals(pendingTs, serverP2P.getMetaTimeByKey(msgKey))

		// Reconnect client with its existing watermark; delta sync must deliver msgKey.
		val reconnected = clientP2P.getTCPNode(InetSocketAddress("127.0.0.1", freePort))
		val deadline2 = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline2 && !clientP2P.hasContent(msgKey)) {
			Thread.sleep(25)
		}
		assertTrue(clientP2P.hasContent(msgKey), "Delta sync must not skip message created at active command timestamp")

		reconnected.close()
		serverP2P.stopTCPServer()
	}

	@Test
	fun testSetPeerQueryTimeIsMonotonicUntilReset(@TempDir tempDir: File) {
		val serverDir = File(tempDir, "server").also { it.mkdirs() }
		val clientDir = File(tempDir, "client").also { it.mkdirs() }

		val serverP2P = GraffitiP2P(serverDir, relayEnabledAtStartup = true)
		val clientP2P = GraffitiP2P(clientDir)

		val freePort = ServerSocket(0).use { it.localPort }
		serverP2P.startTCPServer(freePort)
		val node = clientP2P.getTCPNode(InetSocketAddress("127.0.0.1", freePort))

		val deadline = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline && clientP2P.getNodePeer(node) == null) {
			Thread.sleep(25)
		}

		clientP2P.setPeerQueryTime(node, 5_000L)
		assertEquals(5_000L, clientP2P.getPeerQueryTime(node))

		clientP2P.setPeerQueryTime(node, 3_000L)
		assertEquals(5_000L, clientP2P.getPeerQueryTime(node), "setPeerQueryTime must not regress")

		clientP2P.resetPeerQueryTimes()
		assertEquals(0L, clientP2P.getPeerQueryTime(node), "resetPeerQueryTimes must reset to 0")

		node.close()
		serverP2P.stopTCPServer()
	}

	@Test
	fun testContentNotFoundClearsPendingBatchAndCommitsWatermark(@TempDir tempDir: File) {
		val serverDir = File(tempDir, "server").also { it.mkdirs() }
		val clientDir = File(tempDir, "client").also { it.mkdirs() }

		val serverP2P = GraffitiP2P(serverDir, relayEnabledAtStartup = true)
		val clientP2P = GraffitiP2P(clientDir)

		val alice = clientP2P.createIdentity()
		val bob = serverP2P.createIdentity()
		clientP2P.savePeer(bob.asPeer(), resetQueryTimes = false)

		val phantomKey = serverP2P.pkeEncrypt(TestStringContent("Will be deleted"), bob, alice.asPeer())
		val phantomHeader = serverP2P.getMetaByKey(phantomKey)!!.toHeader(serverP2P.getContentSize(phantomKey))

		val freePort = ServerSocket(0).use { it.localPort }
		serverP2P.startTCPServer(freePort)
		val clientNode = clientP2P.getTCPNode(InetSocketAddress("127.0.0.1", freePort))

		// Wait for handshake and initial sync to finish cleanly.
		val deadline1 = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline1 && !clientP2P.hasContent(phantomKey)) {
			Thread.sleep(25)
		}
		assertTrue(clientP2P.hasContent(phantomKey))
		val initialWm = clientP2P.getPeerQueryTime(clientNode)
		assertTrue(initialWm > 0L)

		// Create a second message on server that is deleted before client requests its content.
		val ghostKey = serverP2P.pkeEncrypt(TestStringContent("Vanished"), bob, alice.asPeer())
		val ghostHeader = serverP2P.getMetaByKey(ghostKey)!!.toHeader(serverP2P.getContentSize(ghostKey))
		serverP2P.deleteMessage(ghostKey)

		// Deliver a synthetic QueryResponse advertising ghostKey with a higher serverTime.
		val targetWm = initialWm + 10_000L
		val serverSideNode = serverP2P.getNodeForPeer(serverP2P.listPeers().firstOrNull()?.key ?: clientP2P.serverIdentity.asPeer().key)
			?: serverP2P.directNodes.first { !it.isClosed() }
		serverSideNode.send(
			QueryResponseMessage(targetWm).serialize(),
			ListWritable(listOf(phantomHeader, ghostHeader)).serialize()
		)

		// After ContentNotFound arrives for ghostKey, client's pending batch must complete and commit targetWm.
		val deadline2 = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline2 && clientP2P.getPeerQueryTime(clientNode) < targetWm) {
			Thread.sleep(25)
		}
		assertEquals(
			targetWm,
			clientP2P.getPeerQueryTime(clientNode),
			"Watermark must commit after ContentNotFound clears the pending batch key"
		)

		clientNode.close()
		serverP2P.stopTCPServer()
	}

	@Test
	fun testImportedMetaClampsTimestampAboveMaxServedServerTime(@TempDir tempDir: File) {
		val relayDir = File(tempDir, "relay").also { it.mkdirs() }
		val clientDir = File(tempDir, "client").also { it.mkdirs() }
		val offlineDir = File(tempDir, "offline").also { it.mkdirs() }

		val relayP2P = GraffitiP2P(relayDir, relayEnabledAtStartup = true)
		val clientP2P = GraffitiP2P(clientDir)
		val offlineP2P = GraffitiP2P(offlineDir)

		val alice = clientP2P.createIdentity()
		val bob = offlineP2P.createIdentity()
		relayP2P.savePeer(bob.asPeer(), resetQueryTimes = false)

		val freePort = ServerSocket(0).use { it.localPort }
		relayP2P.startTCPServer(freePort)
		val clientNode = clientP2P.getTCPNode(InetSocketAddress("127.0.0.1", freePort))

		val deadline1 = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline1 && clientP2P.getPeerQueryTime(clientNode) == 0L) {
			Thread.sleep(25)
		}
		val clientWm = clientP2P.getPeerQueryTime(clientNode)
		assertTrue(clientWm > 0L)

		clientNode.close()
		Thread.sleep(100)

		// Import a message carrying a much older historical timestamp.
		val oldTs = (clientWm - 60_000L).coerceAtLeast(1L)
		val msgKey = offlineP2P.pkeEncrypt(TestStringContent("Old imported message"), bob, alice.asPeer(), timestamp = oldTs)
		val eMeta = offlineP2P.getMetaByKey(msgKey)!!
		val srcContent = File(offlineP2P.contentDir, "$msgKey")
		val dstContent = File(relayP2P.contentDir, "$msgKey")
		srcContent.copyTo(dstContent, overwrite = true)
		relayP2P.onImportedContentStored(msgKey, dstContent)
		relayP2P.putImportedMeta(msgKey, eMeta, oldTs, eMeta.serialize())

		val storedTs = relayP2P.getMetaTimeByKey(msgKey)!!
		assertTrue(
			storedTs > clientWm,
			"Imported meta timestamp ($storedTs) must be clamped above maxServedServerTime ($clientWm)"
		)

		// Reconnect client; delta sync must deliver the imported message.
		val reconnected = clientP2P.getTCPNode(InetSocketAddress("127.0.0.1", freePort))
		val deadline2 = System.currentTimeMillis() + 5_000L
		while (System.currentTimeMillis() < deadline2 && !clientP2P.hasContent(msgKey)) {
			Thread.sleep(25)
		}
		assertTrue(clientP2P.hasContent(msgKey), "Client must receive imported message via delta sync")

		reconnected.close()
		relayP2P.stopTCPServer()
	}

	@Test
	fun testCancelledEncryptionDoesNotPersistMessage(@TempDir tempDir: File) {
		val dir = File(tempDir, "node").also { it.mkdirs() }
		val p2p = GraffitiP2P(dir)
		val alice = p2p.createIdentity()
		val bob = p2p.createIdentity()

		var checks = 0
		assertThrows(CancellationException::class.java) {
			p2p.pkeEncrypt(
				TestStringContent("x".repeat(128 * 1024)),
				alice,
				bob.asPeer(),
				isCancelled = {
					checks++
					checks >= 2
				}
			)
		}
		assertTrue(p2p.listAllMeta().isEmpty(), "Cancelled encryption must not insert metadata")
		assertEquals(0L, p2p.totalContentSize.get(), "Cancelled encryption must not add content size")
	}

	@Test
	fun testDeleteMessageBlocksLateImportedMeta(@TempDir tempDir: File) {
		val dir = File(tempDir, "node").also { it.mkdirs() }
		val p2p = GraffitiP2P(dir)
		val alice = p2p.createIdentity()
		val bob = p2p.createIdentity()

		val key = p2p.pkeEncrypt(TestStringContent("Delete me"), alice, bob.asPeer())
		val eMeta = p2p.getMetaByKey(key)!!
		val serialized = eMeta.serialize()
		val ts = p2p.getMetaTimeByKey(key)!!

		assertTrue(p2p.deleteMessage(key))
		p2p.putImportedMeta(key, eMeta, ts, serialized)
		assertNull(p2p.getMetaByKey(key), "Deleted key must not be resurrected by putImportedMeta")
		assertTrue(p2p.isMessageDeleted(key))
	}

	@Test
	fun testTruncatedMetaIndexCompactsOnLoadSoSubsequentAppendsSurvive(@TempDir tempDir: File) {
		val dir = File(tempDir, "node").also { it.mkdirs() }
		val p2p1 = GraffitiP2P(dir)
		val alice = p2p1.createIdentity()
		val bob = p2p1.createIdentity()

		val key1 = p2p1.pkeEncrypt(TestStringContent("Message before crash"), alice, bob.asPeer())
		p2p1.shutdown()

		// Simulate a crash leaving a truncated trailing record at the end of meta.idx.
		FileOutputStream(File(dir, "meta.idx"), true).use { fos ->
			fos.write(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
		}

		// Reloading should recover key1 and compact away the truncated tail immediately.
		val p2p2 = GraffitiP2P(dir)
		assertNotNull(p2p2.getMetaByKey(key1), "key1 must survive truncated trailing record")
		val key2 = p2p2.pkeEncrypt(TestStringContent("Message after recovery"), alice, bob.asPeer())
		p2p2.shutdown()

		// Reloading again must preserve BOTH key1 and key2.
		val p2p3 = GraffitiP2P(dir)
		assertNotNull(p2p3.getMetaByKey(key1), "key1 must still be readable after subsequent append")
		assertNotNull(p2p3.getMetaByKey(key2), "key2 must not be corrupted by prior truncated tail")
		p2p3.shutdown()
	}

	@Test
	fun testConcurrentGetTCPNodeReusesSingleSocket(@TempDir tempDir: File) {
		val serverDir = File(tempDir, "server").also { it.mkdirs() }
		val clientDir = File(tempDir, "client").also { it.mkdirs() }

		val serverP2P = GraffitiP2P(serverDir, relayEnabledAtStartup = true)
		val clientP2P = GraffitiP2P(clientDir)

		val freePort = ServerSocket(0).use { it.localPort }
		serverP2P.startTCPServer(freePort)
		val addr = InetSocketAddress("127.0.0.1", freePort)

		val startLatch = CountDownLatch(1)
		val executor = Executors.newFixedThreadPool(4)
		try {
			val futures = (1..4).map {
				executor.submit<r3.net.tcp.TCPNode> {
					startLatch.await(3, TimeUnit.SECONDS)
					clientP2P.getTCPNode(addr)
				}
			}
			startLatch.countDown()
			val nodes = futures.map { it.get(5, TimeUnit.SECONDS) }
			val first = nodes.first()
			assertTrue(nodes.all { it === first }, "Concurrent getTCPNode calls must return the same TCPNode instance")
			assertEquals(1, clientP2P.listConnections().size, "Should have exactly one outbound connection")
			first.close()
		} finally {
			executor.shutdownNow()
			serverP2P.stopTCPServer()
		}
	}
}
