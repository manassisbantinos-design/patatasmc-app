package gr.patatasmc.app

import android.os.Build
import java.io.File

/**
 * ARMv8 feature detection for the JVM flags.
 *
 * Reads the aarch64 "Features" line from /proc/cpuinfo (the same
 * source HotSpot itself uses) and maps it to the instructions this
 * phone actually has: NEON (asimd), SVE/SVE2, CRC32, AES, SHA1/2,
 * dot-product (asimddp), FP16 (fphp/asimdhp), LSE atomics, PMULL.
 *
 * HotSpot already auto-detects most of this; the flags below only
 * pin the detected set explicitly, and ONLY when the feature is
 * present -- forcing e.g. UseSVE on a phone without SVE (most
 * phones, incl. the test Honor) would at best be ignored and at
 * worst stop the JVM starting. There are deliberately NO x86
 * flags here (no UseAVX/UseSSE/etc.): this is ARM, AVX does not
 * exist on it, and an x86 flag would be an unrecognized VM option.
 *
 * Flag validation (phone failure 2026-12-24, JDK 25 Android):
 * "Unrecognized VM option 'UseNeon'" -- UseNeon was REMOVED from
 * HotSpot (JDK 23; NEON is mandatory on aarch64 and CRC32 now
 * uses the CRC32/PMULL paths), so it must never be passed again.
 * Auditing the rest found two more boot-killers waiting behind it:
 * UseBase64Intrinsics is misspelled (real flag: UseBASE64Intrinsics)
 * and the AES/SHA/CRC32C/Adler32/vectorized-mismatch intrinsic
 * flags are DIAGNOSTIC flags -- without -XX:+UnlockDiagnosticVMOptions
 * first, the JVM exits with an error for each of them.
 * So only ARCH *product* flags from globals_aarch64.hpp are forced
 * now: UseSIMDForMemoryOps/UseCRC32/UseLSE (bool) and UseSVE
 * (uint range 0..2), plus UseAES (common product flag, see below).
 * Everything else (NEON, SHA, CRC32C, Base64, Adler32, FMA, PMULL,
 * dotprod, FP16) is auto-detected and enabled by HotSpot itself
 * from the CPU features -- forcing it bought nothing and risked
 * the whole boot.
 *
 * UseAES vs UseAESIntrinsics (do not confuse them): UseAES is a
 * product flag (default true, verified on Temurin 17 and 25) and
 * HotSpot still checks the hardware before using AES instructions,
 * so pinning it when cpuinfo reports AES is safe. UseAESIntrinsics
 * is a DIAGNOSTIC flag: without -XX:+UnlockDiagnosticVMOptions
 * before it the JVM exits at boot (verified locally on 17 and
 * 25), and unlocking diagnostic options in production to force
 * what HotSpot already enables automatically is pure risk. It
 * must never be passed; the filter below blocks *Intrinsics.
 */
object ArmFeatures {

    data class Features(
        val raw: Set<String>,
        val neon: Boolean,
        val sve: Boolean,
        val sve2: Boolean,
        val crc32: Boolean,
        val aes: Boolean,
        val sha1: Boolean,
        val sha2: Boolean,
        val sha512: Boolean,
        val dotProd: Boolean,
        val fp16: Boolean,
        val atomics: Boolean,
        val pmull: Boolean
    ) {
        /** Short human list for UI/console, e.g.
         *  "ARMv8: NEON CRC32 AES SHA2 dotprod FP16 LSE". */
        fun summary(): String {
            val parts = mutableListOf<String>()
            if (neon) parts += "NEON"
            if (sve2) parts += "SVE2" else if (sve) parts += "SVE"
            if (crc32) parts += "CRC32"
            if (aes) parts += "AES"
            if (sha2) parts += "SHA2" else if (sha1) parts += "SHA1"
            if (sha512) parts += "SHA512"
            if (dotProd) parts += "dotprod"
            if (fp16) parts += "FP16"
            if (atomics) parts += "LSE-atomics"
            if (pmull) parts += "PMULL"
            return if (parts.isEmpty())
                "ARMv8: baseline only (cpuinfo features unreadable)"
            else "ARMv8: " + parts.joinToString(" ")
        }
    }

    @Volatile private var cached: Features? = null

