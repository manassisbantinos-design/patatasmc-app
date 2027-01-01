package gr.patatasmc.app

import android.content.Context
import android.os.Build
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File

/**
 * Downloads and prepares every runtime piece on first start, from official sources:
 *  - Android OpenJDK (AngelAuraMC/Amethyst builds, GPLv2+CE) for Leaf
 *  - Leaf server jar (dl.leafmc.one v3 API, sha256 verified)
 *  - Geyser + Floodgate (download.geysermc.org v2)
 *  - Pumpkin Android ARM64 binary (GitHub releases, sha256 verified)
 *  - Playit agent Linux aarch64 (GitHub releases, sha256 verified, BSD-2-Clause)
 * Since 0.3.4 the verified Patatas Java 25 + Patatas Leaf CI
 * builds are bundled in assets (sha256-pinned, see PatatasFork) and
 * preferred; the download paths above remain the fallback for other
 * versions. Bundled binaries are gitignored, never pushed.
 */
object Installer {

    fun isArm64(): Boolean =
        Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    /** 64-bit CPU locked to a 32-bit OS (user request 2026-12-29):
     *  SUPPORTED_ABIS has armeabi-v7a but no arm64-v8a. Such phones
     *  run the ARM32 Java/native stack; heap is capped (32-bit
     *  address space) and Pumpkin (no ARM32 build) is unavailable. */
    fun isArm32Only(): Boolean =
        !isArm64() && Build.SUPPORTED_ABIS.any { it == "armeabi-v7a" }

    fun isSupportedArm(): Boolean = isArm64() || isArm32Only()

    /** "arm64" / "arm32" for logs, markers and asset matching. */
    fun archLabel(): String = if (isArm64()) "arm64" else "arm32"

    /** Release-asset name match for this phone's Java runtime.
     *  ARM32 must never pick an arm64/aarch64 tarball (it cannot
     *  exec), and a bare "arm" substring would match "arm64". */
    fun isJavaAssetForArch(name: String): Boolean {
        val n = name.lowercase()
        if (!n.endsWith(".tar.xz")) return false
        return if (isArm64()) {
            "arm64" in n || "aarch64" in n
        } else {
            "arm64" !in n && "aarch64" !in n &&
                ("arm32" in n || "armeabi" in n || "armv7" in n ||
                    "arm-v7" in n || "-arm." in n || "_arm_" in n ||
                    "-arm-" in n)
        }
    }

    /** Returns the java executable, downloading/extracting the JRE if needed. */
    fun ensureJava(context: Context, javaVersion: Int, log: (String) -> Unit): File {
        val dir = Paths.runtimeDir(context, javaVersion)
        // Cache-first across APK updates: everything lives in filesDir,
        // which Android keeps when the new APK is installed over the old
        // one (same package + signing key). A valid cached JRE is used
        // as-is -- no network, no re-download, no re-extract.
        val javaMarker = File(dir, ".patatasmc-java")
        val markerParts = if (javaMarker.isFile)
            javaMarker.readText().trim().split('|') else emptyList()
        val javaMarkerSource = markerParts.getOrNull(4)
        // The marker is written (atomically) only after a full
        // extract, so marker+version match = extract completed.
        // Without it, a first extract interrupted by a kill/storage
        // full can leave bin/java + libjvm + libjava present but
        // truncated, which the existence-only cache check below
        // accepted forever: every start booted a corrupt JRE and
        // never re-extracted. No marker + saved archive on disk
        // therefore re-extracts instead of trusting the runtime.
        // Legacy runtimes with no marker AND no saved archive are
        // still trusted (offline-safe) and stamped below.
        val markerValid =
            markerParts.getOrNull(0) == javaVersion.toString()
        // Patatas Java bundled/fetched is ARM64-only today; on an
        // ARM32 phone stock ARM32 Java is the correct runtime, not
        // a "mismatch" to re-download forever.
        val javaForkMismatch = isArm64() && PatatasFork.javaEnabled &&
            javaMarkerSource != PatatasFork.JAVA_REPO
        if (javaForkMismatch) log("[PatatasMC] Cached stock Java " +
            "will not be reused; " +
            if (isArm64() && javaVersion == PatatasFork.BUNDLED_JAVA_VERSION)
                "installing bundled Patatas Java $javaVersion ARM64 (no download)…"
            else "fetching Patatas Java $javaVersion…")
        val cachedArchive = if (!javaForkMismatch && !markerValid)
            cachedJavaArchive(context, dir, javaVersion) else null
        if (!javaForkMismatch && !markerValid && cachedArchive != null)
            log("[PatatasMC] Java $javaVersion extract looks " +
                "interrupted (no completion marker); re-extracting " +
                "from the saved archive instead of booting a " +
                "possibly truncated runtime…")
        if (!javaForkMismatch && (markerValid || cachedArchive == null))
            findJava(dir)?.let { existing ->
            val home = javaHomeOf(existing)
            val libjvm = findLibjvm(home)
            val libjava = listOf("lib/libjava.so", "lib/aarch64/libjava.so",
                    "lib/arm/libjava.so")
                .map { File(home, it) }.firstOrNull { it.isFile && it.length() > 0 }
            if (libjvm != null && libjava != null && existing.length() > 0) {
                // 0.1.5: tar extraction does not preserve modes, leaving
                // bin/java non-executable ("Permission denied" phone test).
                if (!existing.canExecute()) fixRuntimePermissions(dir)
                // Legacy runtime trusted without a marker (no saved
                // archive to re-extract from): stamp it now so the
                // next start takes the fast marker path. Empty
                // source keeps a later Patatas Java enable a
                // mismatch, as before.
                if (!markerValid) AtomicFiles.writeText(
                    javaMarker, "$javaVersion||||")
                log("[PatatasMC] Using cached " +
                    if (javaMarkerSource == PatatasFork.JAVA_REPO)
                        "Patatas Java $javaVersion ARM64 (bundled, no download)"
                    else "stock Java $javaVersion (no download, not Patatas Java)")
                return existing
            }
            log("[PatatasMC] Java runtime incomplete (missing " +
                "libjvm/libjava), re-extracting from saved archive…")
        }

        // Saved JRE archive from the first download: re-extract it
        // with NO network. The old flow called the GitHub API first,
        // so an offline/API-failed re-entry failed (or looked like a
        // re-download) even though the archive was already on disk.
        if (!javaForkMismatch) (cachedArchive
            ?: cachedJavaArchive(context, dir, javaVersion))?.let { archive ->
            log("[PatatasMC] Using cached Java $javaVersion archive " +
                "${archive.name} (no download), extracting…")
            // Drop the completion marker before overwriting the
            // runtime in place: if this extract is interrupted,
            // the next start must re-extract, not trust a
            // half-written runtime (see markerValid above).
            javaMarker.delete()
            extractTarXz(archive, dir)
            findJava(dir)?.takeIf { runtimeComplete(it) }?.let { java ->
                fixRuntimePermissions(dir)
                // Preserve sha/source only when the old marker
                // described this same archive; a legacy-search
                // archive may be a different file.
                val sameArchive =
                    markerParts.getOrNull(1) == archive.name
                AtomicFiles.writeText(javaMarker,
                    "$javaVersion|${archive.name}|${archive.length()}|" +
                        "${if (sameArchive) markerParts.getOrNull(3) ?: "" else ""}|" +
                        (if (sameArchive) markerParts.getOrNull(4) ?: "" else ""))
                log("[PatatasMC] Java $javaVersion ready from cache")
                return java
            }
            log("[PatatasMC] Cached Java archive did not extract " +
                "cleanly; downloading a fresh copy…")
        }

        // Bundled Patatas Java (verified CI build in APK assets):
        // preferred over any download for its version, so the fork
        // is what actually boots even before the repo publishes a
        // release the app could download. Sha256-pinned; on any
        // failure fall through to Patatas repo, then stock.
        if (isArm64() && javaVersion == PatatasFork.BUNDLED_JAVA_VERSION) {
            try {
                val archive = File(Paths.downloadsDir(context),
                    PatatasFork.BUNDLED_JAVA_NAME)
                if (!sha256Ok(archive, PatatasFork.BUNDLED_JAVA_SHA256) ||
                    archive.length() != PatatasFork.BUNDLED_JAVA_SIZE) {
                    log("[PatatasMC] Installing bundled Patatas Java " +
                        "$javaVersion ARM64 (inside APK, no download)…")
                    copyBundledAsset(context,
                        PatatasFork.BUNDLED_JAVA_ASSET, archive,
                        PatatasFork.BUNDLED_JAVA_SHA256,
                        PatatasFork.BUNDLED_JAVA_SIZE)
                }
                javaMarker.delete()
                extractTarXz(archive, dir)
                val java = findJava(dir)?.takeIf { runtimeComplete(it) }
                    ?: throw IllegalStateException(
                        "bundled Patatas Java extract incomplete")
                fixRuntimePermissions(dir)
                AtomicFiles.writeText(javaMarker,
                    "$javaVersion|${PatatasFork.BUNDLED_JAVA_NAME}|" +
                        "${PatatasFork.BUNDLED_JAVA_SIZE}|" +
                        "${PatatasFork.BUNDLED_JAVA_SHA256}|" +
                        PatatasFork.JAVA_REPO)
                log("[PatatasMC] Patatas Java $javaVersion ARM64 ready " +
                    "(bundled in APK, saved; reused on later starts)")
                return java
            } catch (e: Exception) {
                log("[PatatasMC] Bundled Patatas Java failed " +
                    "(${e.message}); trying download…")
            }
        }

        log("[PatatasMC] Downloading Java $javaVersion for Android " +
            "${archLabel().uppercase()} (one time)…")
        val javaSources = buildList {
            if (PatatasFork.javaEnabled)
                add(PatatasFork.JAVA_REPO to "jre$javaVersion")
            add("AngelAuraMC/angelauramc-openjdk-build" to "download_jre$javaVersion")
        }
        var foundAsset: GitHubApi.Asset? = null
        var assetSource = ""
        var lastError: Exception? = null
        for ((repo, tag) in javaSources) {
            try {
                val found = GitHubApi.releaseAssets(repo, tag)
                    .firstOrNull { asset ->
                        val name = asset.name.lowercase()
                        asset.size > 0 && isJavaAssetForArch(name) &&
                            // Patatas asset must also name this JRE
                            // version and carry a sha256; a stray
                            // jre25 tarball in a jre21 tag must not
                            // boot a 1.21.x server on the wrong Java.
                            (repo != PatatasFork.JAVA_REPO ||
                                (asset.sha256 != null &&
                                    ("jre$javaVersion" in name ||
                                        "java$javaVersion" in name)))
                    }
                if (found != null) { foundAsset = found; assetSource = repo; break }
                lastError = IllegalStateException(
                    "no ${archLabel()} tar.xz in $repo@$tag")
            } catch (e: Exception) {
                lastError = e
                if (repo == PatatasFork.JAVA_REPO) log(
                    "[PatatasMC] Patatas Java unavailable (${e.message}); " +
                    "falling back to stock Android OpenJDK")
            }
        }
        if (foundAsset == null) {
            // Offline / both release APIs down: an intact cached
            // stock runtime (the normal case for Java 21, which
            // has no bundled Patatas build) must still boot. The
            // fork-mismatch bypass above used to strand it and
            // fail every offline start. Marker stays stock, so
            // the next online start retries the Patatas source.
            findJava(dir)?.takeIf { runtimeComplete(it) }?.let { java ->
                if (!java.canExecute()) fixRuntimePermissions(dir)
                log("[PatatasMC] Java $javaVersion download check " +
                    "failed (${lastError?.message}); using cached " +
                    "stock Java $javaVersion (not Patatas Java)")
                return java
            }
            cachedJavaArchive(context, dir, javaVersion)?.let { archive ->
                log("[PatatasMC] Java $javaVersion download check " +
                    "failed (${lastError?.message}); re-extracting " +
                    "cached stock archive ${archive.name}")
                javaMarker.delete()
                extractTarXz(archive, dir)
                findJava(dir)?.takeIf { runtimeComplete(it) }?.let { java ->
                    fixRuntimePermissions(dir)
                    AtomicFiles.writeText(javaMarker,
                        "$javaVersion|${archive.name}|${archive.length()}||")
                    return java
                }
            }
            throw IllegalStateException(
                "No Android ${archLabel().uppercase()} Java $javaVersion " +
                    "build found (${lastError?.message})")
        }
        val asset = foundAsset ?: throw IllegalStateException(
            "No Android ${archLabel().uppercase()} Java $javaVersion build found")
        // Stock fallback identical to the cached runtime: reuse it
        // instead of re-downloading/re-extracting on every start
        // (Java 21 has no bundled Patatas build, so this is the
        // steady state for all 1.21.x versions until a Patatas
        // jre21 release exists). Say "stock" plainly in the log.
        if (assetSource != PatatasFork.JAVA_REPO && markerValid &&
            markerParts.getOrNull(1) == asset.name &&
            (asset.sha256 == null ||
                markerParts.getOrNull(3).equals(asset.sha256, true))) {
            findJava(dir)?.takeIf { runtimeComplete(it) }?.let { java ->
                if (!java.canExecute()) fixRuntimePermissions(dir)
                log("[PatatasMC] Patatas Java $javaVersion not " +
                    "published yet; using cached stock Java " +
                    "$javaVersion (${asset.name}, no download)")
                return java
            }
        }
        log("[PatatasMC] Java source: $assetSource (${asset.name})" +
            if (assetSource == PatatasFork.JAVA_REPO) " (Patatas Java)"
            else " (stock Android OpenJDK, not Patatas Java)")
        val archive = File(Paths.downloadsDir(context), asset.name)
        Net.download(asset.url, archive, sha256 = asset.sha256, expectedSize = asset.size, onProgress = log)

        log("[PatatasMC] Extracting Java…")
        // Same interrupted-extract guard as the cached path: no
        // marker until the extract below completes and stamps it.
        // (Fork mismatch is recomputed from the absent source on
        // the next start, so deleting here cannot strand a stock
        // runtime as "fork" or vice versa.)
        javaMarker.delete()
        extractTarXz(archive, dir)
        val java = findJava(dir)?.takeIf { runtimeComplete(it) }
            ?: throw IllegalStateException(
                "Java extraction finished but the runtime is " +
                    "incomplete (bin/java/libjvm/libjava); " +
                    "no completion marker was written, so the " +
                    "next start retries instead of booting it")
        fixRuntimePermissions(dir)
        AtomicFiles.writeText(javaMarker,
            "$javaVersion|${asset.name}|${asset.size}|${asset.sha256 ?: ""}|$assetSource"
        )
        log("[PatatasMC] Java $javaVersion ready (saved; reused on later starts)")
        return java
    }

