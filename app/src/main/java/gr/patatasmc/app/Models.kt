package gr.patatasmc.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File
import java.security.SecureRandom
import kotlin.math.max
import kotlin.math.min

enum class Engine(val label: String) {
    LEAF("Leaf — fast, plugins (recommended)"),
    FABRIC("Fabric — mods & modpacks, light"),
    NEOFORGE("NeoForge — mods & modpacks, heavier"),
    PUMPKIN("Pumpkin — Rust, very light, experimental")
}

data class ServerConfig(
    val name: String = "PatatasMC",
    val engine: Engine = Engine.LEAF,
    val mcVersion: String = "26.3",
    val javaVersion: Int = 25,
    val ramMb: Int = 2048,
    val cores: Int = 4,
    val bedrock: Boolean = true,
    val tunnel: Boolean = true,
    val cracked: Boolean = false,
    val whitelist: Boolean = false,
    val autoRestart: Boolean = true,
    val plugins: Set<String> = emptySet(),
    val mods: Set<String> = emptySet(),
    val voiceChat: Boolean = false,
    val squaremap: Boolean = false,
    val webDashboard: Boolean = false,
    /** 0 = off. Otherwise stop (sleep) after this many empty minutes;
     *  a join attempt on the address wakes the server again. */
    val autoSleepMinutes: Int = 0,
    /** Port-forwarding mode: no Playit tunnel; friends join via the
     *  router's public IP after forwarding 25565 TCP / 19132 UDP+TCP to
     *  this phone's LAN IP (Advanced shows the exact steps + UPnP). */
    val portForward: Boolean = false,
    /** Render/view distance in chunks (server.properties view-distance).
     *  Advanced slider, 2..32; phone default 6. */
    val viewDistance: Int = 6,
    /** Simulation distance in chunks (simulation-distance): how far
     *  mobs/redstone/farms tick. Advanced slider, 2..32; default 3.
     *  Above view-distance it does nothing extra -- only costs CPU. */
    val simulationDistance: Int = 3,
    /** Chunky pre-generation radius in BLOCKS around spawn (0,0). */
    val chunkyRadius: Int = 1500,
    // --- Boosts (Advanced toggles, Leaf/Paper configs; all phone-safe
    // defaults, each can be turned off). Applied on every start. ---
    /** Watch TPS; low TPS lowers view-distance for next start. */
    val boostAutoTpsView: Boolean = true,
    /** Entity activation/tracking/merge/armor-stand tuning. */
    val boostEntities: Boolean = true,
    /** Alternate Current redstone engine (faster dust; technical
     *  circuits may behave slightly differently). */
    val boostRedstone: Boolean = true,
    /** Hopper cooldown + no move-event + slower hopper checks. */
    val boostHoppers: Boolean = true,
    /** Inactive villagers stop ticking + smaller activation range. */
    val boostVillagers: Boolean = true,
    /** Anti-xray OFF = faster chunk send (default). Uncheck to turn
     *  Paper anti-xray ON (ore protection, costs CPU/bandwidth). */
    val boostAntiXrayOff: Boolean = true,
    /** Cached explosion lookups + TNT-per-tick cap. */
    val boostExplosions: Boolean = true,
    /** Gentler autosave, async chunk writes/lighting where Leaf has it. */
    val boostAutosaveLighting: Boolean = true,
    /** network-compression-threshold 128 (vs vanilla 256). */
    val boostNetworkCompression: Boolean = true,
    /** FerriteCore mod (less RAM). Fabric/NeoForge ONLY -- it is a
     *  mod, not a plugin, so Leaf/Pumpkin ignore this toggle.
     *  Default ON; installed from Modrinth (slug ferrite-core,
     *  sha512) matched to loader + Minecraft version on start.
     *  If no build exists for the chosen version it is skipped
     *  with a console note, never a boot failure. */
    val boostFerriteCore: Boolean = true,
    /** Lithium mod (general tick/AI/physics optimisation).
     *  Fabric/NeoForge ONLY -- a mod, not a plugin, so Leaf/Pumpkin
     *  ignore it. Default ON; Modrinth slug lithium, sha512,
     *  matched to loader + Minecraft version on start; no build
     *  for the version = skipped with a console note. */
    val boostLithium: Boolean = true,
    /** Krypton mod (networking stack optimisation). Fabric ONLY --
     *  Modrinth has no NeoForge build (checked 2026-12-25), and
     *  Leaf/Pumpkin ignore it. Default ON; slug krypton, sha512,
     *  matched to Minecraft version; no build = skipped. */
    val boostKrypton: Boolean = true,
    /** Fast Noise mod (faster vanilla worldgen/chunk generation).
     *  Fabric/NeoForge ONLY -- server-required mod, not a Leaf
     *  plugin (verified Modrinth 2027-01-01: slug zfastnoise,
     *  Fabric builds to 26.3, but NeoForge builds stop at 26.2
     *  -- newest NeoForge build 1.0.40+26.2, none for 26.3, and
     *  no 26.4.1 build on any loader = skipped with a console
     *  note there, old jar parked by the 0.3.16 rule).
     *  Particle Core / Enhanced Block Entities from the same
     *  reel are client-only (server unsupported), so they are
     *  NOT installed on the server. Default ON. */
    val boostFastNoise: Boolean = true,
    /** False in Easy: never delete Advanced's managed plugin jars. */
    val managePlugins: Boolean = true
)