    fun detect(): Features {
        cached?.let { return it }
        val raw = mutableSetOf<String>()
        try {
            File("/proc/cpuinfo").readLines()
                .filter { it.startsWith("Features", ignoreCase = true) }
                .forEach { line ->
                    line.substringAfter(':').trim()
                        .split(Regex("\\s+"))
                        .filter { it.isNotBlank() }
                        .forEach { raw += it.lowercase() }
                }
        } catch (_: Exception) {}
        val features = Features(
            raw = raw,
            neon = "asimd" in raw,
            sve = "sve" in raw,
            sve2 = "sve2" in raw,
            crc32 = "crc32" in raw,
            aes = "aes" in raw,
            sha1 = "sha1" in raw,
            sha2 = "sha2" in raw,
            sha512 = "sha512" in raw,
            dotProd = "asimddp" in raw,
            fp16 = "fphp" in raw || "asimdhp" in raw,
            atomics = "atomics" in raw,
            pmull = "pmull" in raw
        )
        cached = features
        return features
    }

    /**
     * JVM flags for exactly the detected features. Empty when
     * cpuinfo is unreadable (HotSpot auto-detection then decides,
     * which is the safe default).
     *
     * ONLY validated product flags (present in JDK 21 and 25):
     * UseSIMDForMemoryOps, UseCRC32, UseLSE, UseSVE
     * (globals_aarch64.hpp) and UseAES (common globals, product,
     * hardware-checked by HotSpot itself). Deliberately NOT passed:
     * - UseNeon: removed from HotSpot, unrecognized on JDK 25
     *   (the 2026-12-24 phone boot failure, exit 1 on all routes).
     * - UseAESIntrinsics and the SHA1/SHA256/SHA512/CRC32C/
     *   Adler32/vectorized-mismatch intrinsics: diagnostic flags,
     *   fatal without UnlockDiagnosticVMOptions, and HotSpot
     *   already enables them when the CPU supports them. UseAES
     *   (product) is the safe way to pin AES; the intrinsics
     *   flag is not.
     * - UseBASE64Intrinsics / UseFMA / UseCryptoPmullForCRC32:
     *   product flags, but likewise auto-enabled/tuned by HotSpot
     *   per CPU model; forcing them adds version risk, no gain.
     * - Dotprod/FP16/PMULL: no flag of their own to force; used
     *   through NEON/SVE vectorisation and crypto intrinsics.
     * [javaVersion] is kept for future version-gated flags; the
     * current set needs no gating (all present in 21 and 25).
     */
    fun jvmFlags(javaVersion: Int): List<String> {
        // UseLSE/UseSVE/UseCRC32/UseSIMDForMemoryOps are aarch64
        // HotSpot flags; on ARM32 they are unrecognized VM options
        // and kill the boot. ARM32 cpuinfo also has a Features
        // line (neon etc.), so this guard must come first.
        if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) {
            return emptyList()
        }
        val f = detect()
        if (f.raw.isEmpty()) return emptyList()
        val flags = mutableListOf<String>()
        if (f.neon) flags += "-XX:+UseSIMDForMemoryOps"
        // Product flag, default true, and HotSpot re-checks the
        // hardware before emitting AES instructions -- pinning it
        // only when cpuinfo reports AES keeps the detected-set
        // rule and can never force AES onto a CPU without it.
        // (NOT UseAESIntrinsics: diagnostic, boot-fatal, see top.)
        if (f.aes) flags += "-XX:+UseAES"
        if (f.crc32) flags += "-XX:+UseCRC32"
        if (f.atomics) flags += "-XX:+UseLSE"
        // UseSVE is uint (0=off, 1=SVE, 2=SVE2) on current HotSpot.
        // Only ever set when the silicon reports SVE -- most phones
        // do not, and they must not get this flag at all.
        if (f.sve2) flags += "-XX:UseSVE=2"
        else if (f.sve) flags += "-XX:UseSVE=1"
        // Belt and braces: no x86 SIMD flag, and no removed or
        // diagnostic intrinsic flag, may ever reach the JVM.
        return flags.filterNot {
            it.contains("AVX", ignoreCase = true) ||
                it.contains("SSE", ignoreCase = true) ||
                it.contains("UseNeon", ignoreCase = true) ||
                it.contains("Intrinsics", ignoreCase = true)
        }
    }
}
