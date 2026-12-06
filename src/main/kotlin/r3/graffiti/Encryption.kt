package r3.graffiti

import r3.content.ContentMeta
import r3.encryption.aesGcmEncrypt
import r3.encryption.deriveSubPassword
import r3.io.serialize
import r3.pke.*

fun ContentMeta.encrypt(
	author: Identity,
	recipient: Peer,
	encryptedFileHash: ContentKey,
	masterPass: Password256
): EncryptedContentMetaData {
	val metaKey = deriveSubPassword(masterPass, "meta-aead-key").arr
	val metaAad = author.key.arr + recipient.key.arr + encryptedFileHash.arr
	val eMeta = aesGcmEncrypt(metaKey, this.serialize(), aad = metaAad)

	val (my, kek) = recipient.createShared()
	val passAad = author.key.arr + recipient.key.arr + encodeCompressedPoint(my)
	val ePass = aesGcmEncrypt(kek, masterPass.arr, aad = passAad)

	val sign = author.signMeta(recipient, my, ePass, encryptedFileHash, eMeta)
	return EncryptedContentMetaData(
		eMeta = eMeta,
		author = PeerKey(author.key.arr),
		recipient = IdentityKey(recipient.key.arr),
		my = my,
		ePass = ePass,
		contentKey = encryptedFileHash,
		sign = sign
	)
}
