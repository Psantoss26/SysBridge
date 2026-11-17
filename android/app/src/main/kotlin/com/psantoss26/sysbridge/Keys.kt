package com.psantoss26.sysbridge

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Log
import com.psantoss26.sysbridge.core.Signer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Claves EC P-256 en el Android Keystore; la parte privada no sale nunca del chip.
 * - identidad: entra en el PC sin pedir nada.
 * - desbloqueo: solo firma tras la huella (fase 3); se invalida si cambian las huellas.
 */
object Keys {
    private const val IDENTITY = "sysbridge_identity"
    private const val UNLOCK = "sysbridge_unlock"

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun identity(): Signer = KeystoreSigner(IDENTITY)

    fun unlockSignature(): Signature =
        Signature.getInstance("SHA256withECDSA").apply { initSign(store().getKey(UNLOCK, null) as PrivateKey) }

    fun createIdentity(): ByteArray = generate(IDENTITY) { }

    /** Hay ya identidad (de otro PC emparejado): se reutiliza, que cada PC tiene su clave pública. */
    fun hasIdentity(): Boolean = store().containsAlias(IDENTITY)

    /** Clave pública de desbloqueo ya creada, o `null`. */
    fun unlockPublicKey(): ByteArray? = store().getCertificate(UNLOCK)?.publicKey?.encoded

    /** `null` si el móvil no tiene biometría fuerte con huellas registradas. */
    fun createUnlockKey(ctx: Context): ByteArray? {
        val bm = ctx.getSystemService(BiometricManager::class.java)
        if (bm?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
            store().deleteEntry(UNLOCK)
            return null
        }
        return try {
            generate(UNLOCK) {
                setUserAuthenticationRequired(true)
                setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                setInvalidatedByBiometricEnrollment(true)
            }
        } catch (e: Exception) {
            Log.w("SysBridge", "sin clave de desbloqueo", e)
            null
        }
    }

    fun deleteAll() {
        val ks = store()
        ks.deleteEntry(IDENTITY)
        ks.deleteEntry(UNLOCK)
    }

    private fun generate(alias: String, extra: KeyGenParameterSpec.Builder.() -> Unit): ByteArray {
        store().deleteEntry(alias)
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(strongBox)
            .apply(extra)
            .build()
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        val kp = try {
            gen.initialize(spec(true))
            gen.generateKeyPair()
        } catch (e: StrongBoxUnavailableException) {
            gen.initialize(spec(false))
            gen.generateKeyPair()
        }
        return kp.public.encoded
    }

    private class KeystoreSigner(private val alias: String) : Signer {
        override val publicKey: ByteArray
            get() = store().getCertificate(alias)?.publicKey?.encoded ?: error("falta la clave $alias")

        override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
            initSign(store().getKey(alias, null) as PrivateKey)
            update(data)
            sign()
        }
    }
}