data class LeafVersion(val id: String, val javaMinimum: Int, val supported: Boolean)

data class DeviceInfo(
    val totalRamMb: Long,
    val availRamMb: Long,
    val cores: Int,
    val abi: String,
    val androidRelease: String
) {
    /**
     * Recommended server heap: free RAM minus a 512 MB cushion for Android
     * itself (plus JVM/Geyser overhead outside the heap). On the test phone
     * (3673 MB usable, 1597 MB free) this is 1024 MB. Going above it is
     * allowed, but warned about: Android may kill the server (out of memory).
     */
    /** 32-bit OS: JVM address space caps usable heap ~1.5 GB. */
    val heapCapMb: Int get() = if (abi == "armeabi-v7a") 1536 else 8192

    val recommendedServerRamMb: Int
        get() {
            val reserve = max(1024L, totalRamMb / 4)
            val byTotal = totalRamMb - reserve
            val byAvail = availRamMb - 512L
            val cap = min(byTotal, max(byAvail, 1024L))
            return (cap / 256 * 256).toInt().coerceIn(512, heapCapMb)
        }

    /**
     * Slider maximum: ALL currently free RAM, exactly as reported by
     * Android (availMem) — max-max, no rounding down to 256 MB steps and
     * no hidden reserve. On the test phone (1597 MB free) the slider max
     * is 1597 MB. This is deliberately not a safety cap: the user may
     * choose it and the UI warns (see [ramWarning]) instead of blocking.
     */
    val maxServerRamMb: Int
        get() = availRamMb.toInt().coerceIn(1, heapCapMb)

    /**
     * Easy mode automatic heap: 75% of currently free (maximum) RAM,
     * no slider for kids. Test phone 1597 MB free -> 1197 MB.
     * The remaining 25% stays for Android/JVM overhead. Never floored
     * up to the slider minimum: at 600 MB free the old floor gave a
     * 512 MB heap (85% of free, 88 MB left for Android + JVM native
     * memory) and at 400 MB free it gave ALL 400 MB, so Android's
     * low-memory killer took the server (or the UI) instead of the
     * heap simply being small. A small heap that starts beats a
     * big promise the phone cannot keep; Advanced keeps the slider.
     */
    val easyServerRamMb: Int
        get() = (availRamMb * 3 / 4).toInt().coerceIn(1, heapCapMb)

    /**
     * Easy mode automatic cores: all but one core (8 -> 7, 4 -> 3).
     * One core stays for Android/UI/tunnel so the phone remains
     * responsive; the server gets the rest (user request 2026-12-24,
     * was 75% = 6/8).
     */
    val easyCores: Int
        get() = (cores - 1).coerceIn(1, cores.coerceAtLeast(1))

    /** Slider minimum: normally 512 MB, lower only if free RAM is below that. */
    val minServerRamMb: Int
        get() = min(512, maxServerRamMb)

    /** Plain-language warning when the chosen heap exceeds the recommendation. */
    fun ramWarning(ramMb: Int): String? = when {
        ramMb <= recommendedServerRamMb -> null
        ramMb <= availRamMb ->
            "⚠ Above recommended ${recommendedServerRamMb} MB: this uses " +
                (if (ramMb >= availRamMb) "ALL " else "almost all ") +
                "free RAM (${availRamMb} MB). High chance Android kills the server " +
                "(out of memory), especially with plugins/Bedrock. " +
                "Recommended: ${recommendedServerRamMb} MB or less."
        else ->
            "⚠ ${ramMb} MB is more than the ${availRamMb} MB free right now: " +
                "very high chance of out of memory / Android killing the server. " +
                "Recommended: ${recommendedServerRamMb} MB or less."
    }

    val systemUsedMb: Long get() = (totalRamMb - availRamMb).coerceAtLeast(0)

    /**
     * Marketed/physical RAM class in GB. Android's totalMem (and
     * /proc/meminfo MemTotal) is USABLE RAM only: the kernel, GPU,
     * modem and other hardware carve-outs reserve the rest before
     * Android ever sees it. So a "4 GB" phone reports e.g. 3673 MB
     * usable -- nothing is missing or stolen, ~400 MB is reserved
     * for hardware/Android and can never be given to the server.
     * Rounded up to the next whole GB class (3673 MB -> 4 GB,
     * ~5.5 GB usable -> 6 GB, ~7.4 GB usable -> 8 GB).
     */
    val physicalRamGb: Long
        get() = ((totalRamMb + 1023) / 1024).coerceAtLeast(1)

    /** "3673 MB usable of 4 GB physical (rest reserved by
     *  Android/kernel/GPU)" -- explains the 3673-vs-4GB question
     *  right where the number is shown. */
    fun ramTotalText(): String =
        "RAM ${totalRamMb} MB usable of ${physicalRamGb} GB physical " +
            "(rest reserved by Android/kernel/GPU)"

    fun summary(): String =
        "$abi · Android $androidRelease · $cores cores · " +
            ArmFeatures.detect().summary() + " · " +
            "${ramTotalText()}, ${systemUsedMb} MB used by system, " +
            "${availRamMb} MB free · server recommended ${recommendedServerRamMb} MB, " +
            "slider max ${maxServerRamMb} MB"

    companion object {
        fun read(context: Context): DeviceInfo {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            return DeviceInfo(
                totalRamMb = info.totalMem / (1024 * 1024),
                availRamMb = info.availMem / (1024 * 1024),
                cores = Runtime.getRuntime().availableProcessors(),
                abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
                androidRelease = Build.VERSION.RELEASE ?: "?"
            )
        }
    }
}

