package co.shaypunter.worldexplorer.update

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONException
import org.json.JSONObject

/** The newest published release and the APK to download for it. */
data class ReleaseInfo(
    /** Version without the leading `v`, e.g. `0.5.0`. */
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    /** Lower-case hex SHA-256 of the APK when GitHub publishes one, else null. */
    val sha256: String?,
    /** Where the APK's `.sig` file is, null when the release has none. */
    val signatureUrl: String? = null,
    /** Our signature (Base64) from [signatureUrl], once fetched (#7606). */
    val signature: String? = null
)

/** The feed answered, but nothing in it says what the newest version is or where to get it (#7627). */
class UnusableReleaseException(message: String) : IOException(message)

/** One file attached to a release. */
data class ReleaseAsset(
    val name: String,
    val url: String,
    val size: Long,
    val contentType: String?,
    val state: String?,
    val digest: String?
)

const val APK_CONTENT_TYPE = "application/vnd.android.package-archive"

/**
 * The APK to install from a release's assets: `WorldExplorer-vX.Y.Z.apk` (the
 * name the release workflow gives it) when present, otherwise the only `.apk`.
 * Assets still uploading are skipped. Null when nothing fits, or when several
 * unnamed APKs leave it ambiguous.
 */
fun pickApkAsset(assets: List<ReleaseAsset>, version: String): ReleaseAsset? {
    val apks = assets.filter {
        (it.state == null || it.state == "uploaded") &&
            it.size > 0 &&
            (it.name.endsWith(".apk", ignoreCase = true) || it.contentType == APK_CONTENT_TYPE)
    }
    val bare = version.removePrefix("v").removePrefix("V")
    apks.firstOrNull { it.name.equals("WorldExplorer-v$bare.apk", ignoreCase = true) }?.let { return it }
    apks.filter { it.name.startsWith("WorldExplorer", ignoreCase = true) }.singleOrNull()?.let { return it }
    return apks.singleOrNull()
}

/** Where GitHub serves release assets from (the download link, and its redirects). */
internal val APK_HOSTS = setOf(
    "github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com"
)

/** Debug builds' fake feed (UpdateE2ETest) serves the APK from the device itself. */
private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost")

/**
 * Whether the APK link may be downloaded: https on GitHub's own hosts, default
 * port, no user info (#5617). [allowInsecureUrls] (debug builds) also lets
 * through http and https on the loopback address, for tests.
 */
fun isAllowedApkUrl(url: String, allowInsecureUrls: Boolean = false): Boolean {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return false
    }
    val host = uri.host?.lowercase() ?: return false
    if (uri.rawUserInfo != null) return false
    val local = allowInsecureUrls && host in LOOPBACK_HOSTS
    return when (uri.scheme?.lowercase()) {
        "https" -> local || (host in APK_HOSTS && (uri.port == -1 || uri.port == 443))
        "http" -> local
        else -> false
    }
}

/** `sha256:ABC…` → `abc…`; null for any other digest or a malformed one. */
fun sha256FromDigest(digest: String?): String? {
    if (digest == null) return null
    val (algorithm, hex) = digest.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
    if (!algorithm.equals("sha256", ignoreCase = true)) return null
    return hex.lowercase().takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
}

/**
 * Reads GitHub's "latest release" JSON (`GET /repos/{owner}/{repo}/releases/latest`).
 * Whether it's newer than the installed version is the caller's question. Drafts,
 * pre-releases, tags that aren't versions, releases without a usable APK and
 * anything that isn't valid JSON throw: they don't mean "up to date".
 */
@Throws(UnusableReleaseException::class)
fun parseLatestRelease(json: String, allowInsecureUrls: Boolean = false): ReleaseInfo {
    fun unusable(why: String): Nothing = throw UnusableReleaseException(why)
    return try {
        val root = JSONObject(json)
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) unusable("the release isn't published")
        val tag = root.optString("tag_name")
        if (Version.parse(tag) == null) unusable("the release has no version")
        val version = tag.removePrefix("v").removePrefix("V")

        val assetsJson = root.optJSONArray("assets") ?: unusable("the release has no files")
        val assets = (0 until assetsJson.length()).mapNotNull { i ->
            val a = assetsJson.optJSONObject(i) ?: return@mapNotNull null
            ReleaseAsset(
                name = a.optString("name"),
                url = a.optString("browser_download_url"),
                size = a.optLong("size"),
                contentType = a.optStringOrNull("content_type"),
                state = a.optStringOrNull("state"),
                digest = a.optStringOrNull("digest")
            )
        }
        val apk = pickApkAsset(assets, version) ?: unusable("v$version has no APK")
        if (!isAllowedApkUrl(apk.url, allowInsecureUrls)) unusable("refused the download link of v$version")
        val signature = assets.firstOrNull { it.name == "${apk.name}.sig" }

        ReleaseInfo(
            version = version,
            apkName = apk.name,
            apkUrl = apk.url,
            apkSize = apk.size,
            sha256 = sha256FromDigest(apk.digest),
            signatureUrl = signature?.url?.takeIf { isAllowedApkUrl(it, allowInsecureUrls) }
        )
    } catch (_: JSONException) {
        unusable("the answer isn't valid JSON")
    }
}

private fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
