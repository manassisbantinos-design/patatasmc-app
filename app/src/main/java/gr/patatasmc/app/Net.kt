package gr.patatasmc.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * All downloads come from the projects' own official APIs at runtime.
 * PatatasMC redistributes no Minecraft, Leaf, Geyser, Playit or Pumpkin binaries.
 */
object Net {
    // Leaf's Cloudflare front door 403s plain app User-Agents (verified
    // 2026-12-24: "PatatasMC/0.1.2 (...)" and curl/Dalvik/Java UAs got the
    // Cloudflare "Attention Required" page on dl.leafmc.one, while the
    // standard Mozilla-compatible form below got 200 for the versions list
    // and builds/latest of all 9 Leaf versions). Keep the honest app name
    // and version in the UA; do not simplify it back.
    private const val UA = "Mozilla/5.0 (compatible; PatatasMC/0.3.0; Android)"

    fun getJson(url: String): JSONObject {
        val text = getText(url)
        return JSONObject(text)
    }

    fun getJsonArray(url: String): JSONArray = JSONArray(getText(url))

    // Every getText caller is a small JSON API (Leaf versions, GitHub
    // releases, Modrinth/Fabric search — all well under 1 MB). Cap the
    // body so a huge/error page cannot OOM the app on a low-RAM phone
    // next to the running server; downloads use the streaming path.
    private const val MAX_TEXT_CHARS = 4_000_000

