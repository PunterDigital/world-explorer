package co.shaypunter.worldexplorer.update

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlin.io.encoding.Base64

/**
 * Our own signature on every release APK (#7606). The key lives in Shay's
 * Infisical and never on GitHub, so someone who can change a GitHub release
 * still can't get an APK past this check. `scripts/sign-update.mjs` signs in the
 * Release workflow and builds the same text. ECDSA on P-256, because Android has
 * no Ed25519 of its own before 13.
 *
 * Name and version are part of what is signed, so an old APK (with its real
 * signature) can't be offered again as a newer version.
 */
internal fun updateMessage(name: String, version: String, sha256: String): String =
    "world-explorer release file\nname=$name\nversion=$version\nsha256=$sha256\n"

/**
 * Whether [signature] (Base64) is ours for exactly this file. Anything
 * unreadable counts as no, the key included.
 *
 * @param publicKey SPKI, DER, Base64: the content of `app/update-key.pub`.
 */
fun isValidUpdateSignature(
    publicKey: String,
    name: String,
    version: String,
    sha256: String,
    signature: String
): Boolean = try {
    val key = KeyFactory.getInstance("EC")
        .generatePublic(X509EncodedKeySpec(Base64.Default.decode(publicKey.trim())))
    Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update(updateMessage(name, version, sha256.lowercase()).toByteArray())
        verify(Base64.Default.decode(signature.trim()))
    }
} catch (_: GeneralSecurityException) {
    false
} catch (_: IllegalArgumentException) {
    false
}