/**
 * Everything persistent lives under filesDir/patatasmc: world, plugins
 * + their data, server files, downloaded Java/server/Pumpkin caches,
 * backups and the Playit secret. Android keeps filesDir (and prefs)
 * when a new APK version is installed OVER the old one -- same package
 * name + same signing key -- so updates never wipe the world or force
 * re-downloads. Uninstalling or "Clear storage" does delete it; that
 * is why updates must be installed over, never uninstall-first.
 * Nothing persistent goes in cacheDir (Android may purge it).
 */
object Paths {
    fun root(context: Context): File = File(context.filesDir, "patatasmc").apply { mkdirs() }
    fun serverDir(context: Context): File = File(root(context), "server").apply { mkdirs() }
    fun pluginsDir(context: Context): File = File(serverDir(context), "plugins").apply { mkdirs() }
    fun modsDir(context: Context): File = File(serverDir(context), "mods").apply { mkdirs() }
    fun runtimeDir(context: Context, javaVersion: Int): File =
        File(root(context), "jre$javaVersion").apply { mkdirs() }
    fun binDir(context: Context): File = File(root(context), "bin").apply { mkdirs() }
    fun downloadsDir(context: Context): File = File(root(context), "downloads").apply { mkdirs() }

    /** Patatas OpenJDK boost: AppCDS dynamic archive cache. Lives in
     *  filesDir (not cacheDir) so Android does not purge it between
     *  starts; keyed by engine + Minecraft/Java version + server jar
     *  identity, so a version change never reuses a stale archive. */
    fun cdsDir(context: Context): File = File(root(context), "cds").apply { mkdirs() }

    /** App-private temp dir. Android has no /tmp, but the JVM defaults
     *  java.io.tmpdir to /tmp (ImageIO/Geyser temp files died with
     *  NoSuchFileException: /tmp on the test phone). Every JVM route
     *  gets -Djava.io.tmpdir pointing here; TMPDIR env matches. */
    fun tmpDir(context: Context): File = File(root(context), "tmp").apply { mkdirs() }

    /** Launcher packaged in jniLibs, extracted to nativeLibraryDir: the one
     *  app location Android keeps executable under W^X. Null if absent. */
    fun bundledNative(context: Context, name: String): File? =
        File(context.applicationInfo.nativeLibraryDir, name).takeIf { it.exists() }
}

object Prefs {
    private const val NAME = "patatasmc"

