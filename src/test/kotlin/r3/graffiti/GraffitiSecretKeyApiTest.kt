package r3.graffiti

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import r3.content.BinaryContent
import r3.org.json.JSONObject
import r3.pke.GraffitiSecretKey
import r3.source.readBinary
import r3.source.readString
import java.io.File

class GraffitiSecretKeyApiTest {

	@Test
	fun testCreateExportAndImportGskViaApi(@TempDir dirA: File, @TempDir dirB: File) {
		val p2pA = GraffitiP2P(dirA)
		val p2pB = GraffitiP2P(dirB)
		val apiA = GraffitiAPI(p2pA) {}
		val apiB = GraffitiAPI(p2pB) {}

		// 1. Create random identity on Node A (defaults to persistent)
		val createRes = JSONObject(
			apiA.handle(JSONObject().put("path", "/api/identity/create"), null)!!.readString()
		)
		assertTrue(createRes.getBoolean("ok"))
		assertTrue(createRes.getBoolean("persistent"))
		val createdKey = createRes.getString("key")
		assertTrue(p2pA.isIdentityPersistent(p2pA.listIdentities().first { it.key.toString() == createdKey }.key))

		// 2. Export as password-protected .gsk
		val exportContent = apiA.handle(
			JSONObject()
				.put("path", "/api/identity/export")
				.put("key", createdKey)
				.put("password", "shared-topic-secret")
				.put("label", "Alpha Topic"),
			null
		)!!
		val gskBytes = exportContent.readBinary()
		assertTrue(GraffitiSecretKey.isSecretKey(gskBytes))
		assertTrue(exportContent.path.endsWith(".gsk"))

		// 3. Wrong password rejected on Node B
		val wrongRes = JSONObject(
			apiB.handle(
				JSONObject()
					.put("path", "/api/identity/import")
					.put("x-gsk-password", "wrong-pass"),
				BinaryContent(gskBytes, "topic.gsk", "gsk")
			)!!.readString()
		)
		assertFalse(wrongRes.getBoolean("ok"))
		assertEquals("INVALID_PASSWORD", wrongRes.getString("error"))

		// 4. Correct password with explicit false imports ephemerally on Node B
		val ephRes = JSONObject(
			apiB.handle(
				JSONObject()
					.put("path", "/api/identity/import")
					.put("x-gsk-password", "shared-topic-secret")
					.put("x-gsk-persistent", "false"),
				BinaryContent(gskBytes, "topic.gsk", "gsk")
			)!!.readString()
		)
		assertTrue(ephRes.getBoolean("ok"))
		assertFalse(p2pB.isIdentityPersistent(p2pB.listIdentities().first { it.key.toString() == createdKey }.key))

		// 5. Importing without x-gsk-persistent defaults to persistent
		val okRes = JSONObject(
			apiB.handle(
				JSONObject()
					.put("path", "/api/identity/import")
					.put("x-gsk-password", "shared-topic-secret"),
				BinaryContent(gskBytes, "topic.gsk", "gsk")
			)!!.readString()
		)
		assertTrue(okRes.getBoolean("ok"))
		assertEquals(createdKey, okRes.getString("key"))
		assertEquals("Alpha Topic", okRes.getString("label"))
		assertTrue(okRes.getBoolean("alreadyExisted"))

		val importedId = p2pB.listIdentities().firstOrNull { it.key.toString() == createdKey }
		assertNotNull(importedId)
		assertTrue(p2pB.isIdentityPersistent(importedId!!.key))
	}
}