    fun getText(url: String): String {
        val conn = open(url)
        conn.inputStream.bufferedReader().use { reader ->
            val sb = StringBuilder()
            val buf = CharArray(8192)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                if (sb.length + n > MAX_TEXT_CHARS) {
                    conn.disconnect()
                    throw IllegalStateException(
                        "Response too large (>${MAX_TEXT_CHARS / 1_000_000} MB) for $url"
                    )
                }
                sb.append(buf, 0, n)
            }
            return sb.toString()
        }
    }

    private fun open(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        // Manual redirects, https only: HttpURLConnection auto-follow
        // happily downgrades https -> http, and several downloads have
        // no checksum (Geyser/Fabric "latest"), so a downgraded hop
        // would be undetectable MITM. Cap the chain, resolve relative
        // Location against the current URL, and re-apply headers
        // (incl. Range) on every hop -- auto-follow drops them, which
        // silently turned resumes into full re-downloads.
        var current = URL(url)
        var redirects = 0
        while (true) {
            if (!current.protocol.equals("https", ignoreCase = true)) {
                throw IllegalStateException(
                    "Refusing non-https download URL: $current"
                )
            }
            val conn = current.openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/json")
            // Identity only: a transparent gzip body would make byte
            // counts, Range resume and checksums disagree with the
            // published file.
            conn.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException(
                        "HTTP $code without Location for $current"
                    )
                }
                if (++redirects > 5) {
                    throw IllegalStateException(
                        "Too many redirects (>5) for $url"
                    )
                }
                current = URL(current, location)
                continue
            }
            return finishOpen(conn, code, url)
        }
    }

    private fun finishOpen(
        conn: HttpURLConnection,
        code: Int,
        url: String
    ): HttpURLConnection {
        if (code !in 200..299 && code != 416) {
            val hint = try {
                // Only a 160-char hint is kept; never slurp a whole
                // (potentially huge) error page into RAM for it.
                conn.errorStream?.bufferedReader()?.use { r ->
                    val buf = CharArray(16_384)
                    val n = r.read(buf)
                    if (n <= 0) "" else String(buf, 0, n)
                }
                    ?.replace(Regex("<[^>]+>"), " ")
                    ?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
            } catch (e: Exception) {
                null
            }
            conn.disconnect()
            throw IllegalStateException(
                "HTTP $code for $url" + if (!hint.isNullOrBlank()) " — $hint" else ""
            )
        }
        return conn
    }

    // One writer per destination: two starts/plugin installs racing the
    // same .part file gave checksum mismatch + ENOENT on the phone
    // (2026-12-24), one deleting/renaming the other's partial file.
    private val downloadLocks = ConcurrentHashMap<String, Any>()

    /**
     * Download to [dest] via a resumable .part file in the same folder,
     * verifying size + sha256/sha512 when given, then atomically rename
     * over [dest] (the old file survives until the replacement is proven
     * good). A dropped mobile connection resumes with HTTP Range instead
     * of restarting an 80 MB jar from zero, and a truncated stream is
     * retried, never mistaken for a finished file.
     * Returns true if a fresh download happened, false if already valid.
     */
    fun download(
        url: String,
        dest: File,
        sha256: String? = null,
        sha512: String? = null,
        expectedSize: Long = -1,
        onProgress: (String) -> Unit = {}
    ): Boolean {
        val lock = downloadLocks.computeIfAbsent(dest.canonicalPath) { Any() }
        synchronized(lock) {
            return downloadLocked(url, dest, sha256, sha512, expectedSize, onProgress)
        }
    }

    private fun downloadLocked(
        url: String,
        dest: File,
        sha256: String?,
        sha512: String?,
        expectedSize: Long,
        onProgress: (String) -> Unit
    ): Boolean {
        // Cache hit ONLY when a checksum proves the existing file is
        // byte-identical. The old check returned "already valid" for
        // ANY non-empty file when no checksum was given, so a corrupt
        // Geyser/Fabric/NeoForge jar could never be repaired by
        // re-downloading -- callers that cache-check before calling
        // (valid jar / marker) never reach here on a cache hit.
        if (dest.isFile && dest.length() > 0 &&
            (sha256 != null || sha512 != null) &&
            (expectedSize <= 0 || dest.length() == expectedSize) &&
            checksumOk(dest, sha256, sha512)
        ) return false

        val parent = dest.parentFile
            ?: throw IllegalStateException("No folder for ${dest.name}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IllegalStateException("Cannot create folder ${parent.absolutePath}")
        }
        val part = File(parent, dest.name + ".part")
        // A .part larger than the real file can never become valid.
        if (expectedSize > 0 && part.length() > expectedSize) part.delete()
        // No checksum + no size (e.g. Geyser "latest"): a leftover
        // .part may be from an older build, and Range-appending the
        // new build onto it would splice two files into a corrupt
        // jar nothing can detect. Start those fresh; they are small.
        if (sha256 == null && sha512 == null && expectedSize <= 0 &&
            part.exists()) part.delete()
        if (expectedSize > 0) {
            val needed = (expectedSize - part.length()).coerceAtLeast(0) + 8L * 1024 * 1024
            val free = parent.usableSpace
            if (free in 1 until needed) {
                throw IllegalStateException(
                    "Not enough storage for ${dest.name}: need about " +
                        "${needed / (1024 * 1024)} MB free, phone has " +
                        "${free / (1024 * 1024)} MB free. Delete some files and try again."
                )
            }
        }

        var lastError: Exception? = null
        var freshRestarts = 0
        for (attempt in 1..6) {
            try {
                val resumeFrom = if (part.isFile) part.length() else 0L
                if (expectedSize > 0 && resumeFrom == expectedSize) {
                    // Complete on disk already; fall through to verify.
                } else {
                    val headers = if (resumeFrom > 0)
                        mapOf("Range" to "bytes=$resumeFrom-") else emptyMap()
                    val conn = open(url, headers)
                    try {
                        when {
                            conn.responseCode == 416 && resumeFrom > 0 -> {
                                // Server says our offset is past the end:
                                // verify what we have, else start fresh.
                                if (expectedSize <= 0 || resumeFrom != expectedSize) {
                                    part.delete()
                                    throw IllegalStateException(
                                        "Resume offset rejected for ${dest.name}, restarting download"
                                    )
                                }
                            }
                            conn.responseCode == 206 && resumeFrom > 0 -> {
                                // Append ONLY if the server proves this
                                // body starts exactly at our offset.
                                // A 206 with a different start (proxy
                                // bug, or the upstream file changed
                                // between attempts) spliced onto the
                                // .part makes a corrupt jar; with no
                                // checksum (e.g. Geyser "latest")
                                // nothing downstream could detect it.
                                // Discard the partial and restart fresh
                                // instead of appending blind.
                                val range = parseContentRange(
                                    conn.getHeaderField("Content-Range")
                                )
                                val lengthOk = conn.contentLengthLong <= 0 ||
                                    range == null ||
                                    conn.contentLengthLong ==
                                        range.end - range.start + 1
                                if (range == null ||
                                    range.start != resumeFrom ||
                                    !lengthOk ||
                                    (range.total > 0 && expectedSize > 0 &&
                                        range.total != expectedSize)
                                ) {
                                    part.delete()
                                    throw IllegalStateException(
                                        "Resume range mismatch for " +
                                            "${dest.name} (wanted bytes " +
                                            "$resumeFrom-, got " +
                                            "${conn.getHeaderField("Content-Range")}), " +
                                            "restarting download"
                                    )
                                }
                                val total = if (range.total > 0)
                                    range.total else expectedSize
                                streamToPart(conn, part, append = true, total, dest, onProgress)
                            }
                            else -> {
                                // 200: server ignored Range (or fresh start).
                                if (resumeFrom > 0) {
                                    onProgress(
                                        "Server cannot resume ${dest.name}, downloading from start"
                                    )
                                }
                                val total = when {
                                    expectedSize > 0 -> expectedSize
                                    conn.contentLengthLong > 0 -> conn.contentLengthLong
                                    else -> -1
                                }
                                streamToPart(conn, part, append = false, total, dest, onProgress)
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }

                if (!part.isFile) {
                    throw IllegalStateException(
                        "Download of ${dest.name} vanished (${part.absolutePath}); retrying"
                    )
                }
                if (expectedSize > 0 && part.length() != expectedSize) {
                    throw IllegalStateException(
                        "Download incomplete for ${dest.name}: " +
                            "${part.length() / (1024 * 1024)}/${expectedSize / (1024 * 1024)} MB, resuming"
                    )
                }
                if (!checksumOk(part, sha256, sha512)) {
                    // Full-size but wrong bytes: the partial is corrupt
                    // (bad resume splice / flipped bytes). Discard and
                    // re-download fresh instead of failing forever.
                    val got = when {
                        sha256 != null -> hash(part, "SHA-256").take(12)
                        sha512 != null -> hash(part, "SHA-512").take(12)
                        else -> "?"
                    }
                    part.delete()
                    freshRestarts++
                    if (freshRestarts > 2) {
                        throw IllegalStateException(
                            "Checksum mismatch for ${dest.name} after fresh " +
                                "re-downloads (got $got…); network may be corrupting it, try Wi-Fi"
                        )
                    }
                    onProgress("Checksum mismatch for ${dest.name}, re-downloading fresh…")
                    continue
                }

                // Verified: only now replace the old file, atomically
                // (same folder = same filesystem rename-over; never
                // delete dest first, that left a no-file window if
                // the process died between delete and rename).
                if (!part.renameTo(dest)) {
                    val tmp = File(parent, dest.name + ".tmp")
                    tmp.delete()
                    part.copyTo(tmp, overwrite = true)
                    if (!tmp.renameTo(dest)) {
                        tmp.delete()
                        throw IllegalStateException("Cannot move ${dest.name} into place")
                    }
                    part.delete()
                }
                onProgress("Downloaded ${dest.name} (${dest.length() / (1024 * 1024)} MB)")
                return true
            } catch (e: Exception) {
                // Storage-full will not fix itself between retries;
                // fail now with the clear message (the .part is kept,
                // so Play after freeing space resumes, not restarts).
                if (e.message?.startsWith("Not enough free storage") == true)
                    throw e
                lastError = e
                if (attempt < 6) {
                    val have = if (part.isFile) part.length() / (1024 * 1024) else 0
                    onProgress(
                        "Download ${dest.name} interrupted (${e.message}); " +
                            "retry ${attempt + 1}/6, resuming from $have MB…"
                    )
                    Thread.sleep(attempt * 2000L)
                }
            }
        }
        throw IllegalStateException(
            "Download failed for ${dest.name} after retries: ${lastError?.message}. " +
                "Check connection/storage and press Play again — it resumes, not restarts.",
            lastError
        )
    }

    private fun streamToPart(
        conn: HttpURLConnection,
        part: File,
        append: Boolean,
        total: Long,
        dest: File,
        onProgress: (String) -> Unit
    ) {
        var done = if (append && part.isFile) part.length() else 0L
        var lastReport = done
        var overshoot = false
        // In-stream guards, mirroring BackupManager: the size check
        // used to run only AFTER the whole body was written, so a
        // server sending more than declared (or a chunked body with
        // no length at all -- Fabric/NeoForge/modpack downloads)
        // could fill the phone to 0 free before anything aborted,
        // and the retry loop then resumed appending onto the
        // oversized .part. Abort mid-stream instead: past the
        // declared total the bytes can never become the real file,
        // and below 64 MB free we stop with margin to spare.
        fun checkFreeSpace() {
            val free = part.parentFile?.usableSpace ?: 0L
            if (free in 1 until 64L * 1024 * 1024)
                throw IllegalStateException(
                    "Not enough free storage to download ${dest.name} " +
                        "safely (${free / (1024 * 1024)} MB free). " +
                        "Delete old backups or apps and try again.")
        }
        checkFreeSpace()
        var sinceSpaceCheck = 0L
        conn.inputStream.use { input ->
            java.io.FileOutputStream(part, append).buffered().use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    done += n
                    sinceSpaceCheck += n
                    if (total > 0 && done > total) { overshoot = true; break }
                    if (sinceSpaceCheck >= 16L * 1024 * 1024) {
                        sinceSpaceCheck = 0
                        checkFreeSpace()
                    }
                    if (done - lastReport > 4 * 1024 * 1024) {
                        lastReport = done
                        val mb = done / (1024 * 1024)
                        val totalMb = if (total > 0) "/${total / (1024 * 1024)}" else ""
                        onProgress("Downloading ${dest.name}: $mb$totalMb MB")
                    }
                }
                output.flush()
            }
        }
        if (overshoot) {
            // Spliced/lying body: the .part can never verify, drop
            // it so the retry starts fresh instead of resuming
            // past the end of the real file.
            part.delete()
            throw IllegalStateException(
                "Server sent more than the declared size for " +
                    "${dest.name} (>${total / (1024 * 1024)} MB), " +
                    "restarting download"
            )
        }
        if (total > 0 && done != total) {
            throw IllegalStateException(
                "Connection dropped at ${done / (1024 * 1024)}/${total / (1024 * 1024)} MB"
            )
        }
    }

    /** Parsed "bytes start-end/total" (total -1 when "*"). Null if
     *  the header is missing/malformed or internally inconsistent
     *  (end < start, end >= total) -- callers must not append then. */
    private data class ContentRange(val start: Long, val end: Long, val total: Long)

    private fun parseContentRange(header: String?): ContentRange? {
        val m = header?.trim()?.let {
            Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
                .matchEntire(it)
        } ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        val total = if (m.groupValues[3] == "*") -1L
            else m.groupValues[3].toLongOrNull() ?: return null
        if (end < start) return null
        if (total > 0 && end >= total) return null
        return ContentRange(start, end, total)
    }

    private fun checksumOk(file: File, sha256: String?, sha512: String?): Boolean =
        when {
            sha256 != null -> hash(file, "SHA-256").equals(sha256.trim(), true)
            sha512 != null -> hash(file, "SHA-512").equals(sha512.trim(), true)
            else -> true
        }

    fun hash(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

object LeafApi {
    // Verified 2026-12-24: dl.leafmc.one/v3/projects/leaf/versions
    // Leaf 26.x needs Java 25, Leaf 1.21.x needs Java 21.
    /**
     * ALL versions the official API lists — supported and unsupported alike,
     * newest first. Parsing is per-item tolerant: one odd entry (missing
     * java/support fields) must never drop the whole list back to a fallback.
     * Verified 2026-12-24: API returned 9 versions, 26.3 down to 1.21.4.
     */
    fun versions(): List<LeafVersion> {
        val root = Net.getJson("https://dl.leafmc.one/v3/projects/leaf/versions")
        val arr = root.getJSONArray("versions")
        val out = mutableListOf<LeafVersion>()
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val v = entry.optJSONObject("version") ?: entry
            val id = v.optString("id").trim()
            // The id becomes mcVersion, which callers interpolate
            // into cache filenames ("fabric-$mcVersion.jar",
            // "$mcVersion-<leaf jar>") and pipe markers: a remote
            // id with "/" or "|" must never reach those sinks.
            if (!isSafeVersionSegment(id)) continue
            val javaMin = v.optJSONObject("java")?.optJSONObject("version")
                ?.optInt("minimum", 0)?.takeIf { it > 0 }
                ?: inferJavaMinimum(id)
            val supported = v.optJSONObject("support")?.optString("status") == "SUPPORTED"
            out += LeafVersion(id = id, javaMinimum = javaMin, supported = supported)
        }
        return out.distinctBy { it.id }
            .sortedWith(compareByDescending { versionKey(it.id) })
    }

    /** Java floor by Minecraft version, only if the API omits it. */
    fun inferJavaMinimum(mcVersion: String): Int {
        val parts = mcVersion.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val major = parts.getOrElse(0) { 0 }
        val minor = parts.getOrElse(1) { 0 }
        val patch = parts.getOrElse(2) { 0 }
        return when {
            major >= 26 -> 25
            major == 1 && (minor > 20 || (minor == 20 && patch >= 5)) -> 21
            else -> 17
        }
    }

    /** Numeric sort key so 1.21.11 > 1.21.8 and 26.3 > 1.21.11. */
    fun versionKey(id: String): Long {
        val parts = id.split(".").map { it.takeWhile(Char::isDigit).toLongOrNull() ?: 0L }
        var key = 0L
        for (i in 0 until 4) key = key * 1000 + (parts.getOrElse(i) { 0L } % 1000)
        return key
    }

    data class Build(val fileName: String, val url: String, val sha256: String, val size: Long = -1, val source: String = "dl.leafmc.one")

    fun latestBuild(mcVersion: String): Build {
        requireSafeVersionSegment(mcVersion, "Minecraft version")
        // Patatas fetch only for the 9 target versions; anything
        // else (future/unknown MC) goes straight to stock instead
        // of burning two GitHub calls on a tag that cannot exist.
        if (PatatasFork.leafEnabled &&
            PatatasFork.isPatatasLeafVersion(mcVersion)) {
            try {
                // Per-version tag first, latest release second;
                // strict token match + paperclip preference so a
                // multi-jar release cannot hand us a mojmap/sources
                // jar or another version's jar (see PatatasFork).
                fun pick(assets: List<GitHubApi.Asset>) = assets
                    .filter {
                        PatatasFork.isPatatasLeafAsset(it.name, mcVersion) &&
                            it.sha256 != null && it.size > 0
                    }
                    .minByOrNull {
                        PatatasFork.patatasLeafAssetRank(it.name)
                    }
                // Tagged release wins over latest even if latest
                // happens to carry a paperclip-named jar.
                val asset = pick(try {
                    GitHubApi.releaseAssets(PatatasFork.LEAF_REPO,
                        PatatasFork.leafReleaseTag(mcVersion))
                } catch (_: Exception) { emptyList() }) ?: pick(try {
                    GitHubApi.releaseAssets(PatatasFork.LEAF_REPO)
                } catch (_: Exception) { emptyList() })
                    ?: throw IllegalStateException(
                        "no Patatas Leaf jar for $mcVersion")
                return Build(safeDownloadFileName(asset.name, "leaf"),
                    asset.url, asset.sha256!!,
                    asset.size, PatatasFork.LEAF_REPO)
            } catch (_: Exception) {
                // Fall through to stock Leaf; caller logs the build
                // actually used, never claims the fork on fallback.
            }
        }
        val root = Net.getJson(
            "https://dl.leafmc.one/v3/projects/leaf/versions/$mcVersion/builds/latest"
        )
        val dl = root.getJSONObject("downloads").getJSONObject("server:default")
        val sha = dl.getJSONObject("checksums").getString("sha256").trim().lowercase()
        require(sha.matches(Regex("[0-9a-f]{64}"))) {
            "Leaf API returned a bad sha256 for $mcVersion"
        }
        return Build(
            // Remote name: it lands in the pipe-delimited
            // .leaf-build marker and later in
            // File(leafCacheDir, "$mcVersion-<name>") on version
            // switch, so "../../x" or "a|b" must be neutralised
            // here, same as Modrinth filenames below.
            fileName = safeDownloadFileName(dl.getString("name"), "leaf"),
            url = dl.getString("url"),
            sha256 = sha,
            // Verified live 2026-12-24: 26.1.2 build 3, size 83696220,
            // sha256 matches the downloaded jar byte for byte. The size
            // lets us spot a truncated download before the checksum.
            size = dl.optLong("size", -1)
        )
    }
}

object GitHubApi {
    data class Asset(val name: String, val url: String, val sha256: String?, val size: Long)

    fun releaseAssets(repo: String, tag: String? = null): List<Asset> {
        val url = if (tag == null)
            "https://api.github.com/repos/$repo/releases/latest"
        else
            "https://api.github.com/repos/$repo/releases/tags/$tag"
        val root = Net.getJson(url)
        val arr = root.getJSONArray("assets")
        val out = mutableListOf<Asset>()
        for (i in 0 until arr.length()) {
            val a = arr.getJSONObject(i)
            out += Asset(
                // Remote name: callers do File(downloadsDir, name)
                // (Java archive) and stamp it into pipe markers, so
                // "../../evil-arm64.tar.xz" must collapse to its
                // basename before it leaves this API boundary.
                name = safeDownloadFileName(
                    a.getString("name"), "download", fallbackExt = ""),
                url = a.getString("browser_download_url"),
                // Length alone accepted 64 non-hex chars as a
                // "verified" digest; require real hex, normalised.
                sha256 = a.optString("digest").removePrefix("sha256:")
                    .trim().lowercase()
                    .takeIf { it.matches(Regex("[0-9a-f]{64}")) },
                size = a.optLong("size")
            )
        }
        return out
    }
}

/**
 * Remote filenames (Modrinth / Leaf / GitHub APIs) are untrusted:
 * callers do File(pluginsDir, fileName) / File(downloadsDir, name)
 * and stamp names into pipe-delimited markers in Installer, so
 * "../x.jar" would write outside the target folder and "|" /
 * newlines would corrupt the markers (a corrupted marker field is
 * later reused as a filename, traversal included). Keep only a
 * plain basename, strip marker and control chars, cap length;
 * fall back to "<slug><fallbackExt>".
 */
internal fun safeDownloadFileName(
    raw: String,
    slug: String,
    fallbackExt: String = ".jar"
): String {
    var base = raw.substringAfterLast('/').substringAfterLast('\\')
        .filter { it != '|' && !it.isISOControl() }
        .trim().take(120).trim()
    // 120 multibyte chars can still exceed the 255-byte filename
    // limit; cap bytes too so the download fails nowhere weird.
    while (base.toByteArray(Charsets.UTF_8).size > 200)
        base = base.dropLast(1).trim()
    if (base.isBlank() || base == "." || base == ".." ||
        base.startsWith(".")) {
        val safeSlug = slug.filter {
            it.isLetterOrDigit() || it == '-' || it == '_'
        }.take(60).ifBlank { "download" }
        return "$safeSlug$fallbackExt"
    }
    return base
}

/**
 * Remote version strings (Leaf version id, Fabric loader/installer,
 * NeoForge build) are interpolated into download URLs and cache
 * filenames ("neoforge-$version-installer.jar",
 * "libraries/.../$version/unix_args.txt"). A value like
 * "26.3/../../evil" passes a prefix check yet traverses, so only a
 * single plain segment is accepted: no separators, no "..", no
 * marker/URL metacharacters. Real versions ("1.21.11", "26.3",
 * "21.11.42-beta", loader "0.20.1") all match.
 */
internal fun isSafeVersionSegment(raw: String): Boolean =
    raw.length in 1..64 && !raw.contains("..") &&
        raw.matches(Regex("[0-9A-Za-z][0-9A-Za-z._+-]*"))

internal fun requireSafeVersionSegment(raw: String, label: String) {
    require(isSafeVersionSegment(raw)) {
        "Refusing unsafe $label from remote API: $raw"
    }
}

/** Modrinth slugs become cache/marker filenames in Installer
 *  ("$slug-$mcVersion-...", ".modpack-$slug", managed "slug=file"
 *  keys), so search hits whose slug is not a plain segment are
 *  dropped instead of reaching those sinks. */
internal fun isSafeSlug(raw: String): Boolean =
    raw.length in 1..64 &&
        raw.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))

