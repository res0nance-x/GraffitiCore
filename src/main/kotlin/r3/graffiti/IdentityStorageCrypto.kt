package r3.graffiti

interface IdentityStorageCrypto {
	fun encrypt(plain: ByteArray): ByteArray
	fun decrypt(stored: ByteArray): ByteArray
}

object PlaintextIdentityStorageCrypto : IdentityStorageCrypto {
	override fun encrypt(plain: ByteArray): ByteArray = plain
	override fun decrypt(stored: ByteArray): ByteArray = stored
}