    /** bin/java + libjvm + libjava all present and non-empty: the
     *  minimum an extract must produce before the completion
     *  marker may be stamped (see ensureJava). */
    private fun runtimeComplete(java: File): Boolean {
        if (java.length() <= 0) return false
        val home = javaHomeOf(java)
        if (findLibjvm(home) == null) return false
        return listOf("lib/libjava.so", "lib/aarch64/libjava.so",
                "lib/arm/libjava.so")
            .any { File(home, it).let { f -> f.isFile && f.length() > 0 } }
    }

    /** JRE archive already saved in downloads/, validated against
     *  the marker when present (name + size + sha256). */
    private fun cachedJavaArchive(
        context: Context, dir: File, javaVersion: Int
    ): File? {
        val downloads = Paths.downloadsDir(context)
        val marker = File(dir, ".patatasmc-java")
        if (marker.isFile) {
            val parts = marker.readText().trim().split('|')
            if (parts.size >= 4 && parts[0] == javaVersion.toString()) {
                val f = File(downloads, parts[1])
                val size = parts[2].toLongOrNull() ?: -1
                if (f.isFile && f.length() > 0 &&
                    (size <= 0 || f.length() == size) &&
                    (parts[3].isBlank() ||
                        Net.hash(f, "SHA-256").equals(parts[3], true)))
                    return f
            }
        }
        // Legacy/no marker: any saved arm64 JRE archive for this
        // version. Extraction is verified by findJava afterwards.
        return downloads.listFiles()
            ?.filter {
                it.isFile && it.length() > 0 &&
                    isJavaAssetForArch(it.name) &&
                    (it.name.contains("jre$javaVersion") ||
                        it.name.contains("java$javaVersion") ||
                        it.name.contains("-$javaVersion"))
            }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun findJava(dir: File): File? {
        if (!dir.exists()) return null
        // Fast paths first; walking the whole JRE on every start is slow.
        for (rel in listOf("bin/java", "jre/bin/java")) {
            val f = File(dir, rel)
            if (f.isFile && f.length() > 0) return f
        }
        dir.listFiles()?.filter { it.isDirectory }?.forEach { child ->
            val f = File(child, "bin/java")
            if (f.isFile && f.length() > 0) return f
        }
        return dir.walkRuntime().firstOrNull {
            it.isFile && it.name == "java" && it.parentFile?.name == "bin"
        }
    }

    /** A jar is only a valid cache if it opens as a zip with a manifest. */
    fun isValidJar(file: File): Boolean {
        if (!file.isFile || file.length() <= 0) return false
        return try {
            java.util.jar.JarFile(file).use { it.manifest != null }
        } catch (_: Exception) { false }
    }

    /** True if file matches sha256 (blank sha = cannot verify, accept). */
    fun sha256Ok(file: File, sha256: String?): Boolean {
        if (sha256.isNullOrBlank()) return true
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            md.digest().joinToString("") { "%02x".format(it) }
                .equals(sha256.trim(), ignoreCase = true)
        } catch (_: Exception) { false }
    }

