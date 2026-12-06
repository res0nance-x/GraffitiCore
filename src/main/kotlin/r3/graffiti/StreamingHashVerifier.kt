package r3.graffiti

import r3.encryption.constantTimeEquals
import java.security.MessageDigest

class StreamingHashVerifier(
	val expectedHash: ByteArray,
	val expectedLength: Long = 0L
) : AutoCloseable {
	private val md = MessageDigest.getInstance("SHA-256")
	@Volatile var totalBytes: Long = 0L
		private set
	@Volatile var verified: Boolean? = null
		private set

	fun update(chunk: ByteArray) {
		if (chunk.isEmpty()) return
		md.update(chunk, 0, chunk.size)
		totalBytes += chunk.size
	}

	fun finish(): Boolean {
		if (verified != null) return verified!!
		val hash = md.digest()
		val lenMatches = expectedLength <= 0L || totalBytes == expectedLength
		val hashMatches = constantTimeEquals(hash, expectedHash)
		verified = lenMatches && hashMatches
		return verified!!
	}

	override fun close() {}
}