object ModrinthApi {
    data class PluginFile(val fileName: String, val url: String, val sha512: String?)

    data class PluginHit(
        val slug: String,
        val title: String,
        val description: String,
        val downloads: Long
    )

    /**
     * Search Modrinth for any Bukkit/Spigot/Paper plugin by name.
     * Verified live 2026-12-24 (query "chunky" returns Chunky first).
     */
    fun searchPlugins(query: String, limit: Int = 10): List<PluginHit> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val facets = URLEncoder.encode(
            "[[\"categories:paper\",\"categories:spigot\",\"categories:bukkit\"]]",
            "UTF-8"
        )
        val root = Net.getJson(
            "https://api.modrinth.com/v2/search?query=$q&limit=$limit&facets=$facets"
        )
        val hits = root.optJSONArray("hits") ?: return emptyList()
        val out = mutableListOf<PluginHit>()
        for (i in 0 until hits.length()) {
            val h = hits.optJSONObject(i) ?: continue
            val slug = h.optString("slug").trim()
            if (!isSafeSlug(slug)) continue
            out += PluginHit(
                slug = slug,
                title = h.optString("title", slug),
                description = h.optString("description"),
                downloads = h.optLong("downloads")
            )
        }
        return out
    }

    /** Latest Paper/Leaf-compatible file of a Modrinth plugin for a Minecraft version. */
    fun latestPlugin(slug: String, mcVersion: String): PluginFile? {
        val loaders = URLEncoder.encode("[\"paper\",\"spigot\",\"bukkit\"]", "UTF-8")
        val versions = URLEncoder.encode("[\"$mcVersion\"]", "UTF-8")
        val safeSlug = URLEncoder.encode(slug, "UTF-8")
        val arr = Net.getJsonArray(
            "https://api.modrinth.com/v2/project/$safeSlug/version" +
                "?loaders=$loaders&game_versions=$versions"
        )
        if (arr.length() == 0) return null
        val files = arr.getJSONObject(0).getJSONArray("files")
        var chosen = files.getJSONObject(0)
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            if (f.optBoolean("primary")) chosen = f
        }
        return PluginFile(
            fileName = safeDownloadFileName(
                chosen.optString("filename"), slug),
            url = chosen.getString("url"),
            sha512 = chosen.optJSONObject("hashes")?.optString("sha512")
                ?.takeIf { it.isNotBlank() }
        )
    }
}