    /** Copy a bundled APK asset to [dest] via a .part file, then
     *  verify pinned size+sha256 before the rename into place. */
    private fun copyBundledAsset(
        context: Context, asset: String, dest: File,
        sha256: String, size: Long
    ) {
        dest.parentFile?.mkdirs()
        // Precheck: bundled Java+Leaf are ~120MB together; copying
        // until ENOSPC left a huge .part and a cryptic failure.
        val free = dest.parentFile?.usableSpace ?: 0L
        if (free in 1 until size + 8L * 1024 * 1024)
            throw IllegalStateException(
                "not enough storage for bundled $asset: need about " +
                    "${(size + 8L * 1024 * 1024) / (1024 * 1024)} MB free, " +
                    "phone has ${free / (1024 * 1024)} MB free")
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            context.assets.open(asset).use { input ->
                part.outputStream().buffered().use { input.copyTo(it) }
            }
        } catch (e: Exception) {
            part.delete() // never strand a partial bundled copy
            throw e
        }
        if (part.length() != size || !sha256Ok(part, sha256)) {
            part.delete()
            throw IllegalStateException(
                "bundled $asset failed size/sha256 verification")
        }
        if (dest.exists() && !dest.delete()) {
            part.delete()
            throw IllegalStateException("cannot replace ${dest.name}")
        }
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true); part.delete()
        }
    }

    /** Patatas javaagent (Ferrite FastMap on stock Leaf, e.g. 26.3):
     *  bundled asset -> server dir, sha256-pinned. Null if asset
     *  absent (CI without agent) = stock Leaf, no crash. */
    fun ensurePatatasAgent(context: Context, log: (String) -> Unit): File? {
        val dest = File(Paths.serverDir(context), "patatas-agent.jar")
        val sha = "e4f477bf44ab9033444240a949ed1a28449d560d16f055ad50662ffaf902cbc5"
        if (dest.isFile && dest.length() == 152098L && sha256Ok(dest, sha)) return dest
        return try {
            try {
                copyBundledAsset(context, "patatas/patatas-agent.jar", dest, sha, 152098L)
            } catch (missing: Exception) {
                // CI APK: binary assets are gitignored, so the agent
                // ships base64 as a text asset (sha256-pinned below).
                val b64 = context.assets.open("patatas-agent.jar.b64")
                    .bufferedReader().use { it.readText() }
                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                val part = File(dest.parentFile, dest.name + ".part")
                part.writeBytes(bytes)
                if (part.length() != 152098L || !sha256Ok(part, sha)) {
                    part.delete()
                    throw IllegalStateException("patatas-agent.jar.b64 failed size/sha256 verification")
                }
                if (dest.exists() && !dest.delete()) {
                    part.delete()
                    throw IllegalStateException("cannot replace ${dest.name}")
                }
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true); part.delete()
                }
            }
            log("[PatatasMC] Patatas agent ready (Ferrite FastMap, stock Leaf)")
            dest
        } catch (e: Exception) {
            log("[PatatasMC] Patatas agent unavailable (${e.message}); stock Leaf without Ferrite agent")
            null
        }
    }

    fun javaHomeOf(javaExe: File): File = javaExe.parentFile!!.parentFile!!

    /** walkTopDown that never descends into a symlinked folder:
     *  the plain walk follows folder links, so a cyclic link pair
     *  in an extracted runtime recurses until PATH_MAX and a
     *  legacy outside link would be chmodded/searched as if it
     *  were part of the runtime. */
    private fun File.walkRuntime(): Sequence<File> =
        walkTopDown().onEnter {
            it == this || !java.nio.file.Files.isSymbolicLink(it.toPath())
        }

    fun fixRuntimePermissions(dir: File) {
        dir.walkRuntime().forEach { f ->
            if (f.isFile) {
                f.setReadable(true, false)
                if (f.parentFile?.name == "bin" || f.name.endsWith(".so")) {
                    f.setExecutable(true, false)
                }
            }
        }
    }

    /** lib/server/libjvm.so (non-empty), for the direct JNI launcher. */
    fun findLibjvm(javaHome: File): File? =
        listOf("lib/server/libjvm.so", "lib/aarch64/server/libjvm.so")
            .map { File(javaHome, it) }.firstOrNull { it.isFile && it.length() > 0 }
            ?: javaHome.walkRuntime().firstOrNull {
                it.isFile && it.name == "libjvm.so" && it.length() > 0
            }

    /** Main-Class from a jar manifest, for the JNI launcher. */
    fun jarMainClass(jar: File): String? = try {
        java.util.jar.JarFile(jar).use {
            it.manifest?.mainAttributes?.getValue("Main-Class")
        }
    } catch (_: Exception) { null }

    /** libjli.so of a downloaded JRE, for the jniLibs JVM launcher. */
    fun findLibjli(javaHome: File): File? =
        listOf("lib/libjli.so", "lib/jli/libjli.so", "lib/aarch64/jli/libjli.so")
            .map { File(javaHome, it) }.firstOrNull { it.exists() }
            ?: javaHome.walkRuntime().firstOrNull { it.isFile && it.name == "libjli.so" }

    // Per-version Leaf cache index: mcVersion|fileName|size|sha256
    // per line, jars in downloads/leaf/. Switching version A -> B
    // archives A's jar there (rename, no copy) instead of letting
    // B's download overwrite the only copy, so switching back to A
    // reuses the saved jar with no network and no re-download.
    private fun leafCacheDir(context: Context): File =
        File(Paths.downloadsDir(context), "leaf").apply { mkdirs() }

    private fun leafCacheIndex(context: Context):
        MutableMap<String, List<String>> {
        val index = File(leafCacheDir(context), "index.txt")
        val out = mutableMapOf<String, List<String>>()
        if (index.isFile) index.readLines().forEach { line ->
            val parts = line.trim().split('|')
            if (parts.size >= 4) out[parts[0]] = parts
        }
        return out
    }

    private fun saveLeafCacheIndex(
        context: Context, index: Map<String, List<String>>
    ) {
        try {
            AtomicFiles.writeText(File(leafCacheDir(context), "index.txt"), 
                index.values.joinToString("\n") { it.joinToString("|") } +
                    if (index.isEmpty()) "" else "\n")
        } catch (_: Exception) {}
    }

    /** True only when the jar ensureLeaf just returned for
     *  [mcVersion] really is Patatas Leaf (marker source = fork
     *  repo). Version alone does not prove it: bundled 26.1.2 can
     *  fail and fall back to a stock download / cached stock jar,
     *  and a future Patatas release for another version must not
     *  get the Ferrite javaagent on top of its built-in Ferrite. */
    fun isPatatasLeafJar(context: Context, mcVersion: String): Boolean =
        try {
            val parts = File(Paths.serverDir(context), ".leaf-build")
                .readText().trim().split('|')
            parts.getOrNull(0) == mcVersion &&
                parts.getOrNull(4) == PatatasFork.LEAF_REPO
        } catch (_: Exception) { false }

    /** Returns the Leaf server jar for a Minecraft version. */
    fun ensureLeaf(context: Context, mcVersion: String, log: (String) -> Unit): File {
        val jar = File(Paths.serverDir(context), "server.jar")
        val marker = File(Paths.serverDir(context), ".leaf-build")
        // Cache-first across APK updates: a valid jar already downloaded
        // for this Minecraft version is reused with NO network check and
        // NO re-download. Marker: mcVersion|fileName|size|sha256 (older
        // installs: fileName or fileName|size|sha256 -- those still get
        // one API check below, then the marker is upgraded).
        val markerParts = if (marker.exists())
            marker.readText().trim().split('|') else emptyList()
        val leafForkMismatch = PatatasFork.leafEnabled &&
            markerParts.getOrNull(4) != PatatasFork.LEAF_REPO
        if (!leafForkMismatch && markerParts.size >= 4 &&
            markerParts[0] == mcVersion && isValidJar(jar)) {
            val size = markerParts[2].toLongOrNull() ?: -1
            if ((size <= 0 || jar.length() == size) &&
                sha256Ok(jar, markerParts.getOrNull(3))) {
                log("[PatatasMC] Using cached Patatas Leaf " +
                    "${markerParts[1]} for Minecraft $mcVersion " +
                    "(no download)")
                return jar
            }
            log("[PatatasMC] Cached server.jar incomplete " +
                "(${jar.length() / (1024 * 1024)}/${size / (1024 * 1024)} MB), re-downloading…")
        }
        // Saved jar for this version from an earlier switch. The
        // fork check must use THIS entry's source, not the current
        // marker's: the old global check returned a cached stock
        // jar forever when switching away from bundled 26.1.2
        // (marker = fork), and ignored a cached fork jar when the
        // current marker was stock. A stock entry is kept as an
        // offline/restore fallback below, but online it first gets
        // a chance to upgrade to a published Patatas jar.
        val index = leafCacheIndex(context)
        val indexParts = index[mcVersion]
        val indexCached = indexParts?.let {
            File(leafCacheDir(context), "$mcVersion-${it[1]}")
        }
        val indexValid = indexParts != null && indexCached != null &&
            isValidJar(indexCached) &&
            ((indexParts[2].toLongOrNull() ?: -1) <= 0 ||
                indexCached.length() ==
                    (indexParts[2].toLongOrNull() ?: -1)) &&
            sha256Ok(indexCached, indexParts.getOrNull(3))
        if (indexValid && indexParts != null && indexCached != null &&
            (!PatatasFork.leafEnabled ||
                indexParts.getOrNull(4) == PatatasFork.LEAF_REPO)) {
            AtomicFiles.writeText(marker, indexParts.joinToString("|"))
            log("[PatatasMC] Using cached Patatas Leaf " +
                "${indexParts[1]} for Minecraft $mcVersion " +
                "(no download)")
            return indexCached
        }
        // Bundled Patatas Leaf (verified CI paperclip jar in APK
        // assets): preferred over any download for its Minecraft
        // version, sha256-pinned, marker source = Patatas repo so
        // a cached stock jar is replaced, never silently kept.
        if (mcVersion == PatatasFork.BUNDLED_LEAF_MC) {
            try {
                // Archive the outgoing version's jar first (same
                // no-re-download promise as the download path).
                if (markerParts.size >= 4 &&
                    markerParts[0] != mcVersion && isValidJar(jar)) {
                    val archived = File(leafCacheDir(context),
                        "${markerParts[0]}-${markerParts[1]}")
                    if (!archived.isFile && jar.renameTo(archived)) {
                        index[markerParts[0]] = markerParts
                        saveLeafCacheIndex(context, index)
                    }
                }
                log("[PatatasMC] Installing bundled Patatas Leaf " +
                    "$mcVersion (no download)…")
                val tmp = File(Paths.serverDir(context),
                    "server.jar.patatas-part")
                copyBundledAsset(context,
                    PatatasFork.BUNDLED_LEAF_ASSET, tmp,
                    PatatasFork.BUNDLED_LEAF_SHA256,
                    PatatasFork.BUNDLED_LEAF_SIZE)
                if (!isValidJar(tmp)) {
                    tmp.delete()
                    throw IllegalStateException(
                        "bundled Patatas Leaf jar invalid")
                }
                if (jar.exists() && !jar.delete())
                    throw IllegalStateException(
                        "cannot replace cached server.jar")
                if (!tmp.renameTo(jar)) {
                    tmp.copyTo(jar, overwrite = true); tmp.delete()
                }
                AtomicFiles.writeText(marker,
                    "$mcVersion|${PatatasFork.BUNDLED_LEAF_NAME}|" +
                        "${PatatasFork.BUNDLED_LEAF_SIZE}|" +
                        "${PatatasFork.BUNDLED_LEAF_SHA256}|" +
                        PatatasFork.LEAF_REPO)
                log("[PatatasMC] Patatas Leaf $mcVersion ready (bundled)")
                return jar
            } catch (e: Exception) {
                log("[PatatasMC] Bundled Patatas Leaf failed " +
                    "(${e.message}); trying download…")
            }
        }
        val build = try {
            LeafApi.latestBuild(mcVersion)
        } catch (e: Exception) {
            // Offline: only reuse server.jar if it really is this
            // version AND byte-identical to the marker (size+sha256,
            // same gate as the live-cache branch above). A same-size
            // corrupt jar that still opens as a zip must not boot
            // just because the API is unreachable.
            val markerSize = markerParts.getOrNull(2)?.toLongOrNull() ?: -1
            // No fork-mismatch gate here: for the 8 non-bundled
            // versions the cached jar is normally stock (no
            // Patatas release published yet), and gating on fork
            // source made every offline restart fail despite an
            // intact sha256-verified jar on the phone.
            if (markerParts.size >= 4 &&
                markerParts[0] == mcVersion && isValidJar(jar) &&
                (markerSize <= 0 || jar.length() == markerSize) &&
                sha256Ok(jar, markerParts.getOrNull(3))) {
                log("[PatatasMC] Leaf version check failed " +
                    "(${e.message}); using cached ${markerParts[1]}" +
                    if (leafForkMismatch)
                        " (stock Leaf, not Patatas Leaf)" else "")
                return jar
            }
            if (indexValid && indexParts != null &&
                indexCached != null) {
                AtomicFiles.writeText(marker,
                    indexParts.joinToString("|"))
                log("[PatatasMC] Leaf version check failed " +
                    "(${e.message}); using cached ${indexParts[1]}" +
                    " (stock Leaf, not Patatas Leaf)")
                return indexCached
            }
            throw IllegalStateException(
                "Leaf $mcVersion is not saved intact on this phone yet " +
                    "and the version check failed (${e.message}). " +
                    "Connect once to download it; after that it is " +
                    "reused with no download.")
        }
        // Name the source plainly: until leaf-<mc> releases are
        // published, 8 of the 9 versions run stock Leaf, and the
        // log must not let that look like Patatas Leaf.
        val buildLabel = if (build.source == PatatasFork.LEAF_REPO)
            "Patatas Leaf" else "stock Leaf (Patatas Leaf " +
            "$mcVersion not published yet)"
        log("[PatatasMC] Leaf $mcVersion source: $buildLabel " +
            "(${build.fileName})")
        val cachedName = if (markerParts.size >= 4) markerParts[1]
            else markerParts.firstOrNull() ?: ""
        if (jar.isFile && cachedName == build.fileName &&
            (build.size <= 0 || jar.length() == build.size) && isValidJar(jar) &&
            sha256Ok(jar, build.sha256)
        ) {
            AtomicFiles.writeText(marker, "$mcVersion|${build.fileName}|${build.size}|${build.sha256}|${build.source}")
            log("[PatatasMC] Using cached $buildLabel " +
                "${build.fileName} (no download)")
            return jar
        }
        if (jar.isFile && cachedName == build.fileName && build.size > 0) {
            log("[PatatasMC] Cached server.jar is incomplete " +
                "(${jar.length() / (1024 * 1024)}/${build.size / (1024 * 1024)} MB), re-downloading…")
        }
        // Archive the outgoing version's jar before the new download
        // replaces server.jar, so switching back never re-downloads.
        if (markerParts.size >= 4 && markerParts[0] != mcVersion &&
            isValidJar(jar)) {
            val oldMc = markerParts[0]
            val archived = File(leafCacheDir(context),
                "$oldMc-${markerParts[1]}")
            val oldSize = markerParts[2].toLongOrNull() ?: -1
            if (archived.isFile && archived.length() == jar.length()) {
                jar.delete()
            } else if (jar.renameTo(archived)) {
                index[oldMc] = markerParts
                saveLeafCacheIndex(context, index)
                log("[PatatasMC] Saved Leaf ${markerParts[1]} " +
                    "(Minecraft $oldMc) in cache for later reuse")
            } else if (oldSize <= 0 || jar.length() == oldSize) {
                try {
                    jar.copyTo(archived, overwrite = true)
                    index[oldMc] = markerParts
                    saveLeafCacheIndex(context, index)
                } catch (_: Exception) {}
            }
        }
        // The exact build is already saved from an earlier switch
        // (typical stock jar): restore it instead of downloading
        // ~80 MB again just because the online fork check ran.
        if (indexValid && indexParts != null && indexCached != null &&
            indexParts[1] == build.fileName &&
            indexParts.getOrNull(3).equals(build.sha256, true) &&
            (build.size <= 0 || indexCached.length() == build.size)) {
            if (jar.exists() && !jar.delete())
                throw IllegalStateException(
                    "cannot replace cached server.jar")
            if (!indexCached.renameTo(jar)) {
                indexCached.copyTo(jar, overwrite = true)
                indexCached.delete()
            }
            index.remove(mcVersion)
            saveLeafCacheIndex(context, index)
            AtomicFiles.writeText(marker, "$mcVersion|${build.fileName}|${build.size}|${build.sha256}|${build.source}")
            log("[PatatasMC] Restored cached $buildLabel " +
                "${build.fileName} for Minecraft $mcVersion " +
                "(no download)")
            return jar
        }
        log("[PatatasMC] Downloading $buildLabel $mcVersion " +
            "(${build.fileName})…")
        val downloaded = Net.download(
            build.url, jar, sha256 = build.sha256,
            expectedSize = build.size, onProgress = log
        )
        if (!downloaded)
            log("[PatatasMC] Using cached Leaf ${build.fileName} (no download)")
        AtomicFiles.writeText(marker, "$mcVersion|${build.fileName}|${build.size}|${build.sha256}|${build.source}")
        return jar
    }

    /** Geyser + Floodgate so Bedrock (phone/console) players can join the Java server. */
    fun ensureBedrock(context: Context, log: (String) -> Unit) {
        val plugins = Paths.pluginsDir(context)
        // Each jar on its own: the old all-or-nothing check called
        // download for both when one was missing, and Net.download
        // then refused to replace a corrupt non-empty jar at all.
        // Triple: label, project id (metadata), file name. The
        // download URL is derived from the project id below.
        val pieces = listOf(
            Triple("Geyser", "geyser", "Geyser-Spigot.jar"),
            Triple("Floodgate", "floodgate", "floodgate-spigot.jar")
        )
        for ((label, project, fileName) in pieces) {
            val url = "https://download.geysermc.org/v2/projects/" +
                "$project/versions/latest/builds/latest/downloads/spigot"
            val dest = File(plugins, fileName)
            // Re-enable after toggle-off: restore the parked jar
            // instead of re-downloading (cache promise). Also when
            // dest exists but is corrupt (crash mid-restore copy):
            // rename-over replaces it without truncating first.
            val parked = File(plugins, "$fileName.disabled")
            if (!isValidJar(dest) && isValidJar(parked)) {
                // Keep the parked jar's age: bumping mtime to now
                // would skip the weekly refresh for 7 more days, so
                // a Geyser/Floodgate parked before a new Bedrock
                // protocol (e.g. 26.4.1) stayed stale and new
                // clients were locked out. Same rule as .bak below.
                val parkedMtime = parked.lastModified()
                if (!parked.renameTo(dest)) {
                    parked.copyTo(dest, overwrite = true); parked.delete()
                }
                if (parkedMtime > 0) dest.setLastModified(parkedMtime)
                log("[PatatasMC] Restored cached $label (Bedrock back on)")
            }
            // Crash mid weekly-refresh swap left dest corrupt/missing
            // but the .bak rollback intact: restore it (rename-over)
            // instead of forcing a re-download. Its old mtime is
            // kept, so the weekly refresh still retries when online.
            val bak = File(plugins, "$fileName.bak")
            if (!isValidJar(dest) && isValidJar(bak)) {
                if (bak.renameTo(dest))
                    log("[PatatasMC] Restored $label from backup " +
                        "(live jar was corrupt/missing)")
            }
            // Every-start update check (0.3.12): the weekly mtime
            // rule left Geyser/Floodgate up to 7 days stale, so a
            // Bedrock protocol bump (e.g. 26.4.1, which the phone
            // test saw Geyser ask for) locked new Bedrock clients
            // out for days -- same bridge problem ViaVersion had.
            // The v2 metadata is small JSON carrying the spigot
            // jar's sha256 (verified live 2027-01-01: Geyser
            // 2.13.0 build 1360, Floodgate 2.2.5 build 143), so
            // compare hashes and download ONLY when the jar
            // actually changed; unchanged = no re-download.
            // Metadata failure (offline) falls back to the old
            // weekly rule and never blocks boot on a valid jar.
            var latestSha: String? = null
            var latestLabel = ""
            try {
                val meta = Net.getJson(
                    "https://download.geysermc.org/v2/projects/" +
                        "$project/versions/latest/builds/latest")
                val sha = meta.optJSONObject("downloads")
                    ?.optJSONObject("spigot")?.optString("sha256")
                    ?.trim()?.lowercase()
                if (sha != null &&
                    sha.matches(Regex("[0-9a-f]{64}"))) {
                    latestSha = sha
                    val ver = meta.optString("version")
                    val build = meta.optInt("build", -1)
                    if (ver.isNotBlank() && build > 0)
                        latestLabel = " $ver build $build"
                }
            } catch (_: Exception) { /* offline: weekly fallback */ }
            val ageMs = System.currentTimeMillis() - dest.lastModified()
            val upToDate = latestSha != null && isValidJar(dest) &&
                Net.hash(dest, "SHA-256").equals(latestSha, true)
            if (upToDate) {
                log("[PatatasMC] Using cached $label$latestLabel " +
                    "(up to date, no download)")
            } else if (isValidJar(dest) && latestSha == null &&
                ageMs in 0 until 7L * 24 * 3600 * 1000) {
                // Offline/metadata failed and jar is fresh enough.
                // Negative age (future mtime, clock corrected back)
                // is NOT fresh: it would skip refresh until real
                // time passed mtime+7d, so it falls through to a
                // refresh attempt; stale jar kept if that fails.
                log("[PatatasMC] Using cached $label (no download)")
            } else if (isValidJar(dest)) {
                // New build available (or weekly refresh offline);
                // stale jar kept if download fails.
                try {
                    val tmp = File(plugins, "$fileName.new")
                    Net.download(url, tmp, sha256 = latestSha,
                        onProgress = log)
                    if (isValidJar(tmp)) {
                        // Keep previous build for rollback if latest
                        // drops this Leaf/MC protocol (audit risk 5).
                        // Via .bak.tmp + rename so a crash mid-copy
                        // cannot truncate the only rollback copy.
                        try {
                            val bakTmp = File(plugins, "$fileName.bak.tmp")
                            dest.copyTo(bakTmp, overwrite = true)
                            if (!bakTmp.renameTo(
                                    File(plugins, "$fileName.bak")))
                                bakTmp.delete()
                        } catch (_: Exception) {}
                        // Rename-over (same folder): the live jar is
                        // never truncated in place. Copy only as a
                        // last resort; .bak restore above then covers
                        // a crash during that copy.
                        if (!tmp.renameTo(dest)) {
                            tmp.copyTo(dest, overwrite = true); tmp.delete()
                        }
                        dest.setLastModified(System.currentTimeMillis())
                        log("[PatatasMC] Updated $label$latestLabel")
                    } else { tmp.delete(); log("[PatatasMC] Using cached $label (update invalid)") }
                } catch (e: Exception) {
                    log("[PatatasMC] Using cached $label (update check failed: ${e.message})")
                }
            } else {
                log("[PatatasMC] Downloading $label$latestLabel " +
                    "(Bedrock support)…")
                Net.download(url, dest, sha256 = latestSha,
                    onProgress = log)
            }
        }
        // Pre-seed the two settings kids always forget. Geyser keeps unknown keys
        // and fills in the rest of its config on first start.
        val geyserDir = File(plugins, "Geyser-Spigot").apply { mkdirs() }
        ensureGeyserConfig(File(geyserDir, "config.yml"), log)
    }

    /** Seed a missing Geyser config; repair a valid-but-wrong one
     *  (audit Bug B): seed was write-only-if-absent, so an existing
     *  config with auth-type online (old `remote:` section or new
     *  `java:`) stayed wrong forever and Bedrock players were asked
     *  for a paid Java account. Patch only the auth-type line under
     *  remote:/java: and the port line under bedrock:, in place;
     *  never append a duplicate section. Failure only logs -- the
     *  caller already keeps Java booting without Bedrock. */
    private fun ensureGeyserConfig(config: File, log: (String) -> Unit) {
        try {
            if (!config.exists()) {
                AtomicFiles.writeText(config, YamlGuard.GEYSER_SEED)
                return
            }
            val lines = config.readLines().toMutableList()
            var section = ""
            var sawAuthType = false
            var changed = false
            for (i in lines.indices) {
                val line = lines[i]
                val top = Regex("^([A-Za-z0-9_-]+):\\s*(#.*)?$")
                    .find(line)?.groupValues?.get(1)
                if (top != null) { section = top; continue }
                if (section == "remote" || section == "java") {
                    val m = Regex("^(\\s*auth-type:\\s*)([^#\\s]+)(.*)$")
                        .find(line)
                    if (m != null) {
                        sawAuthType = true
                        if (m.groupValues[2] != "floodgate") {
                            lines[i] = m.groupValues[1] + "floodgate" +
                                m.groupValues[3]
                            changed = true
                        }
                    }
                }
                if (section == "bedrock") {
                    val m = Regex("^(\\s*port:\\s*)(\\d+)(.*)$").find(line)
                    if (m != null && m.groupValues[2] != "19132") {
                        lines[i] = m.groupValues[1] + "19132" +
                            m.groupValues[3]
                        changed = true
                    }
                }
            }
            if (changed) {
                AtomicFiles.writeText(config,
                    lines.joinToString("\n") + "\n")
                log("[PatatasMC] Geyser config repaired " +
                    "(auth-type floodgate, Bedrock port 19132).")
            } else if (!sawAuthType) {
                log("[PatatasMC] Warning: Geyser config has no " +
                    "auth-type; if Bedrock asks for a Java account, " +
                    "delete plugins/Geyser-Spigot/config.yml and " +
                    "restart.")
            }
        } catch (e: Exception) {
            log("[PatatasMC] Geyser config check failed " +
                "(${e.message}); Bedrock may not accept players.")
        }
    }

    /** Bedrock toggle OFF on Leaf: park Geyser/Floodgate jars as
     *  .disabled so 19132 really closes. Config folders + Floodgate
     *  key.pem stay, so turning it back on is instant/offline. */
    fun disableBedrock(context: Context, log: (String) -> Unit) {
        val plugins = Paths.pluginsDir(context)
        var parkedAny = false
        var failedAny = false
        for (fileName in listOf("Geyser-Spigot.jar", "floodgate-spigot.jar")) {
            val dest = File(plugins, fileName)
            if (!dest.exists()) continue
            val parked = File(plugins, "$fileName.disabled")
            // Corrupt live jar + valid parked copy: drop the corrupt
            // one and keep the parked copy, instead of deleting the
            // only good jar and parking the corrupt one (next ON
            // would then force a re-download / fail offline).
            if (!isValidJar(dest) && isValidJar(parked)) {
                // Only claim parked if the corrupt live jar is
                // really gone; a failed delete would leave it in
                // plugins/ and 19132 would not actually close.
                if (dest.delete() || !dest.exists()) parkedAny = true
                else { failedAny = true
                    log("[PatatasMC] Warning: could not remove " +
                    "corrupt $fileName; Bedrock may still load.") }
                continue
            }
            // Rename-over (same folder) replaces any older parked
            // jar atomically; no delete-first window.
            if (dest.renameTo(parked)) { parkedAny = true; continue }
            // Copy fallback via .disabled.tmp + rename-over: a
            // direct copyTo(parked, overwrite) truncates the valid
            // parked jar in place, so a crash/full disk mid-copy
            // destroys the only good copy, and its exception would
            // abort the whole server start over a Bedrock toggle.
            try {
                val tmp = File(plugins, "$fileName.disabled.tmp")
                dest.copyTo(tmp, overwrite = true)
                if (tmp.renameTo(parked) && (dest.delete() || !dest.exists()))
                    parkedAny = true
                else {
                    tmp.delete(); failedAny = true
                    log("[PatatasMC] Warning: could not park " +
                        "$fileName; Bedrock may still load.")
                }
            } catch (e: Exception) {
                File(plugins, "$fileName.disabled.tmp").delete()
                failedAny = true
                log("[PatatasMC] Warning: could not park " +
                    "$fileName (${e.message}); Bedrock may still load.")
            }
        }
        // Only claim 19132 closed when nothing failed to park: with
        // one jar parked and the other still live, Geyser can still
        // load and bind 19132 despite the toggle being OFF.
        if (parkedAny && !failedAny)
            log("[PatatasMC] Bedrock off: Geyser/Floodgate parked, " +
                "port 19132 closed. Turn Bedrock on to restore from cache.")
        else if (failedAny)
            log("[PatatasMC] Warning: Bedrock off incomplete; " +
                "port 19132 may still be open (see warnings above).")
    }

    /** Fabric Geyser config seed: without it Geyser defaults to
     *  auth-type online (paid Java account for every Bedrock player). */
    fun seedFabricBedrock(context: Context, log: (String) -> Unit) {
        val dir = File(Paths.serverDir(context), "config/Geyser-Fabric")
            .apply { mkdirs() }
        val config = File(dir, "config.yml")
        val wasMissing = !config.exists()
        ensureGeyserConfig(config, log)
        if (wasMissing && config.exists())
            log("[PatatasMC] Geyser Fabric config seeded " +
                "(Bedrock 19132, auth-type floodgate).")
    }

    // ---- per-version plugin/mod cache -------------------------------
    // downloads/<kind>-cache/index.txt, one line per saved build:
    // slug|mcVersion|loader|fileName|sha512 (loader "-" for plugins).
    // Deselecting a plugin/mod or switching Minecraft version only
    // removes the live jar; the saved copy stays, so re-selecting or
    // switching back copies from cache with no API and no download.
    private fun cacheDir(context: Context, kind: String): File =
        File(Paths.downloadsDir(context), "$kind-cache").apply { mkdirs() }

    private fun cacheIndex(
        context: Context, kind: String
    ): MutableMap<String, List<String>> {
        val out = mutableMapOf<String, List<String>>()
        val index = File(cacheDir(context, kind), "index.txt")
        if (index.isFile) index.readLines().forEach { line ->
            val parts = line.trim().split('|')
            if (parts.size >= 5)
                out["${parts[0]}|${parts[1]}|${parts[2]}"] = parts
        }
        return out
    }

    private fun saveCacheIndex(
        context: Context, kind: String, index: Map<String, List<String>>
    ) {
        try {
            AtomicFiles.writeText(File(cacheDir(context, kind), "index.txt"), 
                index.values.joinToString("\n") { it.joinToString("|") } +
                    if (index.isEmpty()) "" else "\n")
        } catch (_: Exception) {}
    }

    private fun cacheFile(
        context: Context, kind: String, parts: List<String>
    ): File = File(cacheDir(context, kind),
        "${parts[0]}-${parts[1]}-${parts[2]}-${parts[3]}")

    /** .mrpack is a plain zip (no jar manifest): readable zip + sha. */
    private fun validCachedPack(file: File, sha512: String?): Boolean =
        file.isFile && file.length() > 0 &&
            (sha512.isNullOrBlank() ||
                Net.hash(file, "SHA-512").equals(sha512, true)) &&
            try {
                java.util.zip.ZipFile(file).use {
                    it.getEntry("modrinth.index.json") != null
                }
            } catch (_: Exception) { false }

    private fun validCachedJar(file: File, sha512: String?): Boolean =
        isValidJar(file) && (sha512.isNullOrBlank() ||
            Net.hash(file, "SHA-512").equals(sha512, true))

    /** Copy a saved jar into place atomically (temp + rename-over;
     *  the live jar is never truncated by an in-place copy). */
    private fun installFromCache(cached: File, dest: File) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        cached.copyTo(tmp, overwrite = true)
        if (!tmp.renameTo(dest)) {
            // Same-folder rename-over should not fail on Android;
            // if the FS refuses, remove dest and retry the rename
            // before any truncating copy. The cached source stays
            // intact either way, so a crash here self-heals on the
            // next installFromCache.
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true); tmp.delete()
            }
        }
    }

    /** Save a verified cache copy + index entry. Returns true
     *  only when the cached bytes are proven valid afterwards:
     *  a swallowed copy failure (e.g. ENOSPC) used to still
     *  write the index, and parkLiveJar then deleted the only
     *  good live jar, leaving an index pointing at a missing
     *  or truncated cache file. */
    private fun rememberInCache(
        context: Context, kind: String,
        index: MutableMap<String, List<String>>,
        slug: String, mcVersion: String, loader: String,
        fileName: String, sha512: String?, liveJar: File
    ): Boolean {
        return try {
            val parts = listOf(slug, mcVersion, loader, fileName,
                sha512 ?: "")
            val dest = cacheFile(context, kind, parts)
            if (!validCachedJar(dest, sha512) && liveJar.isFile)
                installFromCache(liveJar, dest)
            if (!validCachedJar(dest, sha512)) return false
            index["$slug|$mcVersion|$loader"] = parts
            saveCacheIndex(context, kind, index)
            true
        } catch (_: Exception) { false }
    }

    /**
     * Park a managed live jar that has no build for the version
     * being started: save its cache copy first (under its OWN
     * version/loader, so switching back restores it with no
     * download), then remove the live jar and its managed entry.
     * Without this the old jar stayed in plugins//mods/ and the
     * server loaded it anyway while the log said "skipped" —
     * e.g. LuckPerms/CoreProtect/GriefPrevention/SkinsRestorer
     * have no Modrinth build tagged 26.4.1 (verified live
     * 2027-01-01), so switching 26.3 -> 26.4.1 kept loading
     * their 26.3 jars. Legacy entries without a recorded
     * version are cached under "unknown" so the bytes survive
     * without poisoning a real version's cache slot.
     * Returns true when a live jar was parked.
     */
    private fun parkLiveJar(
        context: Context, kind: String,
        index: MutableMap<String, List<String>>,
        slug: String, dir: File,
        managed: MutableMap<String, String>,
        parts: List<String>?,
        log: (String) -> Unit
    ): Boolean {
        if (parts.isNullOrEmpty() || parts[0].isBlank()) return false
        val live = File(dir, parts[0])
        if (!live.isFile) {
            managed.remove(slug)
            return false
        }
        val oldMc = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
            ?: "unknown"
        val oldLoader = if (kind == "mod")
            parts.getOrNull(3)?.takeIf { it.isNotBlank() }
                ?: "unknown"
        else "-"
        val saved = rememberInCache(context, kind, index, slug,
            oldMc, oldLoader, parts[0],
            parts.getOrNull(1)?.takeIf { it.isNotBlank() }, live)
        if (saved) {
            live.delete()
        } else {
            // Cache copy could not be proven (disk full / IO):
            // never delete the only good bytes, but also never
            // leave an incompatible .jar where the server loads
            // it. Rename aside (not auto-restored; log names it
            // so it can be renamed back by hand).
            val parked = File(dir, parts[0] + ".parked")
            if (parked.exists()) parked.delete()
            if (!live.renameTo(parked)) return false
            log("[PatatasMC] $slug: cache save failed, kept " +
                "bytes as ${parked.name} (rename back to " +
                "${parts[0]} to restore manually)")
        }
        managed.remove(slug)
        return true
    }

    fun installPlugins(
        context: Context,
        slugs: Set<String>,
        mcVersion: String,
        log: (String) -> Unit,
        cleanupDeselected: Boolean = true
    ) {
        // Track jars we installed (slug=file) so an updated plugin or a
        // deselected one never leaves a duplicate/old jar behind, which
        // Paper rejects or loads twice.
        val pluginsDir = Paths.pluginsDir(context)
        val managedFile = File(pluginsDir, ".patatasmc-managed")
        val managed = if (managedFile.exists()) managedFile.readLines()
            .mapNotNull { val i = it.indexOf('='); if (i > 0) it.take(i) to it.drop(i + 1) else null }
            .toMap().toMutableMap() else mutableMapOf()
        val index = cacheIndex(context, "plugin")
        for ((slug, fileName) in managed.toMap()) {
            if (cleanupDeselected && slug !in slugs) {
                // Live jar goes, saved cache copy stays for re-select.
                File(pluginsDir, fileName.substringBefore('|')).delete()
                managed.remove(slug)
                log("[PatatasMC] Plugin $slug deselected, removed " +
                    "live jar (saved copy kept in cache)")
            }
        }
        for (slug in slugs) {
            try {
                // ViaVersion is the 26.4.1 bridge on Leaf 26.3
                // (PatatasFork.PENDING_LEAF_MC): a cached jar from
                // before 26.4.1 protocol support must not be kept
                // forever by the no-download shortcuts below, or
                // 26.4.1 Java/Geyser clients stay locked out.
                // ViaBackwards (older clients -> this server) and
                // ViaRewind (1.8/1.9 clients) are the same kind of
                // protocol bridge: a stale cached jar silently
                // rejects the older clients it exists for. Always
                // ask Modrinth for the latest build; the sha512
                // check further down still avoids the download
                // when nothing changed, and the catch below keeps
                // the cached jar when offline.
                val alwaysCheckLatest = slug in
                    setOf("viaversion", "viabackwards", "viarewind")
                // Managed value: fileName|sha512|mcVersion (older: fileName).
                // Valid cached jar for this version = no API, no download,
                // and the plugin's own config/data folder is never touched.
                val cachedParts = managed[slug]?.split('|')
                if (!alwaysCheckLatest &&
                    cachedParts != null && cachedParts.size >= 3 &&
                    cachedParts[2] == mcVersion &&
                    validCachedJar(File(pluginsDir, cachedParts[0]),
                        cachedParts[1].takeIf { it.isNotBlank() })
                ) {
                    rememberInCache(context, "plugin", index, slug,
                        mcVersion, "-", cachedParts[0],
                        cachedParts[1].takeIf { it.isNotBlank() },
                        File(pluginsDir, cachedParts[0]))
                    log("[PatatasMC] Using cached plugin $slug " +
                        "(${cachedParts[0]}, no download)")
                    continue
                }
                // Saved build for this version from an earlier switch
                // or deselect: copy from cache, no API, no download.
                val indexedPlugin = index["$slug|$mcVersion|-"]
                if (!alwaysCheckLatest && indexedPlugin != null) {
                    val parts = indexedPlugin
                    val cached = cacheFile(context, "plugin", parts)
                    if (validCachedJar(cached,
                            parts[4].takeIf { it.isNotBlank() })) {
                        val dest = File(pluginsDir, parts[3])
                        installFromCache(cached, dest)
                        val old = managed[slug]?.substringBefore('|')
                        if (old != null && old != parts[3])
                            File(pluginsDir, old).delete()
                        managed[slug] = "${parts[3]}|${parts[4]}|$mcVersion"
                        log("[PatatasMC] Using cached plugin $slug " +
                            "(${parts[3]}, no download)")
                        continue
                    }
                }
                val file = try {
                    ModrinthApi.latestPlugin(slug, mcVersion)
                } catch (e: Exception) {
                    // Offline update check (ViaVersion bridge):
                    // keep booting with the cached jar instead of
                    // failing the plugin; it is only stale, and
                    // the next online start retries the check.
                    if (cachedParts != null &&
                        cachedParts.size >= 3 &&
                        cachedParts[2] == mcVersion &&
                        validCachedJar(
                            File(pluginsDir, cachedParts[0]),
                            cachedParts[1].takeIf { it.isNotBlank() })) {
                        log("[PatatasMC] Plugin $slug update " +
                            "check failed (${e.message}); using " +
                            "cached ${cachedParts[0]}")
                        continue
                    }
                    // Update check failed and the live jar is for
                    // another version: park it instead of letting
                    // the server load an incompatible jar while
                    // the log only says the plugin failed.
                    if (parkLiveJar(context, "plugin", index, slug,
                            pluginsDir, managed, cachedParts, log))
                        log("[PatatasMC] Plugin $slug: parked " +
                            "old-version jar")
                    throw e
                }
                if (file == null) {
                    // No build tagged for this version. A valid
                    // cached jar FOR this version (listing since
                    // removed/untagged) is kept; an old-version
                    // jar is parked, never silently loaded.
                    if (cachedParts != null &&
                        cachedParts.size >= 3 &&
                        cachedParts[2] == mcVersion &&
                        validCachedJar(
                            File(pluginsDir, cachedParts[0]),
                            cachedParts[1].takeIf { it.isNotBlank() })) {
                        log("[PatatasMC] Plugin $slug: no build " +
                            "listed for Minecraft $mcVersion, " +
                            "keeping cached ${cachedParts[0]}")
                    } else if (parkLiveJar(context, "plugin",
                            index, slug, pluginsDir, managed,
                            cachedParts, log)) {
                        log("[PatatasMC] Plugin $slug: no build " +
                            "for Minecraft $mcVersion, parked " +
                            "old-version jar")
                    } else {
                        log("[PatatasMC] Plugin $slug: no build for Minecraft $mcVersion, skipped")
                    }
                    continue
                }
                val dest = File(pluginsDir, file.fileName)
                if (validCachedJar(dest, file.sha512)) {
                    log("[PatatasMC] Using cached plugin $slug " +
                        "(${file.fileName}, no download)")
                } else {
                    log("[PatatasMC] Downloading plugin $slug (${file.fileName})…")
                    Net.download(file.url, dest,
                        sha512 = file.sha512, onProgress = log)
                }
                // Old jar removed only after the new one is proven.
                val old = managed[slug]?.substringBefore('|')
                if (old != null && old != file.fileName)
                    File(pluginsDir, old).delete()
                managed[slug] = "${file.fileName}|${file.sha512 ?: ""}|$mcVersion"
                rememberInCache(context, "plugin", index, slug,
                    mcVersion, "-", file.fileName, file.sha512, dest)
            } catch (e: Exception) {
                log("[PatatasMC] Plugin $slug failed: ${e.message}")
            }
        }
        AtomicFiles.writeText(managedFile, managed.entries.joinToString("\n") { "${it.key}=${it.value}" })
    }


    /** Fabric server launcher jar (downloads vanilla + loader on first run).
     *  Per-version saved copy in downloads/, so A -> B -> A never
     *  re-downloads the launcher. */
    fun ensureFabric(context: Context, mcVersion: String, log: (String) -> Unit): File {
        val jar = File(Paths.serverDir(context), "fabric-server.jar")
        val marker = File(Paths.serverDir(context), ".fabric-build")
        val saved = File(Paths.downloadsDir(context),
            "fabric-$mcVersion.jar")
        if (isValidJar(saved)) {
            AtomicFiles.writeText(marker, mcVersion)
            log("[PatatasMC] Using cached Fabric server for " +
                "Minecraft $mcVersion (no download)")
            return saved
        }
        val markerVersion = if (marker.exists())
            marker.readText().trim() else ""
        if (markerVersion == mcVersion && isValidJar(jar)) {
            log("[PatatasMC] Using cached Fabric server for " +
                "Minecraft $mcVersion (no download)")
            return jar
        }
        // Archive the outgoing version's launcher before replacing.
        if (markerVersion.isNotBlank() && markerVersion != mcVersion &&
            isValidJar(jar)) {
            val archived = File(Paths.downloadsDir(context),
                "fabric-$markerVersion.jar")
            if (!isValidJar(archived)) {
                try { installFromCache(jar, archived) } catch (_: Exception) {}
            }
        }
        log("[PatatasMC] Downloading Fabric server launcher for Minecraft $mcVersion…")
        Net.download(FabricApi.serverJarUrl(mcVersion), saved, onProgress = log)
        AtomicFiles.writeText(marker, mcVersion)
        return saved
    }

    /** NeoForge installer jar; ServerEngine runs it once (--installServer).
     *  Once installed for a Minecraft version, the installed build is
     *  reused with NO version API call: the old flow asked Maven for
     *  "latest" every start and downloaded + reinstalled whenever a
     *  newer NeoForge build appeared. */
    fun ensureNeoForgeInstaller(
        context: Context, mcVersion: String, log: (String) -> Unit
    ): Pair<File, String> {
        val serverDir = Paths.serverDir(context)
        val marker = File(serverDir, ".neoforge-build")
        fun argsFile(version: String) = File(serverDir,
            "libraries/net/neoforged/neoforge/$version/unix_args.txt")
        fun installerJar(version: String) = File(
            Paths.downloadsDir(context), "neoforge-$version-installer.jar")
        if (marker.isFile) {
            val parts = marker.readText().trim().split('|')
            if (parts.size >= 2 && parts[0] == mcVersion &&
                argsFile(parts[1]).isFile) {
                log("[PatatasMC] Using cached NeoForge ${parts[1]} " +
                    "for Minecraft $mcVersion (no download)")
                return installerJar(parts[1]) to parts[1]
            }
        }
        // Legacy install without marker: reuse an already-installed
        // build for this Minecraft version instead of asking Maven.
        val prefix = (if (mcVersion.startsWith("1."))
            mcVersion.removePrefix("1.") else mcVersion) + "."
        val installed = File(serverDir,
            "libraries/net/neoforged/neoforge").listFiles()
            ?.filter {
                it.isDirectory && it.name.startsWith(prefix) &&
                    File(it, "unix_args.txt").isFile
            }
            ?.map { it.name }
            ?.sortedWith(compareBy(
                { v: String -> v.contains("beta") },
                { v: String -> v.split('.')
                    .map { n -> n.takeWhile(Char::isDigit)
                        .toIntOrNull() ?: 0 }
                    .fold(0L) { acc, n -> acc * 1000 + n } }
            ))
            ?.lastOrNull()
        if (installed != null) {
            AtomicFiles.writeText(marker, "$mcVersion|$installed")
            log("[PatatasMC] Using cached NeoForge $installed " +
                "for Minecraft $mcVersion (no download)")
            return installerJar(installed) to installed
        }
        val version = NeoForgeApi.latestVersion(mcVersion)
        val jar = installerJar(version)
        if (!isValidJar(jar)) {
            log("[PatatasMC] Downloading NeoForge $version installer…")
            Net.download(NeoForgeApi.installerUrl(version), jar, onProgress = log)
        } else log("[PatatasMC] Using cached NeoForge $version installer (no download)")
        AtomicFiles.writeText(marker, "$mcVersion|$version")
        return jar to version
    }

    /** Mods for Fabric/NeoForge, same managed-cache rules as plugins. */
    fun installMods(
        context: Context, slugs: Set<String>, mcVersion: String,
        loader: String, log: (String) -> Unit, cleanupDeselected: Boolean = true
    ) {
        val modsDir = Paths.modsDir(context)
        val managedFile = File(modsDir, ".patatasmc-managed")
        val managed = if (managedFile.exists()) managedFile.readLines()
            .mapNotNull { val i = it.indexOf('='); if (i > 0) it.take(i) to it.drop(i + 1) else null }
            .toMap().toMutableMap() else mutableMapOf()
        val index = cacheIndex(context, "mod")
        for ((slug, value) in managed.toMap()) {
            if (cleanupDeselected && slug !in slugs) {
                File(modsDir, value.substringBefore('|')).delete()
                managed.remove(slug)
                log("[PatatasMC] Mod $slug deselected, removed " +
                    "live jar (saved copy kept in cache)")
            }
        }
        for (slug in slugs) {
            try {
                val cached = managed[slug]?.split('|')
                // sha512 verified too now: the old check accepted any
                // jar with a manifest, so a corrupt mod stayed forever.
                if (cached != null && cached.size >= 4 &&
                    cached[2] == mcVersion && cached[3] == loader &&
                    validCachedJar(File(modsDir, cached[0]),
                        cached[1].takeIf { it.isNotBlank() })) {
                    rememberInCache(context, "mod", index, slug,
                        mcVersion, loader, cached[0],
                        cached[1].takeIf { it.isNotBlank() },
                        File(modsDir, cached[0]))
                    log("[PatatasMC] Using cached mod $slug " +
                        "(${cached[0]}, no download)")
                    continue
                }
                val indexedMod = index["$slug|$mcVersion|$loader"]
                if (indexedMod != null) {
                    val parts = indexedMod
                    val saved = cacheFile(context, "mod", parts)
                    if (validCachedJar(saved,
                            parts[4].takeIf { it.isNotBlank() })) {
                        installFromCache(saved, File(modsDir, parts[3]))
                        val old = managed[slug]?.substringBefore('|')
                        if (old != null && old != parts[3])
                            File(modsDir, old).delete()
                        managed[slug] =
                            "${parts[3]}|${parts[4]}|$mcVersion|$loader"
                        log("[PatatasMC] Using cached mod $slug " +
                            "(${parts[3]}, no download)")
                        continue
                    }
                }
                val file = try {
                    ModrinthMods.latestFile(slug, mcVersion, loader)
                } catch (e: Exception) {
                    // Failed check + old-version/loader jar:
                    // park it rather than load it silently.
                    // (A same-version/loader valid jar already
                    // continued above, so anything here is stale
                    // or invalid.)
                    if (parkLiveJar(context, "mod", index, slug,
                            modsDir, managed, cached, log))
                        log("[PatatasMC] Mod $slug: parked old jar")
                    throw e
                }
                if (file == null) {
                    // Same rule as plugins: an old-version/loader
                    // jar left in mods/ would be loaded anyway
                    // while the log said "skipped". Park it
                    // (cache copy kept, restores on switch back).
                    if (parkLiveJar(context, "mod", index, slug,
                            modsDir, managed, cached, log)) {
                        log("[PatatasMC] Mod $slug: no $loader " +
                            "build for Minecraft $mcVersion, " +
                            "parked old jar")
                    } else {
                        log("[PatatasMC] Mod $slug: no $loader build for Minecraft $mcVersion, skipped")
                    }
                    continue
                }
                val dest = File(modsDir, file.fileName)
                if (validCachedJar(dest, file.sha512)) {
                    log("[PatatasMC] Using cached mod $slug " +
                        "(${file.fileName}, no download)")
                } else {
                    log("[PatatasMC] Downloading mod $slug (${file.fileName})…")
                    Net.download(file.url, dest,
                        sha512 = file.sha512, onProgress = log)
                }
                val old = managed[slug]?.substringBefore('|')
                if (old != null && old != file.fileName)
                    File(modsDir, old).delete()
                managed[slug] =
                    "${file.fileName}|${file.sha512 ?: ""}|$mcVersion|$loader"
                rememberInCache(context, "mod", index, slug,
                    mcVersion, loader, file.fileName, file.sha512, dest)
            } catch (e: Exception) {
                log("[PatatasMC] Mod $slug failed: ${e.message}")
            }
        }
        AtomicFiles.writeText(managedFile, managed.entries.joinToString("\n") { "${it.key}=${it.value}" })
    }

    /**
     * Modrinth modpack (.mrpack): download pack, install every server
     * file from modrinth.index.json (sha512), apply overrides/ +
     * server-overrides/. Zip-slip guarded. Free, official CDN only.
     */
    fun installModpack(
        context: Context, slug: String, mcVersion: String,
        loader: String, log: (String) -> Unit
    ) {
        val file = ModrinthMods.latestFile(slug, mcVersion, loader)
            ?: throw IllegalStateException(
                "No $loader modpack build of $slug for Minecraft $mcVersion")
        val pack = File(Paths.downloadsDir(context), file.fileName)
        val packMarker = File(Paths.serverDir(context),
            ".modpack-$slug")
        val packKey = "$mcVersion|$loader|${file.fileName}|${file.sha512 ?: ""}"
        val alreadyInstalled = packMarker.isFile &&
            packMarker.readText().trim() == packKey &&
            validCachedPack(pack, file.sha512)
        if (validCachedPack(pack, file.sha512)) {
            log("[PatatasMC] Using cached modpack $slug " +
                "(${file.fileName}, no download)")
        } else {
            log("[PatatasMC] Downloading modpack $slug (${file.fileName})…")
            Net.download(file.url, pack, sha512 = file.sha512, onProgress = log)
        }
        val serverDir = Paths.serverDir(context)
        var indexJson: String? = null
        // Zip-bomb caps (same idea as WorldImport): a hostile or
        // corrupt pack must not fill the phone / OOM the app via
        // an unbounded index read or overrides extraction. Real
        // packs: index is KBs, overrides are configs (MBs).
        val maxIndexBytes = 16L * 1024 * 1024
        val maxOverrideEntries = 20_000
        val maxOverrideBytes = 2L * 1024 * 1024 * 1024
        java.util.zip.ZipFile(pack).use { zip ->
            zip.getEntry("modrinth.index.json")?.let { entry ->
                if (entry.size > maxIndexBytes)
                    throw IllegalStateException("Bad modpack: index too large")
                val bytes = zip.getInputStream(entry).use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        if (buf.size() + n > maxIndexBytes)
                            throw IllegalStateException(
                                "Bad modpack: index too large")
                        buf.write(chunk, 0, n)
                    }
                    buf.toByteArray()
                }
                indexJson = String(bytes, Charsets.UTF_8)
            }
            // Overrides only on a genuinely new pack install:
            // re-applying them on every re-entry would overwrite
            // the user's config/world edits with pack defaults.
            val entries = if (alreadyInstalled) null else zip.entries()
            var overrideEntries = 0
            var overrideBytes = 0L
            while (entries != null && entries.hasMoreElements()) {
                val e = entries.nextElement()
                val rel = when {
                    e.name.startsWith("server-overrides/") ->
                        e.name.removePrefix("server-overrides/")
                    e.name.startsWith("overrides/") ->
                        e.name.removePrefix("overrides/")
                    else -> continue
                }
                if (rel.isBlank() || e.isDirectory) continue
                if (++overrideEntries > maxOverrideEntries)
                    throw IllegalStateException(
                        "Bad modpack: too many override files")
                if (e.size > maxOverrideBytes - overrideBytes)
                    throw IllegalStateException(
                        "Bad modpack: overrides too large")
                val out = File(serverDir, rel)
                if (!out.canonicalPath.startsWith(
                        serverDir.canonicalPath + File.separator)) continue
                out.parentFile?.mkdirs()
                // Count actual bytes, not just declared e.size
                // (a lying header must not bypass the cap).
                zip.getInputStream(e).use { input ->
                    out.outputStream().use { output ->
                        val chunk = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            overrideBytes += n
                            if (overrideBytes > maxOverrideBytes)
                                throw IllegalStateException(
                                    "Bad modpack: overrides too large")
                            output.write(chunk, 0, n)
                        }
                    }
                }
            }
        }
        val index = org.json.JSONObject(
            indexJson ?: throw IllegalStateException("Bad modpack: no modrinth.index.json"))
        val files = index.optJSONArray("files") ?: org.json.JSONArray()
        if (files.length() > 20_000)
            throw IllegalStateException("Bad modpack: too many files")
        var installed = 0
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val env = f.optJSONObject("env")?.optString("server") ?: "required"
            if (env == "unsupported") continue
            val path = f.getString("path")
            val out = File(serverDir, path)
            if (!out.canonicalPath.startsWith(
                    serverDir.canonicalPath + File.separator)) continue
            val sha512 = f.optJSONObject("hashes")?.optString("sha512")
            if (out.isFile && !sha512.isNullOrBlank() &&
                Net.hash(out, "SHA-512").equals(sha512, true)) { installed++; continue }
            // No hash in the index: same size = same file, keep it
            // instead of re-downloading on every pack install.
            val fileSize = f.optLong("fileSize", -1)
            if (out.isFile && sha512.isNullOrBlank() &&
                fileSize > 0 && out.length() == fileSize) { installed++; continue }
            val url = f.getJSONArray("downloads").getString(0)
            log("Modpack file ${i + 1}/${files.length()}: $path")
            Net.download(url, out, sha512 = sha512?.takeIf { it.isNotBlank() },
                onProgress = log)
            installed++
        }
        AtomicFiles.writeText(packMarker, packKey)
        log("[PatatasMC] Modpack $slug installed: $installed server files " +
            "(saved on this phone; re-install reuses the cache). Restart to play.")
    }

    /** Pumpkin: native Rust server, official Android ARM64 binary (~225 MB). */
    fun ensurePumpkin(context: Context, log: (String) -> Unit): File {
        if (isArm32Only()) throw IllegalStateException(
            "Pumpkin has no ARM32 build. On this 32-bit phone use " +
                "the Leaf engine instead.")
        val dest = File(Paths.binDir(context), "pumpkin")
        val marker = File(Paths.binDir(context), ".pumpkin-build")
        if (dest.isFile && dest.length() > 0) {
            val size = if (marker.exists())
                marker.readText().trim().split('|')
                    .getOrNull(1)?.toLongOrNull() ?: -1 else -1
            // Marker missing (legacy) but a real ELF binary is
            // saved: reuse it instead of downloading 225 MB again.
            if ((size <= 0 || dest.length() == size) &&
                NativeExec.elfType(dest) in listOf(2, 3)) {
                if (!marker.exists())
                    AtomicFiles.writeText(marker, "pumpkin-aarch64-android|${dest.length()}|")
                if (!dest.canExecute()) dest.setExecutable(true, false)
                log("[PatatasMC] Using cached Pumpkin (no download)")
                return dest
            }
        }
        log("[PatatasMC] Downloading Pumpkin (Rust server, about 225 MB, one time)…")
        val assets = GitHubApi.releaseAssets("Pumpkin-MC/Pumpkin")
        val asset = assets.firstOrNull { it.name == "pumpkin-aarch64-android" }
            ?: throw IllegalStateException("Pumpkin Android ARM64 build not found in latest release")
        Net.download(
            asset.url, dest, sha256 = asset.sha256,
            expectedSize = asset.size, onProgress = log
        )
        dest.setExecutable(true, false)
        AtomicFiles.writeText(marker, "${asset.name}|${asset.size}|${asset.sha256 ?: ""}")
        return dest
    }

    /**
     * Playit agent. There is no official Android build; the Linux aarch64 build
     * is a static musl binary, which is what Termux users run on Android.
     * First run prints a claim link; the user opens it once, free account,
     * then creates a Minecraft Java tunnel to 127.0.0.1:25565
     * (and UDP + TCP tunnels to 19132 for Bedrock) in the Playit dashboard.
     */
    fun ensurePlayit(context: Context, log: (String) -> Unit): File {
        // Playit publishes linux-armv7 as a glibc dynamic binary
        // (interp /lib/ld-linux-armhf.so.3, verified 2026-12-30),
        // unlike the static aarch64 build: it cannot run on
        // Android bionic. Fail clear; LAN/port-forward still work.
        if (isArm32Only() &&
            Paths.bundledNative(context, "libplayit.so") == null) {
            throw IllegalStateException(
                "Playit has no Android ARM32 build (linux-armv7 is " +
                    "glibc). Use same-Wi-Fi LAN or port-forward " +
                    "25565 on this 32-bit phone.")
        }
        // Bundled in jniLibs as libplayit.so (playit-linux-aarch64 v2.1.1,
        // sha256 99e3ad83...): nativeLibraryDir stays executable under
        // W^X, and this static ET_EXEC binary can never run via linker64
        // ("unexpected e_type: 2" on the 2026-12-24 phone test).
        Paths.bundledNative(context, "libplayit.so")?.let {
            log("[PatatasMC] Using bundled Playit agent (no download)")
            return it
        }
        val dest = File(Paths.binDir(context), "playit")
        if (dest.isFile && dest.length() > 0 &&
            NativeExec.elfType(dest) in listOf(2, 3)) {
            log("[PatatasMC] Using cached Playit agent (no download)")
            return dest
        }
        log("[PatatasMC] Downloading Playit tunnel agent…")
        val assets = GitHubApi.releaseAssets("playit-cloud/playit-agent")
        // Fallback only: bundled daemon is the norm. Require the
        // daemon asset explicitly; playit-cli cannot run as playitd.
        val asset = assets.firstOrNull {
            it.name.contains("playitd") &&
                if (isArm64()) it.name.contains("aarch64")
                else it.name.contains("armv7")
        } ?: throw IllegalStateException(
            "Playit daemon ${archLabel()} build not found in latest release")
        Net.download(asset.url, dest, sha256 = asset.sha256, onProgress = log)
        dest.setExecutable(true, false)
        return dest
    }

    /** playit-cli frontend (bundled libplayitcli.so, v2.1.1 aarch64,
     *  sha256 52560eb0...): `setup` against the daemon socket prints
     *  the claim link. Null if the bundled copy is missing. */
    fun ensurePlayitCli(context: Context, log: (String) -> Unit): File? =
        Paths.bundledNative(context, "libplayitcli.so")

    private fun extractTarXz(archive: File, destDir: File) {
        destDir.mkdirs()
        val canonicalDest = destDir.canonicalPath
        // Bounded extraction: the bundled JRE is 360 entries / 157 MiB
        // (verified 2026-12-30), so these caps are >6x headroom, but a
        // corrupt or hostile archive (stock JRE downloads may carry no
        // sha256) must not fill the phone storage with an xz bomb.
        var entries = 0
        var extractedBytes = 0L
        val maxExtractedBytes = 1024L * 1024 * 1024
        // Copy (hardlink / symlink fallback) counts toward the same
        // cap: an uncounted copyTo of a near-1 GB target repeated
        // per link entry would fill storage past the cap.
        fun copyCounted(src: File, out: File) {
            src.inputStream().buffered().use { input ->
                out.outputStream().buffered().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        extractedBytes += n
                        if (extractedBytes > maxExtractedBytes)
                            throw IllegalStateException(
                                "Java archive expands past 1 GB. " +
                                    "Extraction cancelled.")
                        output.write(buf, 0, n)
                    }
                }
            }
        }
        archive.inputStream().buffered().use { raw ->
            // Memory limit (KB): without it a hostile xz header can
            // demand a ~1.5 GB dictionary and OOM the app before
            // any byte cap applies. Bundled JRE needs 9 MiB; the
            // largest xz preset dictionary is 64 MiB.
            XZCompressorInputStream(raw, false, 256 * 1024).use { xz ->
                // Bound total decompressed tar bytes, not just bytes
                // written: skipped entries (outside path, rejected
                // link, non-regular) and pax/longname headers are
                // decompressed by nextTarEntry without ever hitting
                // the write cap, so one huge skipped entry could
                // burn CPU unbounded. Slack covers tar headers and
                // padding for 20k entries.
                val bounded = object : java.io.FilterInputStream(xz) {
                    private var total = 0L
                    private val maxTotal =
                        maxExtractedBytes + 64L * 1024 * 1024
                    private fun add(n: Long) {
                        if (n <= 0) return
                        total += n
                        if (total > maxTotal)
                            throw IllegalStateException(
                                "Java archive expands past 1 GB. " +
                                    "Extraction cancelled.")
                    }
                    override fun read(): Int {
                        val r = super.read()
                        if (r >= 0) add(1)
                        return r
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) add(n.toLong())
                        return n
                    }
                    override fun skip(n: Long): Long {
                        if (n > maxTotal - total)
                            throw IllegalStateException(
                                "Java archive expands past 1 GB. " +
                                    "Extraction cancelled.")
                        val skipped = super.skip(n)
                        add(skipped)
                        return skipped
                    }
                }
                TarArchiveInputStream(bounded).use { tar ->
                    var entry = tar.nextTarEntry
                    while (entry != null) {
                        if (++entries > 20_000)
                            throw IllegalStateException(
                                "Java archive has implausibly many files. " +
                                    "Extraction cancelled.")
                        val out = File(destDir, entry.name)
                        val outCanonical = out.canonicalPath
                        // Zip-slip guard: never write outside the runtime folder.
                        if (outCanonical != canonicalDest &&
                            !outCanonical.startsWith(canonicalDest + File.separator)) {
                            entry = tar.nextTarEntry
                            continue
                        }
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else if (entry.isSymbolicLink) {
                            // Symlink target must stay inside the runtime
                            // folder too: an absolute/outside link would
                            // let later entries (or the JVM) read/write
                            // outside it. Real JRE links are relative
                            // and internal (verified in bundled tar).
                            // Also reject self/ancestor links: a link
                            // to its own parent folder makes later
                            // walkTopDown() permission fixing recurse
                            // through it until PATH_MAX.
                            // Absolute linkNames must be rejected
                            // outright, not canonical-checked:
                            // File(parent, "/etc") concatenates in
                            // Java (canonical = parent/etc, inside),
                            // so the check passed while Os.symlink
                            // created a link to the real /etc
                            // (verified in a local tar test).
                            val target = File(out.parentFile, entry.linkName)
                            val targetCanonical = target.canonicalPath
                            val parentCanonical = File(outCanonical)
                                .parentFile?.canonicalPath ?: canonicalDest
                            if (entry.linkName.startsWith("/") ||
                                !targetCanonical.startsWith(
                                    canonicalDest + File.separator) ||
                                targetCanonical == outCanonical ||
                                parentCanonical == targetCanonical ||
                                parentCanonical.startsWith(
                                    targetCanonical + File.separator)) {
                                entry = tar.nextTarEntry
                                continue
                            }
                            out.parentFile?.mkdirs()
                            if (out.exists()) out.delete()
                            try {
                                android.system.Os.symlink(entry.linkName, out.absolutePath)
                            } catch (_: Exception) {
                                // Fall back to a copy of the target if present.
                                if (target.isFile) copyCounted(target, out)
                            }
                        } else if (entry.isLink) {
                            // Hardlink: linkName is archive-root
                            // relative. Never create it as a link
                            // (an outside target must not be
                            // reachable) and never as an empty file
                            // (the old else-branch did that, silently
                            // corrupting the runtime); copy the
                            // already-extracted inside target, counted.
                            val target = File(destDir, entry.linkName)
                            if (!entry.linkName.startsWith("/") &&
                                target.canonicalPath.startsWith(
                                    canonicalDest + File.separator) &&
                                target.isFile) {
                                out.parentFile?.mkdirs()
                                copyCounted(target, out)
                            }
                        } else if (entry.linkFlag.toInt() in
                            listOf(0, '0'.code, '7'.code, 'S'.code)) {
                            // Regular file only (incl. contiguous and
                            // old-GNU sparse; pax sparse arrives as
                            // '0'). FIFO/device/socket entries fall
                            // through and are skipped, not written
                            // as regular files.
                            out.parentFile?.mkdirs()
                            // Count while streaming; never trust the
                            // declared entry size alone.
                            out.outputStream().buffered().use { output ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = tar.read(buf)
                                    if (n < 0) break
                                    extractedBytes += n
                                    if (extractedBytes > maxExtractedBytes)
                                        throw IllegalStateException(
                                            "Java archive expands past 1 GB. " +
                                                "Extraction cancelled.")
                                    output.write(buf, 0, n)
                                }
                            }
                        }
                        entry = tar.nextTarEntry
                    }
                }
            }
        }
    }
}

