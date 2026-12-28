package co.shaypunter.worldexplorer.update

import co.shaypunter.worldexplorer.BuildConfig
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateSignatureTest {

    private val ours = newKey()
    private val name = "WorldExplorer-v0.8.0.apk"
    private val sha = "ab".repeat(32)
    private val good = sign(ours, name, "0.8.0", sha)

    private fun valid(
        key: KeyPair = ours,
        name: String = this.name,
        version: String = "0.8.0",
        sha256: String = sha,
        signature: String = good
    ) = isValidUpdateSignature(publicKey(key), name, version, sha256, signature)

    @Test
    fun theKeyInTheAppIsReadable() {
        val key = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(BuildConfig.UPDATE_PUBLIC_KEY)))
        assertEquals(256, (key as ECPublicKey).params.order.bitLength())
    }

    @Test
    fun acceptsOurSignatureForThisFile() {
        assertTrue(valid())
        assertTrue(valid(sha256 = sha.uppercase(), signature = "$good\n"))
    }

    @Test
    fun refusesEverythingElse() {
        assertFalse("another APK", valid(sha256 = "cd".repeat(32)))
        assertFalse("an old APK offered as a newer version", valid(version = "0.9.0"))
        assertFalse("another file", valid(name = "other.apk"))
        assertFalse("someone else's key", valid(key = newKey()))
        assertFalse("no signature", valid(signature = ""))
        assertFalse("a damaged signature", valid(signature = good.take(40)))
        assertFalse("an error page", valid(signature = "Not Found"))
        assertFalse("no key", isValidUpdateSignature("", name, "0.8.0", sha, good))
    }

    /** The text `scripts/sign-update.mjs` signs, so both sides stay the same. */
    @Test
    fun messageIsTheOneTheReleaseSigns() {
        assertEquals(
            "world-explorer release file\nname=a.apk\nversion=1.2.3\nsha256=ff\n",
            updateMessage("a.apk", "1.2.3", "ff")
        )
    }

    companion object {
        fun newKey(): KeyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

        fun publicKey(key: KeyPair): String = Base64.getEncoder().encodeToString(key.public.encoded)

        fun sign(key: KeyPair, name: String, version: String, sha256: String): String =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key.private)
                update(updateMessage(name, version, sha256).toByteArray())
                Base64.getEncoder().encodeToString(sign())
            }
    }
}
