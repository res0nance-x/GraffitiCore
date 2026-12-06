package r3.graffiti

import r3.content.ContentMeta
import r3.encryption.aesGcmDecrypt
import r3.encryption.constantTimeEquals
import r3.encryption.deriveSubPassword
import r3.hash.hash256
import r3.io.Writable
import r3.io.serialize
import r3.io.toDataInputStream
import r3.key.hash256
import r3.pke.*
import r3.source.BlockWritable
import r3.source.Source
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.spec.ECPoint

class EncryptedContentMetaData(
	val eMeta: ByteArray,
	val author: PeerKey,
	val recipient: IdentityKey,
	val my: ECPoint,
	val ePass: ByteArray,
	val contentKey: ContentKey,
	val sign: Signature
) : Writable {
	val key = EncryptedMetaKey(sign.serialize().hash256())

	fun toHeader(contentLength: Long = 0L): EncryptedContentHeader {
		return EncryptedContentHeader(key, author, recipient, contentLength)
	}

	fun decrypt(identity: Identity): Pair<ContentMeta, Password256> {
		if (identity.key != recipient) {
			error("The recipient key doesn't match the supplied identity key")
		}
		val kek = identity.deriveSharedSecretKey(my)
		val passAad = author.arr + recipient.arr + encodeCompressedPoint(my)
		val masterPass = Password256(aesGcmDecrypt(kek, ePass, aad = passAad))
		val metaKey = deriveSubPassword(masterPass, "meta-aead-key").arr
		val metaAad = author.arr + recipient.arr + contentKey.arr
		val metaArr = aesGcmDecrypt(metaKey, eMeta, aad = metaAad)
		val contentPass = deriveSubPassword(masterPass, "content-stream-key")
		return Pair(ContentMeta.read(metaArr.toDataInputStream()), contentPass)
	}

	fun verify(peer: Peer): Boolean {
		if (peer.key != author) return false
		if (!isValidCurvePoint(my)) return false
		val transcript = buildMetaSignTranscript(author, recipient, my, ePass, contentKey, eMeta)
		return peer.verify(transcript, sign)
	}

	fun decryptStream(identity: Identity, contentSource: Source): InputStream {
		val (_, contentPass) = decrypt(identity)
		return EncryptSource(contentPass, contentSource).createInputStream()
	}

	fun verifyCiphertext(peer: Peer, contentSource: Source): Boolean {
		if (!verify(peer)) {
			r3.io.log("verify failed: author signature invalid for ${author.name}")
			return false
		}
		return try {
			val hash = contentSource.hash256()
			val matches = constantTimeEquals(contentKey.arr, hash)
			if (!matches) {
				r3.io.log("verify failed: ciphertext hash mismatch for ${key.name}")
			}
			matches
		} catch (e: Throwable) {
			r3.io.log("verify failed with exception for ${key.name}: ${e.javaClass.simpleName}: ${e.message}")
			false
		}
	}

	fun verify(peer: Peer, contentSource: Source, identity: Identity): Boolean {
		if (!verify(peer)) {
			r3.io.log("verify failed: author signature invalid for ${author.name}")
			return false
		}
		return try {
			val hash = contentSource.hash256()
			if (!constantTimeEquals(contentKey.arr, hash)) {
				r3.io.log("verify failed: ciphertext hash mismatch for ${key.name}")
				return false
			}
			val (meta, _) = decrypt(identity)
			val srcLen = contentSource.length
			r3.io.log("verify content for ${key.name}: expected length=${meta.length}, file size=$srcLen")
			if (srcLen != meta.length) {
				r3.io.log("verify failed: file length mismatch! expected=${meta.length}, actual=$srcLen")
				return false
			}
			r3.io.log("verify succeeded for ${key.name}")
			true
		} catch (e: Throwable) {
			r3.io.log("verify failed with exception for ${key.name}: ${e.javaClass.simpleName}: ${e.message}")
			false
		}
	}

	override fun write(dos: DataOutputStream) {
		author.write(dos)
		recipient.write(dos)
		dos.write(encodeCompressedPoint(my))
		BlockWritable(ePass).write(dos)
		contentKey.write(dos)
		sign.write(dos)
		BlockWritable(eMeta).write(dos)
	}

	override fun toString(): String {
		return """author: $author, recipient: $recipient, contentKey: $contentKey"""
	}

	companion object {
		fun read(dis: DataInputStream): EncryptedContentMetaData {
			val author = PeerKey.read(dis)
			val recipient = IdentityKey.read(dis)
			val myBytes = ByteArray(P521_COMPRESSED_POINT_BYTES)
			dis.readFully(myBytes)
			val my = try {
				decodeCompressedPoint(myBytes)
			} catch (e: IllegalArgumentException) {
				throw IOException("Invalid P-521 ephemeral point in EncryptedContentMetaData: ${e.message}", e)
			}
			val ePass = BlockWritable.read(dis, maxSize = 256).arr
			val contentKey = ContentKey.read(dis)
			val sign = Signature.read(dis)
			val eMeta = BlockWritable.read(dis, maxSize = 1024 * 1024).arr
			return EncryptedContentMetaData(eMeta, author, recipient, my, ePass, contentKey, sign)
		}
	}
}