/**
 * Starting native binaries on Android 10+ is restricted (W^X): apps
 * targeting SDK 29+ may not execve() files from their writable data
 * folder. PatatasMC therefore layers three routes:
 *  1. jniLibs launchers in nativeLibraryDir (always executable):
 *     libjvmlauncher.so dlopen()s the JRE's libjli.so in-process
 *     (PojavLauncher/Amethyst route), libplayit.so is the Playit agent.
 *  2. targetSdk 28, which keeps direct exec of downloaded binaries
 *     working on Android 10+ (the Termux route) for sideload installs.
 *  3. /system/bin/linker64 as a last resort, ONLY for PIE (ET_DYN)
 *     binaries: linker64 rejects static ET_EXEC files such as Playit
 *     with "unexpected e_type: 2" (real-phone test 2026-12-24), and a
 *     downloaded bin/java launched through it still died with
 *     "Permission denied" when it tried to exec itself.
 */
object NativeExec {
    fun start(
        command: List<String>,
        workDir: File,
        env: Map<String, String> = emptyMap()
    ): Process {
        val attempts = mutableListOf(command)
        if (!command.first().endsWith("linker64") &&
            elfType(File(command.first())) == 3) { // ET_DYN = PIE
            attempts += listOf("/system/bin/linker64") + command
        }
        var lastError: Exception? = null
        for (attempt in attempts) {
            try {
                val builder = ProcessBuilder(attempt)
                    .directory(workDir)
                    .redirectErrorStream(true)
                builder.environment().putAll(env)
                return builder.start()
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException(
            "Could not start ${File(command.first()).name}: ${lastError?.message}. " +
                "This Android version may block downloaded programs; see docs/TESTING.md.",
            lastError
        )
    }

    /** ELF e_type (2 = ET_EXEC static, 3 = ET_DYN PIE/shared), -1 unknown. */
    fun elfType(file: File): Int = try {
        val header = ByteArray(18)
        file.inputStream().use { it.read(header) }
        if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte()) -1
        else (header[16].toInt() and 0xff) or ((header[17].toInt() and 0xff) shl 8)
    } catch (_: Exception) {
        -1
    }
}
