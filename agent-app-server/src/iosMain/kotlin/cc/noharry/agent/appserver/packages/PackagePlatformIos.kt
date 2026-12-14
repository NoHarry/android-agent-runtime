package cc.noharry.agent.appserver.packages

import kotlin.concurrent.Volatile

/** Optional iOS host hook for verifying ECDSA P-256 package signatures (e.g. via Security.framework / CryptoKit). */
internal fun interface IosPackageSignatureVerifier {
    fun verify(encodedKey: ByteArray, payload: ByteArray, signature: ByteArray): Boolean
}

internal object IosPackageSignatures {
    @Volatile
    private var verifier: IosPackageSignatureVerifier? = null

    fun install(verifier: IosPackageSignatureVerifier?) {
        this.verifier = verifier
    }

    internal fun verify(encodedKey: ByteArray, payload: ByteArray, signature: ByteArray): Boolean =
        verifier?.verify(encodedKey, payload, signature) ?: false
}

internal actual fun isValidPublisherKey(encoded: ByteArray): Boolean = isP256SpkiStructure(encoded)

internal actual fun verifyEcdsaP256Signature(encodedKey: ByteArray, payload: ByteArray, signature: ByteArray): Boolean =
    isP256SpkiStructure(encodedKey) && IosPackageSignatures.verify(encodedKey, payload, signature)

internal actual fun validatePackageSkill(text: String): SkillValidationResult = validatePackageSkillCommon(text)

internal actual fun defaultJsSandboxEngine(): JsSandboxEngine = IosJsSandbox
