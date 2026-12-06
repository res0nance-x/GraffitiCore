package r3.graffiti

import r3.io.Writable
import r3.pke.P521_COMPRESSED_POINT_BYTES
import r3.pke.Peer
import r3.pke.Signature
import r3.pke.decodeCompressedPoint
import r3.pke.encodeCompressedPoint
import r3.pke.validateCurvePoint
import r3.source.BlockWritable
import r3.source.StringWritable
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.spec.ECPoint

/**
 * Step 1 of mutual authenticated ECDH challenge-response handshake.
 *
 * Both peers send this immediately on connection.
 * [nonce] is 32 cryptographically random bytes chosen by the sender.
 * [ephemeralDhPublic] is the sender's fresh ephemeral P-521 ECDH public point.
 */
class ChallengeMessage(
	val nonce: ByteArray,
	val ephemeralDhPublic: ECPoint
) : Writable {
	init {
		require(nonce.size == 32) { "Challenge nonce must be 32 bytes, got ${nonce.size}" }
		validateCurvePoint(ephemeralDhPublic)
	}

	override fun write(dos: DataOutputStream) {
		StringWritable(type).write(dos)
		BlockWritable(nonce).write(dos)
		dos.write(encodeCompressedPoint(ephemeralDhPublic))
	}

	companion object {
		val type = "challenge"
		fun read(dis: DataInputStream): ChallengeMessage {
			val type = StringWritable.read(dis).str
			if (type != this.type) error("Invalid message type: $type")
			val nonce = BlockWritable.read(dis, maxSize = 64).arr
			val pointBytes = ByteArray(P521_COMPRESSED_POINT_BYTES)
			dis.readFully(pointBytes)
			val ephemeralDhPublic = try {
				decodeCompressedPoint(pointBytes)
			} catch (e: IllegalArgumentException) {
				throw IOException("Invalid ephemeral P-521 point in ChallengeMessage: ${e.message}", e)
			}
			return ChallengeMessage(nonce, ephemeralDhPublic)
		}
	}
}

/**
 * Step 2 of mutual authenticated ECDH challenge-response handshake.
 *
 * Sent in response to a received [ChallengeMessage].
 * [peer] is the sender's static public key.
 * [signature] = identity.sign(handshake transcript binding peerNonce, peerEphemeralPub, signerEphemeralPub, isRelay, isBridge).
 */
class ChallengeResponseMessage(
	val peer: Peer,
	val signature: Signature,
	val isRelay: Boolean = false,
	val isBridge: Boolean = false
) : Writable {
	fun isValidFor(
		ourNonce: ByteArray,
		ourEphemeralPub: ECPoint,
		peerEphemeralPub: ECPoint
	): Boolean = try {
		val transcript = buildHandshakeTranscript(
			peerNonce = ourNonce,
			peerEphemeralPub = ourEphemeralPub,
			signerEphemeralPub = peerEphemeralPub,
			isRelay = isRelay,
			isBridge = isBridge
		)
		peer.verify(transcript, signature)
	} catch (_: Exception) {
		false
	}

	override fun write(dos: DataOutputStream) {
		StringWritable(type).write(dos)
		peer.write(dos)
		signature.write(dos)
		dos.writeBoolean(isRelay)
		dos.writeBoolean(isBridge)
	}

	companion object {
		val type = "challenge_response"

		fun buildHandshakeTranscript(
			peerNonce: ByteArray,
			peerEphemeralPub: ECPoint,
			signerEphemeralPub: ECPoint,
			isRelay: Boolean,
			isBridge: Boolean
		): ByteArray {
			val baos = ByteArrayOutputStream()
			DataOutputStream(baos).use { dos ->
				dos.write("graffiti-p521-handshake".toByteArray(Charsets.UTF_8))
				dos.write(peerNonce)
				dos.write(encodeCompressedPoint(peerEphemeralPub))
				dos.write(encodeCompressedPoint(signerEphemeralPub))
				dos.writeBoolean(isRelay)
				dos.writeBoolean(isBridge)
			}
			return baos.toByteArray()
		}

		fun read(dis: DataInputStream): ChallengeResponseMessage {
			val type = StringWritable.read(dis).str
			if (type != this.type) error("Invalid message type: $type")
			val peer = Peer.read(dis)
			val signature = Signature.read(dis)
			val isRelay = dis.readBoolean()
			val isBridge = dis.readBoolean()
			return ChallengeResponseMessage(peer, signature, isRelay, isBridge)
		}
	}
}