    fun load(context: Context): ServerConfig {
        val p = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        return ServerConfig(
            name = p.getString("name", "PatatasMC") ?: "PatatasMC",
            engine = runCatching { Engine.valueOf(p.getString("engine", "LEAF")!!) }
                .getOrDefault(Engine.LEAF),
            mcVersion = p.getString("mcVersion", "26.3") ?: "26.3",
            javaVersion = p.getInt("javaVersion", 25),
            ramMb = p.getInt("ramMb", 2048),
            cores = p.getInt("cores", 4),
            bedrock = p.getBoolean("bedrock", true),
            tunnel = p.getBoolean("tunnel", true),
            cracked = p.getBoolean("cracked", false),
            whitelist = p.getBoolean("whitelist", false),
            autoRestart = p.getBoolean("autoRestart", true),
            // Slug migration (2027-01-01): curated "vault"/"authme"
            // never existed on Modrinth (404, could never install);
            // the real projects are vaultunlocked/authmereloaded.
            // Map old saved selections so the dialog tick and the
            // installer agree; next save persists the new slugs.
            plugins = (p.getStringSet("plugins", emptySet())
                ?: emptySet()).map {
                when (it) {
                    "vault" -> "vaultunlocked"
                    "authme" -> "authmereloaded"
                    else -> it
                }
            }.toSet(),
            mods = p.getStringSet("mods", emptySet()) ?: emptySet(),
            voiceChat = p.getBoolean("voiceChat", false),
            squaremap = p.getBoolean("squaremap", false),
            webDashboard = p.getBoolean("webDashboard", false),
            autoSleepMinutes = p.getInt("autoSleepMinutes", 0),
            portForward = p.getBoolean("portForward", false),
            viewDistance = p.getInt("viewDistance", 6).coerceIn(2, 32),
            simulationDistance = p.getInt("simulationDistance", 3).coerceIn(2, 32),
            chunkyRadius = p.getInt("chunkyRadius", 1500).coerceIn(100, 5000),
            boostAutoTpsView = p.getBoolean("boostAutoTpsView", true),
            boostEntities = p.getBoolean("boostEntities", true),
            boostRedstone = p.getBoolean("boostRedstone", true),
            boostHoppers = p.getBoolean("boostHoppers", true),
            boostVillagers = p.getBoolean("boostVillagers", true),
            boostAntiXrayOff = p.getBoolean("boostAntiXrayOff", true),
            boostExplosions = p.getBoolean("boostExplosions", true),
            boostAutosaveLighting = p.getBoolean("boostAutosaveLighting", true),
            boostNetworkCompression = p.getBoolean("boostNetworkCompression", true),
            boostFerriteCore = p.getBoolean("boostFerriteCore", true),
            boostLithium = p.getBoolean("boostLithium", true),
            boostKrypton = p.getBoolean("boostKrypton", true),
            boostFastNoise = p.getBoolean("boostFastNoise", true),
            // Derived from the saved mode, never stored itself:
            // Easy must never delete Advanced's managed jars.
            // The in-memory Easy config already sets this false,
            // but a service start without that one-shot override
            // (process death between Play and service start)
            // fell back to this load() and got the default true,
            // so cleanupDeselected could delete managed plugin
            // jars Easy was supposed to protect. Default matches
            // MainActivity: fresh installs start in Easy.
            managePlugins = !p.getBoolean("easyMode", true)
        )
    }

    /** True once the user picks a version themselves in the spinner.
     *  Until then an old/unsupported saved version is migrated to the
     *  latest supported Leaf on open (default = latest); an explicit
     *  pick is always respected, even an older version. */
    fun mcVersionExplicit(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getBoolean("mcVersionExplicit", false)

    /** True if a Minecraft version was ever saved on this phone.
     *  A saved version is kept on re-entry even if upstream now
     *  marks it unsupported -- silently migrating it would force a
     *  new server/plugin download and upgrade the saved world.
     *  Latest-supported is only the fresh-install default. */
    fun hasSavedMcVersion(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .contains("mcVersion")

    fun saveMcVersionExplicit(context: Context, version: String, javaVersion: Int) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString("mcVersion", version)
            .putInt("javaVersion", javaVersion)
            .putBoolean("mcVersionExplicit", true)
            .apply()
    }

    fun savePlugins(context: Context, plugins: Set<String>) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putStringSet("plugins", plugins.toSet()).apply()
    }

