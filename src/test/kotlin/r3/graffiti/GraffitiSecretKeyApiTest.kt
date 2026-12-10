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

		// 1. Create random identity on Node A
		val createRes = JSONObject(
			apiA.handle(JSONObject().put("path", "/api/identity/create"), null)!!.readString()
		)
		assertTrue(createRes.getBoolean("ok"))
		val createdKey = createRes.getString("key")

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

		// 4. Correct password imports identity on Node B persistently
		val okRes = JSONObject(
			apiB.handle(
				JSONObject()
					.put("path", "/api/identity/import")
					.put("x-gsk-password", "shared-topic-secret")
					.put("x-gsk-persistent", "true"),
				BinaryContent(gskBytes, "topic.gsk", "gsk")
			)!!.readString()
		)
		assertTrue(okRes.getBoolean("ok"))
		assertEquals(createdKey, okRes.getString("key"))
		assertEquals("Alpha Topic", okRes.getString("label"))
		assertFalse(okRes.getBoolean("alreadyExisted"))

		val importedId = p2pB.listIdentities().firstOrNull { it.key.toString() == createdKey }
		assertNotNull(importedId)
		assertTrue(p2pB.isIdentityPersistent(importedId!!.key))
	}
}