/** Curated one-tap plugins (Modrinth slugs). Geyser/Floodgate are handled separately. */
val CURATED_PLUGINS = listOf(
    "viaversion" to "ViaVersion — newer Java versions can join",
    "viabackwards" to "ViaBackwards — older Java versions can join (adds ViaVersion)",
    "viarewind" to "ViaRewind — very old Java versions (1.8/1.9) can join (adds ViaVersion + ViaBackwards)",
    "luckperms" to "LuckPerms — permissions",
    "essentialsx" to "EssentialsX — homes, kits, economy basics",
    // Slugs verified live on Modrinth 2027-01-01 (paper/26.3):
    // plain "vault" and "authme" are 404 there, so ticking them
    // could never install anything. VaultUnlocked is the Vault
    // API fork on Modrinth (2.21.1); AuthMeReloaded is the
    // AuthMe project there (6.1.0). Old saved selections are
    // migrated in Prefs.load (Models.kt).
    "vaultunlocked" to "VaultUnlocked — economy/permission API (Vault)",
    "griefprevention" to "GriefPrevention — land claims",
    "authmereloaded" to "AuthMe — login passwords (cracked mode)",
    "skinsrestorer" to "SkinRestorer — skins in offline mode",
    "chunky" to "Chunky — pre-generate chunks (less lag exploring)",
    "coreprotect" to "CoreProtect — block logging / rollback",
    "worldedit" to "WorldEdit — building tools"
)