    fun save(context: Context, c: ServerConfig) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString("name", c.name)
            .putString("engine", c.engine.name)
            .putString("mcVersion", c.mcVersion)
            .putInt("javaVersion", c.javaVersion)
            .putInt("ramMb", c.ramMb)
            .putInt("cores", c.cores)
            .putBoolean("bedrock", c.bedrock)
            .putBoolean("tunnel", c.tunnel)
            .putBoolean("cracked", c.cracked)
            .putBoolean("whitelist", c.whitelist)
            .putBoolean("autoRestart", c.autoRestart)
            .putStringSet("plugins", c.plugins.toSet())
            .putStringSet("mods", c.mods.toSet())
            .putBoolean("voiceChat", c.voiceChat)
            .putBoolean("squaremap", c.squaremap)
            .putBoolean("webDashboard", c.webDashboard)
            .putInt("autoSleepMinutes", c.autoSleepMinutes)
            .putBoolean("portForward", c.portForward)
            .putInt("viewDistance", c.viewDistance.coerceIn(2, 32))
            .putInt("simulationDistance", c.simulationDistance.coerceIn(2, 32))
            .putInt("chunkyRadius", c.chunkyRadius.coerceIn(100, 5000))
            .putBoolean("boostAutoTpsView", c.boostAutoTpsView)
            .putBoolean("boostEntities", c.boostEntities)
            .putBoolean("boostRedstone", c.boostRedstone)
            .putBoolean("boostHoppers", c.boostHoppers)
            .putBoolean("boostVillagers", c.boostVillagers)
            .putBoolean("boostAntiXrayOff", c.boostAntiXrayOff)
            .putBoolean("boostExplosions", c.boostExplosions)
            .putBoolean("boostAutosaveLighting", c.boostAutosaveLighting)
            .putBoolean("boostNetworkCompression", c.boostNetworkCompression)
            .putBoolean("boostFerriteCore", c.boostFerriteCore)
            .putBoolean("boostLithium", c.boostLithium)
            .putBoolean("boostKrypton", c.boostKrypton)
            .putBoolean("boostFastNoise", c.boostFastNoise)
            .apply()
    }

    /** Last public Playit tunnel address seen from the agent IPC/log.
     *  Stored so Running/Copy show the public address immediately on
     *  later starts instead of falling back to the LAN address while
     *  the agent reconnects. The Playit secret itself is never stored
     *  here -- only the public address friends join with. */
    fun playitAddress(context: Context): String? =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString("playitAddress", null)?.takeIf { it.isNotBlank() }

    fun savePlayitAddress(context: Context, address: String) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString("playitAddress", address)
            .putBoolean("playitClaimed", true)
            .apply()
    }

    fun playitBedrockAddress(context: Context): String? =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString("playitBedrockAddress", null)?.takeIf { it.isNotBlank() }

    fun playitVoiceAddress(context: Context): String? =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString("playitVoiceAddress", null)?.takeIf { it.isNotBlank() }

    /** Per-port tunnel addresses from IPC. Null clears that port
     *  (tunnel deleted/disabled in dashboard = stale address). */
    fun savePlayitPortAddresses(
        context: Context, java: String?, bedrock: String?, voice: String?
    ) {
        val e = context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
        if (java == null) e.remove("playitAddress")
        else e.putString("playitAddress", java)
        if (bedrock == null) e.remove("playitBedrockAddress")
        else e.putString("playitBedrockAddress", bedrock)
        if (voice == null) e.remove("playitVoiceAddress")
        else e.putString("playitVoiceAddress", voice)
        e.putBoolean("playitClaimed", true).apply()
    }

    fun playitClaimed(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getBoolean("playitClaimed", false)

    fun savePlayitClaimed(context: Context, claimed: Boolean) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("playitClaimed", claimed)
            .apply()
    }

    fun saveMods(context: Context, mods: Set<String>) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putStringSet("mods", mods.toSet()).apply()
    }

    /** Random local web-dashboard token, generated once. LAN only;
     *  the token stops other devices on the Wi-Fi opening it. */
    fun dashboardToken(context: Context): String {
        val p = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        p.getString("dashboardToken", null)?.takeIf { it.isNotBlank() }?.let { return it }
        // SecureRandom, not Kotlin's default Random: this token is
        // the only thing keeping other Wi-Fi devices out of the
        // dashboard, and a 48-bit-seed PRNG token is guessable.
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val rng = SecureRandom()
        val token = (1..24).map { alphabet[rng.nextInt(alphabet.length)] }
            .joinToString("")
        p.edit().putString("dashboardToken", token).apply()
        return token
    }

    fun eulaAccepted(context: Context): Boolean =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean("eula", false)

    fun setEulaAccepted(context: Context) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("eula", true).apply()
    }
}

