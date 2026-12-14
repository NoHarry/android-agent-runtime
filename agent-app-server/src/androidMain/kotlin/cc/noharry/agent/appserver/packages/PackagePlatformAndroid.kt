package cc.noharry.agent.appserver.packages

import cc.noharry.agent.appserver.skills.checkCustomSkill
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec

internal actual fun isValidPublisherKey(encoded: ByteArray): Boolean = publisherKey(encoded) != null

internal actual fun verifyEcdsaP256Signature(encodedKey: ByteArray, payload: ByteArray, signature: ByteArray): Boolean {
    val key = publisherKey(encodedKey) ?: return false
    return try {
        Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initVerify(key)
            update(payload)
            verify(signature)
        }
    } catch (_: GeneralSecurityException) {
        false
    }
}

internal actual fun validatePackageSkill(text: String): SkillValidationResult {
    val check = checkCustomSkill(text, emptySet())
    return SkillValidationResult(check.name, check.errors.firstOrNull()?.code?.name)
}

internal actual fun defaultJsSandboxEngine(): JsSandboxEngine = AndroidQuickJsSandbox

/**
 * [encoded] as an ECDSA key on P-256, or null when it is not one in the one form a publisher's key takes: a DER
 * SubjectPublicKeyInfo naming the curve P-256 (not giving its parameters) with the point uncompressed, 91 bytes. The
 * form is checked byte by byte before any provider reads it, so which keys are taken, and the hex a key is known by,
 * do not depend on the device's security provider.
 */
internal fun publisherKey(encoded: ByteArray): PublicKey? {
    if (!isP256SpkiStructure(encoded)) return null
    return try {
        (KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(X509EncodedKeySpec(encoded)) as? ECPublicKey)?.takeIf { key ->
            key.params.order == P256_ORDER && (key.params.curve.field as? ECFieldFp)?.p == P256_PRIME
        }
    } catch (_: GeneralSecurityException) {
        null
    }
}

private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
private const val KEY_ALGORITHM = "EC"
private const val HEX_RADIX = 16
private val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", HEX_RADIX)
private val P256_PRIME = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", HEX_RADIX)
