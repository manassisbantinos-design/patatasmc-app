package gr.patatasmc.app

/**
 * Patatas Java ARM / Patatas Leaf integration (wired 2026-12-29).
 *
 * Download source: the Patatas GitHub repos below are tried FIRST
 * (Java release tag "jre<version>" with an *arm64*.tar.xz asset,
 * Leaf latest release with a *<mcVersion>*.jar asset, both sha256
 * verified from the GitHub API). Stock AngelAuraMC OpenJDK /
 * dl.leafmc.one Leaf are fallback only, and a cached stock
 * runtime/jar is NOT reused once the fork source is enabled
 * (marker source check in Installer).
 *
 * Until those repos publish releases (owner approval pending --
 * CI artifacts need auth and expire, so the app cannot download
 * them), the verified CI builds downloaded 2026-12-29 are bundled
 * in this APK's assets and preferred for Java 25 / Leaf 26.1.2:
 *  - patatas-java CI #42 artifact, jre25 aarch64 bionic tar.xz
 *  - patatas-leaf CI #54 artifact, leaf-paperclip 26.1.2 jar
 * Pinned sha256 below; Installer verifies before use and falls
 * back to the download path on any mismatch. Bundled binaries are
 * gitignored (app/src/main/assets/patatas/) so they are never
 * pushed to the public repo by accident.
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

    const val BUNDLED_LEAF_MC = "26.1.2"
    const val BUNDLED_LEAF_ASSET = "patatas/patatas-leaf-26.1.2.jar"
    const val BUNDLED_LEAF_NAME = "patatas-leaf-26.1.2.jar"
    const val BUNDLED_LEAF_SIZE = 83773196L
    const val BUNDLED_LEAF_SHA256 =
        "99b6ff5ccb1abc07710edec4e35d48b45dd3b334a6a6dca88315b2542956173a"
}
