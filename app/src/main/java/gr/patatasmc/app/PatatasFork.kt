package gr.patatasmc.app

/**
 * Patatas Java ARM / Patatas Leaf integration (wired 2026-12-29,
 * audited 2026-12-30 for all 9 Minecraft versions).
 *
 * What is actually inside / fetched today — do not over-claim:
 *  - Bundled in the APK (sha256-pinned, verified CI builds
 *    downloaded 2026-12-29): Patatas Java 25 and Patatas Leaf
 *    26.3 ONLY (CI #72 artifact, verified 2026-12-31: sha256
 *    manifest match, all 10 boost modules + Ferrite FastMap
 *    classes inside the server jar). Bundling all 9 Leaf jars would add ~750 MB.
 *  - Fetched at runtime, Patatas repos first: Leaf for the other
 *    8 versions from patatas-leaf release tag "leaf-<mc>", Java
 *    from patatas-java tag "jre<version>". Those releases are NOT
 *    published yet (owner approval pending; CI artifacts need
 *    auth and expire). The jars themselves exist: Leaf CI #83
 *    (2026-12-31) was green for all 9 versions plus the Paper
 *    26.4.1 fallback, so publishing leaf-<mc> releases is the
 *    only step left before the other 8 run Patatas Leaf.
 *  - Until a matching Patatas release asset exists, the app
 *    falls back to stock Leaf (dl.leafmc.one) / stock Android
 *    OpenJDK and must say so in the log — it must never present
 *    a stock jar/runtime as Patatas. A cached stock jar/runtime
 *    is retried against the fork source when online, but stays
 *    usable offline instead of failing the start.
 *  - Java pairing: 26.3/26.2/26.1.2 use Java 25 (bundled);
 *    1.21.11..1.21.4 use Java 21 (fetched; no bundled Java 21).
 *
 * Bundled binaries are gitignored (app/src/main/assets/patatas/)
 * so they are never pushed to the public repo by accident.
 */
object PatatasFork {
    const val JAVA_REPO = "manassisbantinos-design/patatas-java"
    const val LEAF_REPO = "manassisbantinos-design/patatas-leaf"
    val javaEnabled: Boolean get() = JAVA_REPO.isNotBlank()
    val leafEnabled: Boolean get() = LEAF_REPO.isNotBlank()

    const val BUNDLED_JAVA_VERSION = 25
    const val BUNDLED_JAVA_ASSET =
        "patatas/jre25-arm64-20261229-release.tar.xz"
    const val BUNDLED_JAVA_NAME = "jre25-arm64-20261229-release.tar.xz"
    const val BUNDLED_JAVA_SIZE = 38323556L
    const val BUNDLED_JAVA_SHA256 =
        "89ed1859b7d69ecfb45581b7c83a0077bc75fe1bbe2bc8a0e5b3a7d07212b0da"

    /** The 9 target MC versions (same list as the MainActivity
     *  fallback picker and the patatas-leaf CI matrix). This is a
     *  target list, NOT proof a Patatas jar exists for each one:
     *  only [BUNDLED_LEAF_MC] is bundled/proven; the rest are
     *  fetched from release tag "leaf-<mc>" if/when published,
     *  with stock Leaf fallback until then. */
    val LEAF_MC_VERSIONS = listOf(
        "26.3", "26.2", "26.1.2",
        "1.21.11", "1.21.8", "1.21.7", "1.21.6", "1.21.5", "1.21.4")
    fun isPatatasLeafVersion(mcVersion: String): Boolean =
        mcVersion in LEAF_MC_VERSIONS
    fun leafReleaseTag(mcVersion: String) = "leaf-$mcVersion"

    /** Minecraft 26.4.1 (2026-12-17) has Paper beta + Geyser
     *  support, but Leaf upstream has no ver/26.4.1 branch yet
     *  (checked 2026-12-31: only ver/26.3, ver/26.2,
     *  ver/26.1.2, ver/1.21.11). Do NOT add 26.4.1 to
     *  LEAF_MC_VERSIONS / CI matrix until that branch exists --
     *  clone would fail and no Patatas jar could be built.
     *  Fallback until then: run Patatas Leaf 26.3 and auto-add
     *  ViaVersion so 26.4.1 Java clients and current Geyser
     *  (which joins as a 26.4.1 player) can connect. When
     *  ver/26.4.1 appears, move it into LEAF_MC_VERSIONS +
     *  patatas-leaf matrix (instead of plain 26.4) and build
     *  with FerriteCore + all boosts inside like 26.3. */
    const val PENDING_LEAF_MC = "26.4.1"
    const val PENDING_FALLBACK_MC = "26.3"
    // Always on the fallback version, not only with Bedrock:
    // 26.4.1 Java clients need the bridge too, and current Geyser
    // joins as a 26.4.1 player. ViaVersion is small and cached.
    fun needsViaVersionBridge(mcVersion: String, bedrock: Boolean): Boolean =
        mcVersion == PENDING_FALLBACK_MC

    const val BUNDLED_LEAF_MC = "26.3"
    const val BUNDLED_LEAF_ASSET = "patatas/patatas-leaf-26.3.jar"
    const val BUNDLED_LEAF_NAME = "patatas-leaf-26.3.jar"
    const val BUNDLED_LEAF_SIZE = 82512430L
    const val BUNDLED_LEAF_SHA256 =
        "5b44684dfc874d93370e2b81ca379922f30b940963da85332dc1f1977bde4922"

    /**
     * Strict Patatas Leaf release-asset match for [mcVersion].
     * The old `name.contains(mcVersion)` could pick a non-runnable
     * jar from a multi-jar release (leaf-server-*-mojmap.jar
     * without paperclip, -sources/-javadoc/-dev) or a jar whose
     * name merely contains
     * the version as a substring of another number. Require the
     * version as a whole token (bounded by non-digit/non-dot or
     * end of name), a .jar suffix, and no auxiliary-jar markers.
     * Accepts the names the Leaf workflow actually produces
     * (leaf-paperclip-<mc>.local-SNAPSHOT.jar) and the planned
     * release name (patatas-leaf-<mc>.jar).
     */
    fun isPatatasLeafAsset(name: String, mcVersion: String): Boolean {
        val lower = name.lowercase()
        if (!lower.endsWith(".jar")) return false
        if (listOf("-sources", "-javadoc", "-dev",
                "-bundler", "-api", "-test").any { it in lower }) {
            return false
        }
        // 1.21.x runnable jar is the MOJMAP paperclip (paperweight
        // dropped reobf, Leaf CI #82); a bare -mojmap server jar
        // is not runnable, a mojmap paperclip jar is.
        if ("-mojmap" in lower && "paperclip" !in lower) {
            return false
        }
        // After the version, ".jar"/".local-SNAPSHOT" is fine but
        // another digit or ".<digit>" means a different version
        // (26.30 / 26.3.1 must not match a 26.3 request).
        val token = Regex(
            "(?<![0-9.])" + Regex.escape(mcVersion) +
                "(?![0-9])(?!\\.[0-9])")
        return token.containsMatchIn(lower)
    }

    /** Runnable-jar preference among matching assets: paperclip
     *  first (that is the bootable Leaf artifact), then an
     *  explicitly patatas-named jar, then anything else. */
    fun patatasLeafAssetRank(name: String): Int {
        val lower = name.lowercase()
        return when {
            "paperclip" in lower -> 0
            lower.startsWith("patatas-leaf-") -> 1
            else -> 2
        }
    }
}
