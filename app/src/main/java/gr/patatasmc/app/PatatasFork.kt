package gr.patatasmc.app

/**
 * Patatas Java ARM / Patatas Leaf integration seam (2026-12-29).
 *
 * TODAY both repos are blank = DISABLED: the app downloads stock
 * AngelAuraMC Android OpenJDK and stock Leaf from dl.leafmc.one.
 * No Patatas Java tarball / Patatas Leaf release jar exists yet to
 * point at, so claiming otherwise in UI/logs would be false.
 *
 * To enable once CI publishes verified releases: set the GitHub
 * "owner/repo" below. Java expects a release tag "jre<version>"
 * (e.g. jre21) with an *arm64*.tar.xz asset; Leaf expects the
 * latest release to carry a *<mcVersion>*.jar asset. Both require
 * a sha256 digest from the GitHub API; any failure falls back to
 * the stock upstream source, and a cached stock runtime/jar is
 * NOT reused once a fork source is enabled (marker source check
 * in Installer), so enabling this cannot silently keep old bits.
 */
object PatatasFork {
    const val JAVA_REPO = ""
    const val LEAF_REPO = ""
    val javaEnabled: Boolean get() = JAVA_REPO.isNotBlank()
    val leafEnabled: Boolean get() = LEAF_REPO.isNotBlank()
}