/** Curated one-tap mods (Modrinth slugs) for Fabric/NeoForge. */
val CURATED_MODS = listOf(
    "fabric-api" to "Fabric API — needed by most Fabric mods",
    // FerriteCore/Lithium/Krypton are NOT here on purpose: each
    // has its own boost toggle in Advanced (default ON;
    // FerriteCore+Lithium Fabric/NeoForge, Krypton Fabric only),
    // so there is exactly one switch controlling each.
    "chunky" to "Chunky — pre-generate chunks",
    "simple-voice-chat" to "Simple Voice Chat — talk in game",
    "squaremap" to "squaremap — live world map in browser",
    "geyser" to "Geyser — Bedrock phones join (Fabric)",
    "floodgate" to "Floodgate — Bedrock without Java account"
)

/** Modrinth search/install for mods + modpacks (plugins above). */
object ModrinthMods {
    fun search(query: String, loader: String, projectType: String, limit: Int = 10):
        List<ModrinthApi.PluginHit> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val facets = URLEncoder.encode(
            "[[\"categories:$loader\"],[\"project_type:$projectType\"]]", "UTF-8")
        val root = Net.getJson(
            "https://api.modrinth.com/v2/search?query=$q&limit=$limit&facets=$facets")
        val hits = root.optJSONArray("hits") ?: return emptyList()
        val out = mutableListOf<ModrinthApi.PluginHit>()
        for (i in 0 until hits.length()) {
            val h = hits.optJSONObject(i) ?: continue
            val slug = h.optString("slug").trim()
            if (!isSafeSlug(slug)) continue
            out += ModrinthApi.PluginHit(
                slug, h.optString("title", slug),
                h.optString("description"), h.optLong("downloads"))
        }
        return out
    }

    /** Latest file for loader+MC version. Modpacks use loader of the
     *  pack (fabric/neoforge) and the .mrpack file. */
    fun latestFile(slug: String, mcVersion: String, loader: String):
        ModrinthApi.PluginFile? {
        val loaders = URLEncoder.encode("[\"$loader\"]", "UTF-8")
        val versions = URLEncoder.encode("[\"$mcVersion\"]", "UTF-8")
        val safe = URLEncoder.encode(slug, "UTF-8")
        val arr = Net.getJsonArray(
            "https://api.modrinth.com/v2/project/$safe/version" +
                "?loaders=$loaders&game_versions=$versions")
        if (arr.length() == 0) return null
        val files = arr.getJSONObject(0).getJSONArray("files")
        var chosen = files.getJSONObject(0)
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            if (f.optBoolean("primary")) chosen = f
        }
        return ModrinthApi.PluginFile(
            safeDownloadFileName(chosen.optString("filename"), slug),
            chosen.getString("url"),
            chosen.optJSONObject("hashes")?.optString("sha512")
                ?.takeIf { it.isNotBlank() })
    }
}