/**
 * Native ARM64 (ARMv8) tuning. Both engines run native ARM64 code only:
 * Leaf on an Android (bionic) OpenJDK ARM64 build, Pumpkin as its official
 * aarch64-android Rust binary. No x86 emulation anywhere.
 *
 * Why not GraalVM / Amazon Corretto, which the Honor Termux server used?
 * Their ARM64 builds target Linux glibc (Corretto) / Linux glibc (GraalVM),
 * not Android bionic, so they only run inside a proot/Termux Linux userland,
 * not directly from an Android app. See docs/ARM64.md.
 */
object Arm64Tuning {

    /** GC choice, test logic: G1 below 8 GB heap (the phone path --
     *  lower CPU/memory overhead, string deduplication, proven on the
     *  test phone); generational ZGC only at 8 GB+ heap where its
     *  concurrent pauses win and the phone can afford its threads.
     *  ZGC on a 1-2 GB phone heap would steal tick CPU and RAM. */
    fun gcName(ramMb: Int): String = if (ramMb >= 8192) "ZGC" else "G1GC"

    /**
     * JVM flags scaled by heap and cores. Aikar-style G1 tuning adapted
     * for phones (also below 2 GB, with a smaller region size -- the
     * test phone runs ~1.2 GB Easy heap and previously got no Aikar
     * sizing at all). AlwaysPreTouch is avoided (it would force the
     * whole heap resident and fight Android's LMK), GC/JIT thread
     * counts follow the core slider but are capped so a big.LITTLE
     * phone is not oversubscribed, and HotSpot's aarch64 NEON/CRC32/AES
     * intrinsics stay auto-detected (ARMv8 baseline; forcing flags the
     * Android build might not know -- e.g. removed UseNeon -- stops
     * the JVM starting; see ArmFeatures).
     */
    fun jvmFlags(
        ramMb: Int, cores: Int, javaVersion: Int = 21,
        is32Bit: Boolean = false
    ): List<String> {
        // Thread caps for a phone: GC/JIT/ForkJoin/Netty pools sized
        // from the core slider but kept small -- every extra thread
        // fights the main tick thread for the big cores and heats
        // the SoC. 6 cores -> GC 2, JIT 3, ForkJoin 3, Netty 2.
        val gcThreads = (cores / 3).coerceIn(1, 3)
        val jitThreads = (cores / 2).coerceIn(2, 3)
        val forkJoin = (cores / 2).coerceIn(1, 4)
        // Dynamic heap: Xms LOW, Xmx = the slider value (which may
        // be ALL free RAM, max-max). The heap only grows towards
        // Xmx as the world/plugins actually need it, so Android is
        // not forced to keep the maximum resident from boot, and
        // G1 can hand memory back when idle. OOM risk above the
        // recommended value is warned about in the UI, not blocked.
        // Never Xms > Xmx: with <128 MB free, Easy/slider ramMb
        // can be below the 128 floor and the JVM refuses to start.
        val xmsMb = (ramMb / 4).coerceIn(128, 384).coerceAtMost(ramMb)
        val flags = mutableListOf(
            "-Xms${xmsMb}M",
            "-Xmx${ramMb}M",
            "-XX:ActiveProcessorCount=$cores",
            "-XX:CICompilerCount=$jitThreads",
            "-Djava.util.concurrent.ForkJoinPool.common.parallelism=$forkJoin",
            "-Djdk.virtualThreadScheduler.parallelism=$forkJoin",
            "-Dio.netty.eventLoopThreads=2",
            // RAM compression: 32-bit compressed oops (heap is
            // always far below the 32 GB limit on a phone) shrink
            // every object reference in the heap. Class pointers /
            // object headers are version-gated just below. On a
            // 32-bit JVM references are already 32-bit and the
            // compressed-oops/class-pointer/compact-header flags
            // are LP64-only: passing them can kill the boot, so
            // they are only added on ARM64 (see below).
            "-XX:+TieredCompilation",
            "-XX:+DisableExplicitGC",
            "-XX:+PerfDisableSharedMem",
            "-Djdk.nio.maxCachedBufferSize=262144",
            "-Dfile.encoding=UTF-8"
        )
        // Compact Object Headers (JEP 519): object header 12 -> 8
        // bytes with compressed oops, a real heap saving on a
        // phone full of small Minecraft objects. Product flag in
        // JDK 25 ONLY (verified on Temurin 25 locally); it does
        // not exist on Java 21 and an unrecognized VM option
        // kills the JVM at boot (verified: exit 1 on JDK 17), so
        // it must stay gated on the actual runtime version --
        // javaVersion here is the version Installer.ensureJava
        // installed, not a guess. On 25, UseCompressedClassPointers
        // is deprecated (warning in the log every boot) and
        // already default/implied, so it is only passed below 25.
        if (!is32Bit) {
            flags += "-XX:+UseCompressedOops"
            if (javaVersion >= 25) {
                flags += "-XX:+UseCompactObjectHeaders"
            } else {
                flags += "-XX:+UseCompressedClassPointers"
            }
        }
        // Deliberately NOT set: -XX:ContendedPaddingWidth=64.
        // Default is 128 (verified PrintFlagsFinal). The flag
        // only pads @Contended fields, which in practice means a
        // handful of JDK-internal counters (ForkJoinPool,
        // LongAdder/Striped64, ThreadLocalRandom) -- Leaf/plugin
        // code cannot use @Contended without -XX:-RestrictContended.
        // 64 would save a few KB total but risks false sharing
        // on ARM cores with 128-byte effective lines / adjacent-
        // line prefetch, exactly on the hot counters the tick
        // thread shares with GC/async pools. No measurement says
        // otherwise, so the HotSpot default stands.
        // ZGC exists only on x86_64/aarch64 HotSpot; ARM32 = G1.
        if (!is32Bit && ramMb >= 8192) {
            flags += "-XX:+UseZGC"
            // Generational is the only/default mode from Java 23; the
            // flag only exists (and is needed) on Java 21/22.
            if (javaVersion < 23) flags += "-XX:+ZGenerational"
            flags += "-XX:ConcGCThreads=$gcThreads"
        } else {
            flags += listOf(
                "-XX:+UseG1GC",
                "-XX:+UnlockExperimentalVMOptions",
                "-XX:MaxGCPauseMillis=100",
                "-XX:ParallelGCThreads=$gcThreads",
                "-XX:ConcGCThreads=${(gcThreads / 2).coerceAtLeast(1)}",
                "-XX:+ParallelRefProcEnabled",
                // Patatas OpenJDK boost (validated on a real JVM,
                // product flags in JDK 17/21/25): conditional card
                // marking cuts G1 card-table work on larger heaps;
                // periodic GC every 2 min while idle hands unused
                // heap back to Android instead of holding it resident
                // on a 4 GB phone. No diagnostic/intrinsic flags.
                // G1PeriodicGCInterval stays 120000, NOT 15000:
                // a periodic GC every 15 s is a wakeup + concurrent
                // cycle four times a minute on a battery/thermal-
                // limited phone, competing with the tick thread
                // and defeating idle power saving, for no measured
                // gain -- 2 min already returns idle heap. Only
                // revisit with on-phone measurements.
                "-XX:+UseCondCardMark",
                "-XX:G1PeriodicGCInterval=120000",
                "-XX:+UseStringDeduplication",
                "-XX:StringDeduplicationAgeThreshold=3",
                "-XX:G1NewSizePercent=30",
                "-XX:G1MaxNewSizePercent=40",
                "-XX:G1HeapRegionSize=${if (ramMb >= 2048) 8 else 4}M",
                "-XX:G1ReservePercent=20",
                "-XX:G1HeapWastePercent=5",
                "-XX:G1MixedGCCountTarget=4",
                "-XX:InitiatingHeapOccupancyPercent=15",
                "-XX:G1MixedGCLiveThresholdPercent=90",
                "-XX:G1RSetUpdatingPauseTimePercent=5",
                "-XX:SurvivorRatio=32",
                "-XX:MaxTenuringThreshold=1"
            )
        }
        return flags
    }

