package r3.graffiti

import r3.io.Writable
import r3.pke.BigIntegerWritable
import r3.pke.Peer
import r3.pke.Signature
import r3.pke.toFixedUnsignedBytes
import r3.pke.validateGroupElement
import r3.source.BlockWritable
import r3.source.StringWritable
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger

/**
 * Step 1 of mutual authenticated DH challenge-response handshake.
 *
 * Both peers send this immediately on connection.
 * [nonce] is 32 cryptographically random bytes chosen by the sender.
 * [ephemeralDhPublic] is the sender's fresh ephemeral MODP DH public value g^e mod p.
 */
class ChallengeMessage(
	val nonce: ByteArray,
	val ephemeralDhPublic: BigInteger
) : Writable {
	init {
		require(nonce.size == 32) { "Challenge nonce must be 32 bytes, got ${nonce.size}" }
		validateGroupElement(ephemeralDhPublic)
	}

	override fun write(dos: DataOutputStream) {
		StringWritable(type).write(dos)
		BlockWritable(nonce).write(dos)
		BigIntegerWritable(ephemeralDhPublic).write(dos)
	}

	companion object {
		val type = "challenge"
		fun read(dis: DataInputStream): ChallengeMessage {
			val type = StringWritable.read(dis).str
			if (type != this.type) error("Invalid message type: $type")
			val nonce = BlockWritable.read(dis, maxSize = 64).arr
			val ephemeralDhPublic = BigIntegerWritable.read(dis).bi
			return ChallengeMessage(nonce, ephemeralDhPublic)
		}
	}
}

/**
 * Step 2 of mutual authenticated DH challenge-response handshake.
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
		ourEphemeralPub: BigInteger,
		peerEphemeralPub: BigInteger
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
			peerEphemeralPub: BigInteger,
			signerEphemeralPub: BigInteger,
			isRelay: Boolean,
			isBridge: Boolean
		): ByteArray {
			val baos = ByteArrayOutputStream()
			DataOutputStream(baos).use { dos ->
				dos.write("graffiti-v2-handshake".toByteArray(Charsets.UTF_8))
				dos.write(peerNonce)
				dos.write(peerEphemeralPub.toFixedUnsignedBytes())
				dos.write(signerEphemeralPub.toFixedUnsignedBytes())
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