object FabricApi {
    /** Official Fabric server launcher jar URL for a Minecraft version.
     *  meta.fabricmc.net verified live 2026-12-24 (loader 0.20.1,
     *  installer 2.0.1, server/jar endpoint 200). */
    fun serverJarUrl(mcVersion: String): String {
        requireSafeVersionSegment(mcVersion, "Minecraft version")
        val loaderArr = Net.getJsonArray(
            "https://meta.fabricmc.net/v2/versions/loader/$mcVersion")
        require(loaderArr.length() > 0) {
            "Fabric has no loader for Minecraft $mcVersion yet" }
        val loader = loaderArr.getJSONObject(0)
            .getJSONObject("loader").getString("version")
        val installerArr = Net.getJsonArray(
            "https://meta.fabricmc.net/v2/versions/installer")
        val installer = installerArr.getJSONObject(0).getString("version")
        // Remote versions go straight into the download URL path:
        // "../../.." or "?x" would retarget the jar download.
        requireSafeVersionSegment(loader, "Fabric loader version")
        requireSafeVersionSegment(installer, "Fabric installer version")
        return "https://meta.fabricmc.net/v2/versions/loader/" +
            "$mcVersion/$loader/$installer/server/jar"
    }
}

object NeoForgeApi {
    /** Latest NeoForge build for a Minecraft version. Naming verified
     *  live 2026-12-24: 1.21.11 -> 21.11.x, 26.3 -> 26.3.x. */
    fun latestVersion(mcVersion: String): String {
        requireSafeVersionSegment(mcVersion, "Minecraft version")
        val prefix = (if (mcVersion.startsWith("1."))
            mcVersion.removePrefix("1.") else mcVersion) + "."
        val root = Net.getJson(
            "https://maven.neoforged.net/api/maven/versions/releases/" +
                "net/neoforged/neoforge")
        val arr = root.getJSONArray("versions")
        // Prefix alone is not enough: "26.3/../../evil" starts
        // with the prefix yet traverses once Installer builds
        // "neoforge-$version-installer.jar" / the args-file path.
        val matches = (0 until arr.length()).map { arr.getString(it) }
            .filter { it.startsWith(prefix) && isSafeVersionSegment(it) }
        require(matches.isNotEmpty()) {
            "NeoForge has no build for Minecraft $mcVersion yet" }
        return matches.lastOrNull { !it.contains("beta") } ?: matches.last()
    }

    fun installerUrl(version: String): String {
        requireSafeVersionSegment(version, "NeoForge version")
        return "https://maven.neoforged.net/releases/net/neoforged/neoforge/" +
            "$version/neoforge-$version-installer.jar"
    }
}