    /** Pumpkin (Rust/Tokio/Rayon): cap worker pools at the chosen cores. */
    fun pumpkinEnv(cores: Int): Map<String, String> = mapOf(
        "TOKIO_WORKER_THREADS" to cores.toString(),
        "RAYON_NUM_THREADS" to cores.toString()
    )
}

/**
 * CPU affinity for the server process: pin the JVM (main tick thread
 * included) to the phone's fastest cores. big.LITTLE phones report
 * per-core max frequency in sysfs; the top-[wanted] cores by that
 * frequency are the big cluster. Applied with toybox
 * `taskset -p <mask> <pid>` -- same-uid child process, so no root
 * needed. Android cpusets/OEM kernels may still refuse or override
 * it, so every failure is a logged no-op, never a start failure:
 * affinity is a boost, not a requirement. The tick thread is
 * single-threaded, so keeping it off the little cores matters more
 * than raw core count; GC/JIT/async pools are capped in
 * [Arm64Tuning.jvmFlags] / Leaf config so they cannot flood the
 * big cores either.
 */
object CpuTuning {

    data class Core(val index: Int, val maxFreqKhz: Long)

    /** All cores with a readable max frequency, fastest first. */
    fun coresBySpeed(): List<Core> {
        val cpuDir = File("/sys/devices/system/cpu")
        val cores = mutableListOf<Core>()
        try {
            cpuDir.listFiles()
                ?.filter { Regex("cpu\\d+").matches(it.name) }
                ?.forEach { dir ->
                    val index = dir.name.removePrefix("cpu").toIntOrNull()
                        ?: return@forEach
                    val freq = listOf(
                        "cpufreq/cpuinfo_max_freq",
                        "cpufreq/scaling_max_freq"
                    ).firstNotNullOfOrNull { rel ->
                        try {
                            File(dir, rel).readText().trim().toLongOrNull()
                        } catch (_: Exception) { null }
                    }
                    if (freq != null && freq > 0) cores += Core(index, freq)
                }
        } catch (_: Exception) {}
        return cores.sortedByDescending { it.maxFreqKhz }
    }

    /** Affinity mask (hex, taskset format) for the [wanted] fastest
     *  cores, or null when sysfs gives no usable frequencies or the
     *  mask would be every core anyway (nothing to gain). */
    fun bigCoreMask(wanted: Int): Pair<String, List<Core>>? =
        maskFor(coresBySpeed(), wanted)

    /**
     * Pure mask choice, split out so it is testable without sysfs.
     *
     * Pin ONLY at a real cluster boundary: every chosen core must be
     * strictly faster than every excluded core. Otherwise pinning
     * buys nothing and only restricts Android's scheduler (thermal
     * migration included):
     * - Kirin 710 (4x A73 @2.2 GHz + 4x A53 @1.7 GHz), Easy mode
     *   wanted=7: the mask was 4 big + 3 little, so the tick thread
     *   could still land on a little core while the 8th core was
     *   fenced off. wanted=4 is the real big cluster and still pins.
     * - Homogeneous SoC, wanted=4 of 8 equal cores: the mask fenced
     *   the server onto 4 arbitrary equal cores for no speed gain.
     * Both now return null = leave scheduling to Android, which can
     * still place the tick thread on a big core by itself.
     */
    fun maskFor(cores: List<Core>, wanted: Int): Pair<String, List<Core>>? {
        val sorted = cores
            .filter { it.index in 0..63 && it.maxFreqKhz > 0 }
            .distinctBy { it.index }
            .sortedByDescending { it.maxFreqKhz }
        if (sorted.size < 2 || wanted < 1) return null
        val chosen = sorted.take(wanted.coerceAtMost(sorted.size))
        if (chosen.size >= sorted.size) return null
        val fastestExcluded = sorted[chosen.size].maxFreqKhz
        if (chosen.minOf { it.maxFreqKhz } <= fastestExcluded) return null
        var mask = 0L
        for (core in chosen) mask = mask or (1L shl core.index)
        return mask.toString(16) to chosen
    }

    /**
     * Pin [pid] to the fastest [wanted] cores. Returns a plain
     * log line describing what happened (applied / not needed /
     * refused by Android), never throws.
     */
    fun applyAffinity(pid: Int, wanted: Int): String {
        val (mask, chosen) = bigCoreMask(wanted)
            ?: return "CPU affinity: no faster cluster to pin to " +
                "(equal cores, wanted spans clusters, or sysfs " +
                "unreadable), leaving scheduling to Android."
        val desc = chosen.joinToString(",") {
            "cpu${it.index}@${it.maxFreqKhz / 1000}MHz"
        }
        return try {
            val proc = ProcessBuilder("/system/bin/taskset", "-p", mask, pid.toString())
                .redirectErrorStream(true).start()
            // Bounded read + hard timeout: taskset output is one line;
            // an unbounded readText()/waitFor() would hang server start
            // forever if the helper wedges or spews output.
            if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return "CPU affinity: taskset timed out after 5s; " +
                    "server keeps normal scheduling."
            }
            val buf = ByteArray(4096)
            val n = proc.inputStream.read(buf)
            val out = if (n > 0) String(buf, 0, n).trim() else ""
            val code = proc.exitValue()
            if (code == 0)
                "CPU affinity: server pinned to big cores $desc (mask $mask)."
            else
                "CPU affinity: Android refused taskset (exit $code" +
                    (if (out.isNotBlank()) ": ${out.take(120)}" else "") +
                    "); server keeps normal scheduling."
        } catch (e: Exception) {
            "CPU affinity: taskset unavailable (${e.message}); " +
                "server keeps normal scheduling."
        }
    }
}
