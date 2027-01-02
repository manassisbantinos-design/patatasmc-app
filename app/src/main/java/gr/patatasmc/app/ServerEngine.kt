package gr.patatasmc.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Owns the Minecraft server process (Leaf on Android OpenJDK, or Pumpkin)
 * and the optional Playit tunnel process. UI and the foreground service
 * observe [State] through listeners.
 */
object ServerEngine {

    enum class Phase { STOPPED, PREPARING, STARTING, RUNNING, STOPPING, FAILED }

    data class State(
        val phase: Phase = Phase.STOPPED,
        /** Address shown to the user: public Playit address when known,
         *  otherwise the LAN address. Kept for compatibility; prefer
         *  [playitAddress] / [lanAddress] in new code. */
        val address: String? = null,
        val claimUrl: String? = null,
        val error: String? = null,
        /** Playit claim link issued, account not linked yet. While true
         *  the agent must stay online: the claim page polls every 5s
         *  and shows "Agent is offline" the moment playitd dies. */
        val claimPending: Boolean = false,
        val playitOnline: Boolean = false,
        /** Public tunnel address (e.g. lotion-strike.tun.ply.gg),
         *  parsed from the Playit agent IPC TunnelState and stored in
         *  prefs. This -- not the LAN IP -- is what friends join with
         *  and what Copy address must copy. */
        val playitAddress: String? = null,
        /** Bedrock UDP 19132 tunnel address (gameplay), if it exists.
         *  NetherNet also needs a TCP 19132 tunnel; that half has no
         *  address slot of its own, only a log warning when missing. */
        val playitBedrockAddress: String? = null,
        /** Voice-chat UDP 24454 tunnel address, if it exists. */
        val playitVoiceAddress: String? = null,
        /** Same-Wi-Fi address, only a fallback display. */
        val lanAddress: String? = null,
        /** Agent already linked to a Playit account (provisioned secret
         *  or a tunnel address was seen). The claim button then shows
         *  Connected/address instead of restarting the claim flow. */
        val playitClaimed: Boolean = false,
        /** Auto-sleep: server stopped, wake listener on 25565. */
        val sleeping: Boolean = false
    )

    @Volatile var state: State = State()
        private set

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val logBuffer = ArrayDeque<String>()

    // Compiled once, not per log line: pipeOutput runs these on
    // every server line; Regex() construction per line is pure
    // CPU/heat on the phone for zero benefit.
    private val ansiRegex = Regex("\u001B\\[[0-9;]*m")
    private val stackFrameRegex =
        Regex("""at [\w.$]+/?.*\(.*\)(\s*~\[.*\])?""")
    private val stackMoreRegex = Regex("""\.\.\. \d+ more""")
    private val doneRegex = Regex("""Done \([^)]*\)!""")

    @Volatile private var serverProcess: Process? = null
    @Volatile private var playitProcess: Process? = null
    @Volatile private var playitCliProcess: Process? = null
    @Volatile private var serverStdin: BufferedWriter? = null
    @Volatile private var restartCount: Int = 0
    @Volatile private var routeCount: Int = 1
    @Volatile private var startedAtMs: Long = 0
    @Volatile private var ready: Boolean = false
    @Volatile private var cancelRequested: Boolean = false
    @Volatile private var appContext: Context? = null
    // Playit lifecycle is deliberately decoupled from the Minecraft
    // server lifecycle (0.1.10): server crash / route fallback /
    // auto-restart / Stop must not kill the agent while a claim is
    // pending, and the setup CLI must not be killed at 90s -- it is
    // the process polling claim_exchange, so killing it abandoned
    // the claim and the web page reported "Agent is offline".
    @Volatile private var playitWanted: Boolean = false
    @Volatile private var playitSetupDone: Boolean = false
    @Volatile private var playitGeneration: Int = 0
    @Volatile private var playitSupervisorAlive: Boolean = false
    private val playitLock = Any()
    // Setup (claim) revival: after setup gives up (5 tries) the
    // daemon + supervisor stay alive, so startPlayit() used to
    // return early and "Press Connect free to try again" did
    // nothing -- stale claim link, no claim_exchange polling, claim
    // could never complete until a full Stop. Remember the live
    // daemon's setup params so Connect/Play can relaunch setup
    // against the same daemon.
    private class PlayitSetupParams(
        val cli: File?, val socket: File, val secret: File,
        val home: File, val process: Process, val generation: Int
    )
    @Volatile private var playitSetupParams: PlayitSetupParams? = null
    @Volatile private var playitSetupAlive: Boolean = false
    @Volatile private var playitSetupOwner: Process? = null
    // Atomic claim for the preparing/download window: the old phase
    // check-then-set let two start threads both pass and race the same
    // server.jar.part (checksum mismatch / ENOENT, phone 2026-12-24).
    private val preparing = AtomicBoolean(false)
    @Volatile private var lastConfig: ServerConfig? = null
    @Volatile private var playerCount: Int = 0
    @Volatile private var emptySinceMs: Long = 0
    @Volatile private var sleeping: Boolean = false
    /** Connect-free pressed with no server: claim may keep the agent
     *  alive standalone. A server start clears this, so a failed/exited
     *  server no longer leaves a claim loop running forever. */
    @Volatile private var playitStandalone: Boolean = false
    /** Boot diagnostics for exit-1: did Minecraft itself start loading,
     *  and what fatal line did it print? JVM route fallback only helps
     *  launcher failures, not bind/EULA/world errors. */
    @Volatile private var serverStartedLoading: Boolean = false
    @Volatile private var serverFatalReason: String? = null
    @Volatile private var lastClaimUrlSeen: String? = null
    // Auto TPS view monitor state.
    @Volatile private var autoTpsGeneration: Int = 0
    @Volatile private var expectingTpsLine: Boolean = false
    @Volatile private var autoTpsLowStreak: Int = 0
    @Volatile private var autoTpsGoodStreak: Int = 0
    @Volatile private var playitIpcFailureLogged: Boolean = false
    /** True once an authoritative IPC tunnels snapshot was applied.
     *  After that the regex/log fallback must never write the Java
     *  address slot again (it cannot tell a Bedrock/voice tunnel
     *  address from the Java one -- audit Bug D). */
    @Volatile private var playitIpcConfirmed: Boolean = false
    /** Last IPC Bedrock TCP 19132 (NetherNet signaling) tunnel
     *  address, for change-logging only -- not shown/copied, the
     *  UDP address is the one Bedrock players type. */
    @Volatile private var lastPlayitBedrockTcpAddress: String? = null
    /** Patatas OpenJDK boost: CDS archive being created this boot
     *  (ArchiveClassesAtExit). Kept only if the server reached Done;
     *  an early crash discards it so a partial archive is never
     *  reused as if it were a full-boot cache. */
    @Volatile private var pendingCdsArchive: File? = null
    /** Bumped by every manual Stop (not auto-sleep). The wait thread
     *  captures it at launch; route-fallback / auto-restart may only
     *  relaunch while it is unchanged. Without this, Stop pressed
     *  during the 5s auto-restart sleep (process already null, phase
     *  still RUNNING, so stop() set STOPPED but no cancel flag) was
     *  undone 5s later: phase STOPPED != STOPPING passed the old
     *  check and the server resurrected after the foreground
     *  service had already released the wake lock and stopped. */
    @Volatile private var stopGeneration: Int = 0

    val isPlayitClaimPending: Boolean get() = state.claimPending
    val isPlayitWanted: Boolean get() = playitWanted

    /** Phase change that preserves claim/address/playit fields.
     *  Plain State(...) constructions used to wipe claimUrl on every
     *  route-fallback restart. */
    private fun phaseState(phase: Phase, error: String? = null): State =
        state.copy(phase = phase, error = error)

    fun attachContext(context: Context) {
        appContext = context.applicationContext
        loadStoredPlayit(context)
    }

    /** Restore the stored public Playit address/claimed flag (and check
     *  for a provisioned secret file, size only) so the UI shows
     *  Connected + the public address immediately after an app restart,
     *  before the agent reconnects. */
    private fun loadStoredPlayit(context: Context) {
        try {
            val stored = Prefs.playitAddress(context)
            val storedBedrock = Prefs.playitBedrockAddress(context)
            val storedVoice = Prefs.playitVoiceAddress(context)
            val secret = File(File(Paths.binDir(context), "playit-home"), "playit.toml")
            val claimed = Prefs.playitClaimed(context) || stored != null ||
                secret.length() > 10
            if (claimed) playitSetupDone = true
            if (stored != null || claimed) {
                setState(state.copy(
                    playitAddress = stored ?: state.playitAddress,
                    playitBedrockAddress = storedBedrock ?: state.playitBedrockAddress,
                    playitVoiceAddress = storedVoice ?: state.playitVoiceAddress,
                    address = stored ?: state.address,
                    playitClaimed = claimed,
                    claimPending = if (claimed) false else state.claimPending,
                    claimUrl = if (claimed) null else state.claimUrl
                ))
            }
        } catch (_: Exception) {}
    }
    fun addListener(l: (State) -> Unit) { listeners += l; l(state) }
    fun removeListener(l: (State) -> Unit) { listeners -= l }
    fun addLogListener(l: (String) -> Unit) {
        logListeners += l
        synchronized(logBuffer) { logBuffer.forEach(l) }
    }
    fun removeLogListener(l: (String) -> Unit) { logListeners -= l }

    private fun setState(s: State) {
        state = s
        listeners.forEach { it(s) }
    }

    fun log(line: String) {
        // Cap one line: a plugin dumping a multi-MB single line
        // would otherwise sit in the 400-line buffer and be
        // appended whole to the console view (memory + UI jank
        // on a 4 GB phone). Full text stays in logs/latest.log.
        val capped = if (line.length > 2000)
            line.take(2000) + " …[truncated, full log: logs/latest.log]"
        else line
        synchronized(logBuffer) {
            logBuffer.addLast(capped)
            while (logBuffer.size > 400) logBuffer.removeFirst()
        }
        logListeners.forEach { it(capped) }
    }

    val isRunning: Boolean get() = serverProcess?.isAlive == true

    fun recentLogs(): List<String> = synchronized(logBuffer) { logBuffer.toList() }

    private var lastCpuProc: Long = -1
    private var lastCpuTotal: Long = -1
    private var lastCpuAtMs: Long = 0

    private fun processPid(process: Process): Int? = try {
        val m = process.javaClass.getMethod("pid")
        (m.invoke(process) as Number).toInt()
    } catch (_: Exception) {
        try {
            val f = process.javaClass.getDeclaredField("pid"); f.isAccessible = true
            f.getInt(process)
        } catch (_: Exception) { null }
    }

    private fun temperatureText(): String {
        val parts = mutableListOf<String>()
        try {
            val ctx = appContext
            if (ctx != null) {
                // Sticky battery intent reports tenths of a degree.
                val intent = ctx.registerReceiver(null,
                    android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
                val tenths = intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (tenths != null && tenths != Int.MIN_VALUE && tenths != 0)
                    parts += "🌡 Battery: %.1f°C".format(tenths / 10.0)
                val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
                if (level >= 0) parts += "charge $level%"
            }
        } catch (_: Exception) {}
        try {
            val zones = File("/sys/class/thermal").listFiles()
                ?.filter { it.name.startsWith("thermal_zone") } ?: emptyList()
            var cpuTemp: Double? = null; var maxTemp = 0.0; var maxType = ""
            for (z in zones) {
                val type = try { File(z, "type").readText().trim() } catch (_: Exception) { "" }
                val raw = try { File(z, "temp").readText().trim().toDoubleOrNull() } catch (_: Exception) { null }
                    ?: continue
                val c = if (raw > 1000) raw / 1000.0 else raw
                if (c < 0 || c > 150) continue
                if (c > maxTemp) { maxTemp = c; maxType = type }
                if (type.contains("cpu", true) || type.contains("soc", true) ||
                    type.contains("ap", true) || type.contains("cluster", true)) {
                    if (cpuTemp == null || c > cpuTemp!!) cpuTemp = c
                }
            }
            if (cpuTemp != null) parts += "CPU/SoC: %.1f°C".format(cpuTemp)
            else if (maxTemp > 0) parts += "Thermal ($maxType): %.1f°C".format(maxTemp)
        } catch (_: Exception) {}
        return if (parts.isEmpty()) "Temperature: n/a on this phone"
               else "Temperature: " + parts.joinToString(" · ")
    }

    /** Advanced live data, call every second: server RSS + CPU% (of all
     *  cores, and per-core equivalent), system RAM used/free, system CPU%. */
    fun liveStats(): String {
        val mem = try {
            val m = File("/proc/meminfo").readLines().associate {
                val parts = it.split(":"); parts[0] to (parts.getOrNull(1)?.trim()
                    ?.substringBefore(" ")?.toLongOrNull() ?: 0L)
            }
            val total = (m["MemTotal"] ?: 0) / 1024
            val avail = (m["MemAvailable"] ?: 0) / 1024
            "📱 Phone RAM: $avail MB free of $total MB usable"
        } catch (_: Exception) { "System RAM: n/a" }
        val totalCpu = try {
            File("/proc/stat").readLines().first { it.startsWith("cpu ") }
                .split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }.sum()
        } catch (_: Exception) { -1L }
        val process = serverProcess
        if (process == null || !process.isAlive) {
            lastCpuProc = -1; lastCpuTotal = totalCpu; lastCpuAtMs = System.currentTimeMillis()
            return "● Live — server stopped\n$mem\n${temperatureText()}"
        }
        val pid = processPid(process)
        var rssMb = -1L; var procCpu = -1L
        if (pid != null) {
            try {
                rssMb = File("/proc/$pid/status").readLines()
                    .firstOrNull { it.startsWith("VmRSS:") }
                    ?.substringAfter(":")?.trim()?.substringBefore(" ")?.toLongOrNull()
                    ?.div(1024) ?: -1
            } catch (_: Exception) {}
            try {
                val stat = File("/proc/$pid/stat").readText()
                val fields = stat.substringAfterLast(") ").split(" ")
                // fields[11]=utime, [12]=stime (stat fields 14,15 overall)
                procCpu = (fields.getOrNull(11)?.toLongOrNull() ?: 0) +
                    (fields.getOrNull(12)?.toLongOrNull() ?: 0)
            } catch (_: Exception) {}
        }
        val now = System.currentTimeMillis()
        var cpuText = "⚙ CPU: measuring…"
        if (procCpu >= 0 && totalCpu > 0 && lastCpuProc >= 0 && lastCpuTotal > 0 &&
            totalCpu > lastCpuTotal && now > lastCpuAtMs) {
            val pctAll = 100.0 * (procCpu - lastCpuProc) / (totalCpu - lastCpuTotal)
            val cores = Runtime.getRuntime().availableProcessors()
            cpuText = "⚙ Server CPU: %.1f%% of phone (%.0f%% of 1 core)".format(pctAll, pctAll * cores)
        }
        lastCpuProc = procCpu; lastCpuTotal = totalCpu; lastCpuAtMs = now
        val rssText = if (rssMb >= 0) "🧠 Server RAM: $rssMb MB" else "🧠 Server RAM: n/a"
        return "● Live (1s)${if (pid != null) " · pid $pid" else ""}\n$rssText\n$cpuText\n$mem\n${temperatureText()}"
    }

    /** Blocking: call from a background thread. Downloads on first run. */
    fun start(context: Context, config: ServerConfig, routeIndex: Int = 0) {
        // Guard the whole PREPARING/download window too, not just a live
        // process: double-tapping Play used to race two downloads/starts.
        if (isRunning || state.phase == Phase.RUNNING ||
            state.phase == Phase.STARTING ||
            state.phase == Phase.STOPPING) return
        if (!preparing.compareAndSet(false, true)) {
            log("Start already in progress, ignoring extra tap.")
            return
        }
        cancelRequested = false
        appContext = context.applicationContext
        playitStandalone = false
        // Claimed/address state must be known before any tunnel work,
        // even when Start (not Connect free) is the first tap after an
        // app restart -- otherwise setup/claim ran again in a loop.
        loadStoredPlayit(context)
        try {
            if (!Installer.isSupportedArm()) {
                throw IllegalStateException(
                    "This phone is not ARM. PatatasMC needs an ARM64 " +
                        "phone, or a 32-bit ARM (armeabi-v7a) phone " +
                        "with the Leaf engine."
                )
            }
            if (Installer.isArm32Only()) {
                log("[PatatasMC] 32-bit phone (armeabi-v7a): ARM32 " +
                    "Java, heap capped at 1536 MB, Leaf only " +
                    "(no Pumpkin ARM32 build).")
            }
            setState(state.copy(phase = Phase.PREPARING, error = null))
            WakeProxy.stop()
            sleeping = false
            val serverDir = Paths.serverDir(context)
            writeServerFiles(serverDir, config)

            val command: List<String>
            val env = mutableMapOf(
                "HOME" to Paths.root(context).absolutePath,
                "TMPDIR" to Paths.tmpDir(context).absolutePath
            )
            when (config.engine) {
                Engine.LEAF, Engine.FABRIC, Engine.NEOFORGE -> {
                    WakeProxy.stop()
                    sleeping = false
                    lastConfig = config
                    val java = Installer.ensureJava(context, config.javaVersion, ::log)
                    val javaHome = Installer.javaHomeOf(java)
                    env["JAVA_HOME"] = javaHome.absolutePath
                    env["LD_LIBRARY_PATH"] = listOf(
                        context.applicationInfo.nativeLibraryDir,
                        File(javaHome, "lib").absolutePath,
                        File(javaHome, "lib/server").absolutePath,
                        if (Installer.isArm64()) "/system/lib64"
                        else "/system/lib"
                    ).joinToString(":")
                    env["PATATAS_JAVA_VERSION"] = config.javaVersion.toString()
                    val armFlags = ArmFeatures.jvmFlags(config.javaVersion)
                    log(ArmFeatures.detect().summary() +
                        " (NEON/AES/SHA/CRC intrinsics auto-detected by JVM" +
                        if (armFlags.isEmpty()) "; no forced flags)"
                        else "; forced: ${armFlags.joinToString(" ")})")
                    val effectiveRamMb = if (Installer.isArm32Only())
                        config.ramMb.coerceAtMost(1536) else config.ramMb
                    if (effectiveRamMb != config.ramMb) log(
                        "[PatatasMC] Heap capped ${config.ramMb} -> " +
                            "$effectiveRamMb MB (32-bit address space)")
                    val baseJvmFlags = Arm64Tuning.jvmFlags(
                        effectiveRamMb, config.cores, config.javaVersion,
                        is32Bit = Installer.isArm32Only()) +
                        armFlags + listOf(
                        "-DPaper.IgnoreJavaVersion=true",
                        "-Djava.io.tmpdir=${Paths.tmpDir(context).absolutePath}",
                        "-Duser.home=${Paths.root(context).absolutePath}",
                        "-Duser.dir=${serverDir.absolutePath}",
                        "-Djava.awt.headless=true",
                        // OSHI/JNA on Android (0.2.7 phone crash):
                        // Minecraft's SystemReport/CrashReport probes
                        // hardware via OSHI -> JNA. The JNA jar bundled
                        // with the server only carries a glibc
                        // linux-aarch64 libjnidispatch.so, which cannot
                        // load on Android bionic, so Native.<clinit>
                        // died (Auxv/NativeLong stack), LinuxOperating-
                        // System never initialised, and a later
                        // CrashReport.<init> threw NoClassDefFoundError
                        // masking the real stop reason. Fix: ship the
                        // bionic arm64 libjnidispatch.so from the
                        // official JNA 5.18.1 AAR in jniLibs (native
                        // dispatch 7.0.4, verified compatible with the
                        // JNA 5.14-5.18.1 jars Minecraft versions use)
                        // and point JNA straight at nativeLibraryDir,
                        // the one executable location under W^X.
                        // jna.nosys stops it picking any other copy;
                        // jna.tmpdir keeps any extraction fallback in
                        // app tmp. udev/systemd do not exist on
                        // Android, so OSHI must not probe for them.
                        "-Djna.boot.library.path=" +
                            context.applicationInfo.nativeLibraryDir,
                        "-Djna.nosys=true",
                        "-Djna.tmpdir=${Paths.tmpDir(context).absolutePath}",
                        "-Doshi.os.linux.allowudev=false",
                        "-Doshi.os.linux.allowsystemd=false"
                    )
                    var mainClass: String? = null
                    var classPath = ""
                    var cdsJar: File? = null
                    var extraJvm = emptyList<String>()
                    var gameArgs = listOf("nogui")
                    when (config.engine) {
                        Engine.LEAF -> {
                            val jar = Installer.ensureLeaf(context, config.mcVersion, ::log)
                            // Bedrock is optional: a Geyser/Floodgate
                            // download failure (e.g. offline first
                            // start) must not kill the Java server
                            // (audit Bug C). Boot Java-only + note.
                            if (config.bedrock) {
                                try {
                                    Installer.ensureBedrock(context, ::log)
                                } catch (e: Exception) {
                                    log("[PatatasMC] Bedrock unavailable " +
                                        "(${e.message}); Java server still " +
                                        "starts. Connect to internet and " +
                                        "restart to download Geyser.")
                                }
                            } else Installer.disableBedrock(context, ::log)
                            // Toggles authoritative on Leaf too (same
                            // as Fabric/NeoForge below): CURATED_PLUGINS
                            // lacks these slugs, but custom plugin
                            // search saves any slug into config.plugins,
                            // so voice/squaremap OFF still installed
                            // them, and a saved geyser/floodgate was
                            // re-installed right after disableBedrock
                            // parked it (19132 back open; duplicate
                            // jar when Bedrock ON). Subtract all four;
                            // voice/squaremap re-added only when ON,
                            // geyser/floodgate only via ensureBedrock.
                            // 26.4.1 bridge: Leaf upstream has no
                            // ver/26.4.1 yet, current Geyser joins
                            // as a 26.4.1 player, so a 26.3 Leaf
                            // server needs ViaVersion or Bedrock
                            // is locked out (phone test 2026-12-31).
                            val viaBridge = PatatasFork
                                .needsViaVersionBridge(
                                    config.mcVersion, config.bedrock)
                            if (viaBridge) log("[PatatasMC] Minecraft " +
                                "${PatatasFork.PENDING_LEAF_MC} has no " +
                                "Leaf build yet; running Patatas Leaf " +
                                "${config.mcVersion} + ViaVersion so " +
                                "${PatatasFork.PENDING_LEAF_MC} Java " +
                                "clients and Geyser/Bedrock can join.")
                            // ViaBackwards hard-depends on ViaVersion
                            // (older clients -> this server; ViaVersion
                            // alone only lets NEWER clients in). A user
                            // who ticks ViaBackwards without ViaVersion
                            // would get a plugin that refuses to load,
                            // so auto-add its dependency; deselecting
                            // ViaBackwards later lets managed cleanup
                            // remove ViaVersion again unless the bridge
                            // or the user still wants it.
                            val viaBackwards = "viabackwards" in config.plugins
                            if (viaBackwards && !viaBridge &&
                                "viaversion" !in config.plugins)
                                log("[PatatasMC] ViaBackwards needs " +
                                    "ViaVersion; adding it automatically " +
                                    "so older Java clients can join.")
                            // ViaRewind (1.8/1.9 clients) hard-depends
                            // on BOTH ViaVersion and ViaBackwards
                            // (Modrinth required deps, verified live
                            // 2027-01-01: 5.0.1-SNAPSHOT+425 paper/
                            // 26.3). Ticking ViaRewind alone would
                            // load-fail, so auto-add the whole chain;
                            // deselecting it lets managed cleanup
                            // remove the auto-added jars again unless
                            // the bridge or the user still wants them.
                            // Opt-in only: three protocol translators
                            // cost RAM/CPU on a phone.
                            val viaRewind = "viarewind" in config.plugins
                            if (viaRewind && (!viaBridge &&
                                    "viaversion" !in config.plugins ||
                                    "viabackwards" !in config.plugins))
                                log("[PatatasMC] ViaRewind needs " +
                                    "ViaVersion + ViaBackwards; adding " +
                                    "them automatically so 1.8/1.9 Java " +
                                    "clients can join.")
                            val plugins = (config.plugins -
                                "simple-voice-chat" - "squaremap" -
                                "geyser" - "floodgate") +
                                (if (config.voiceChat) setOf("simple-voice-chat") else emptySet()) +
                                (if (config.squaremap) setOf("squaremap") else emptySet()) +
                                (if (viaBridge || viaBackwards || viaRewind)
                                    setOf("viaversion") else emptySet()) +
                                (if (viaRewind)
                                    setOf("viabackwards") else emptySet())
                            Installer.installPlugins(context, plugins, config.mcVersion, ::log,
                                cleanupDeselected = config.managePlugins)
                            mainClass = Installer.jarMainClass(jar)
                            classPath = jar.absolutePath
                            cdsJar = jar
                            // Stock Leaf only (marker source, not
                            // version: 26.1.2 can fall back to stock,
                            // other versions may get a Patatas jar):
                            // Ferrite FastMap via javaagent, no maven build.
                            if (config.boostFerriteCore &&
                                !Installer.isPatatasLeafJar(
                                    context, config.mcVersion)) {
                                Installer.ensurePatatasAgent(context, ::log)?.let { agent ->
                                    extraJvm = listOf(
                                        "-javaagent:${agent.absolutePath}",
                                        "-Dpatatas.ferrite-fastmap=true")
                                    log("[PatatasMC] Ferrite agent on stock Leaf ${config.mcVersion}")
                                }
                            }
                        }
                        Engine.FABRIC -> {
                            val jar = Installer.ensureFabric(context, config.mcVersion, ::log)
                            // Boost-mod toggles are authoritative:
                            // ON adds, OFF removes even if an old
                            // mods-dialog selection still lists them.
                            // Same for the Bedrock toggle: geyser/
                            // floodgate are in the mods dialog too,
                            // so without subtracting them here,
                            // Bedrock OFF still installed Geyser and
                            // 19132 stayed open. Re-added below only
                            // when the toggle is ON (installMods
                            // cleanup then removes the live jars,
                            // cache copy kept for instant re-enable).
                            // Same for voice/squaremap toggles:
                            // both are in the mods dialog too, so
                            // toggle OFF must subtract a saved
                            // dialog selection (else voice UDP /
                            // squaremap :8080 stayed open).
                            // Krypton is Fabric-only (no NeoForge build).
                            val mods = (config.mods - "ferrite-core" -
                                "lithium" - "krypton" - "zfastnoise" -
                                "geyser" - "floodgate" -
                                "simple-voice-chat" - "squaremap") +
                                "fabric-api" +
                                (if (config.boostFerriteCore)
                                    setOf("ferrite-core") else emptySet()) +
                                (if (config.boostLithium)
                                    setOf("lithium") else emptySet()) +
                                (if (config.boostFastNoise)
                                    setOf("zfastnoise") else emptySet()) +
                                (if (config.boostKrypton)
                                    setOf("krypton") else emptySet()) +
                                (if (config.bedrock) setOf("geyser", "floodgate") else emptySet()) +
                                (if (config.voiceChat) setOf("simple-voice-chat") else emptySet()) +
                                (if (config.squaremap) setOf("squaremap") else emptySet())
                            // Same Bug C shape: Geyser seed failure
                            // must not kill the Java start (mod
                            // downloads already fail per-slug inside
                            // installMods).
                            if (config.bedrock) {
                                try {
                                    Installer.seedFabricBedrock(context, ::log)
                                } catch (e: Exception) {
                                    log("[PatatasMC] Bedrock config seed " +
                                        "failed (${e.message}); Java " +
                                        "server still starts.")
                                }
                            }
                            Installer.installMods(context, mods, config.mcVersion,
                                "fabric", ::log, cleanupDeselected = config.managePlugins)
                            mainClass = Installer.jarMainClass(jar)
                            classPath = jar.absolutePath
                            cdsJar = jar
                            log("Fabric: mods in mods/ folder. Bedrock via Geyser mod if enabled.")
                        }
                        Engine.NEOFORGE -> {
                            val (installer, version) = Installer.ensureNeoForgeInstaller(
                                context, config.mcVersion, ::log)
                            val argsFile = File(serverDir,
                                "libraries/net/neoforged/neoforge/$version/unix_args.txt")
                            if (!argsFile.exists()) {
                                log("Installing NeoForge $version (one time, downloads libraries)…")
                                val installRoutes = buildJavaRoutes(
                                    context, java, javaHome, baseJvmFlags,
                                    Installer.jarMainClass(installer),
                                    installer.absolutePath, emptyList(),
                                    listOf("--installServer"))
                                var installed = false
                                for (route in installRoutes) {
                                    try {
                                        val proc = NativeExec.start(route, serverDir, env)
                                        proc.inputStream.bufferedReader()
                                            .forEachLine { log(it) }
                                        if (proc.waitFor() == 0 && argsFile.exists()) {
                                            installed = true; break
                                        }
                                    } catch (e: Exception) {
                                        log("NeoForge installer route failed: ${e.message}")
                                    }
                                }
                                require(installed) {
                                    "NeoForge installer did not finish. See console." }
                            }
                            // Krypton excluded here: Fabric-only mod,
                            // no NeoForge build on Modrinth. Geyser/
                            // Floodgate excluded too: Bedrock on
                            // NeoForge is not automatic (note below),
                            // and a leftover mods-dialog selection
                            // must not install them behind the
                            // Bedrock toggle's back. Voice/squaremap
                            // subtracted for the same reason: their
                            // toggles re-add them below only when ON.
                            val mods = (config.mods - "ferrite-core" -
                                "lithium" - "krypton" - "zfastnoise" -
                                "geyser" - "floodgate" -
                                "simple-voice-chat" - "squaremap") +
                                (if (config.boostFerriteCore)
                                    setOf("ferrite-core") else emptySet()) +
                                (if (config.boostLithium)
                                    setOf("lithium") else emptySet()) +
                                (if (config.boostFastNoise)
                                    setOf("zfastnoise") else emptySet()) +
                                (if (config.voiceChat) setOf("simple-voice-chat") else emptySet()) +
                                (if (config.squaremap) setOf("squaremap") else emptySet())
                            Installer.installMods(context, mods, config.mcVersion,
                                "neoforge", ::log, cleanupDeselected = config.managePlugins)
                            if (config.bedrock)
                                log("Note: Bedrock/Geyser on NeoForge is not automatic; " +
                                    "use Leaf or Fabric for Bedrock phones.")
                            val parsed = parseNeoForgeArgs(argsFile)
                            mainClass = parsed.first
                            classPath = parsed.second
                            extraJvm = parsed.third
                            gameArgs = parsed.fourth + "nogui"
                            log("NeoForge $version ready.")
                        }
                        else -> {}
                    }
                    val cdsFlags = patatasCdsFlags(context, config, cdsJar)
                    val routes = buildJavaRoutes(
                        context, java, javaHome,
                        baseJvmFlags + extraJvm + cdsFlags,
                        mainClass, classPath, extraJvm, gameArgs,
                        cdsFlags = cdsFlags)
                    val route = routeIndex.coerceIn(0, routes.lastIndex)
                    log("JVM route ${route + 1}/${routes.size}: " +
                        when (route) {
                            0 -> "native launcher + libjvm (W^X-safe)"
                            1 -> "direct Java"
                            2 -> "linker64 Java"
                            else -> "direct Java, no CDS (boost fallback)"
                        })
                    command = routes[route]
                    routeCount = routes.size
                    log("Native ${Installer.archLabel().uppercase()} Java " +
                        "${config.javaVersion} (no x86 emulation), " +
                        "${Arm64Tuning.gcName(config.ramMb)} tuned for ${config.ramMb} MB / ${config.cores} cores")
                    log("[PatatasMC] Patatas OpenJDK boost: CDS class cache + " +
                        "G1 conditional card marking + idle periodic GC " +
                        "(hands RAM back to Android). FerriteCore is a " +
                        "Fabric/NeoForge mod, not a Leaf plugin -- Leaf " +
                        "keeps its own async/DAB boosts; see " +
                        "docs/FERRITE-LEAF.md.")
                    if (config.voiceChat)
                        log("Voice chat: Simple Voice Chat, UDP port 24454 " +
                            "(needs its own Playit UDP tunnel for outside friends).")
                    if (config.squaremap)
                        log("squaremap: live map at http://<phone-ip>:8080 after start " +
                            "(same Wi-Fi). Dashboard is on 8090.")
                }
                Engine.PUMPKIN -> {
                    val pumpkin = Installer.ensurePumpkin(context, ::log)
                    log("Pumpkin is experimental: vanilla mechanics and Bedrock are still work in progress.")
                    log("Native ARM64 Pumpkin (Rust, no Java, no x86 emulation), " +
                        "${config.cores} worker threads")
                    env.putAll(Arm64Tuning.pumpkinEnv(config.cores))
                    command = listOf(pumpkin.absolutePath)
                }
            }

            if (cancelRequested) {
                log("Start cancelled before launch.")
                setState(phaseState(Phase.STOPPED))
                return
            }
            // Second config pass after plugin/Geyser installs: a
            // plugin config truncated by an earlier crash/force-kill
            // is backed up + regenerated here, before the JVM reads
            // it and dies inside Configurate.
            if (config.engine != Engine.PUMPKIN)
                YamlGuard.repairBrokenConfigs(serverDir, ::log)
            // Preflight: a previous server (or wake listener) still
            // holding 25565 makes every JVM route exit 1 with FAILED
            // TO BIND. Wait briefly for a dying process, then fail
            // once with the real reason instead of looping routes.
            checkJavaPortFree()
            warnLowDisk(serverDir)
            if (config.bedrock && config.engine != Engine.PUMPKIN) warnBedrockPortHeld()
            log("Starting ${config.engine.name} server (${config.ramMb} MB RAM, ${config.cores} cores)…")
            startedAtMs = System.currentTimeMillis()
            ready = false
            serverStartedLoading = false
            serverFatalReason = null
            systemReportNoteShown = false
            val process = NativeExec.start(command, serverDir, env)
            serverProcess = process
            serverStdin = process.outputStream.bufferedWriter(Charsets.UTF_8)
            pipeOutput(process, "server")
            // Boot-stall hint (never a kill): if the process is
            // alive but no Done/ready line after 5 min (normal
            // first boot 1-3 min), say so once instead of leaving
            // STARTING unexplained forever -- a hung plugin load
            // or a prompt waiting on stdin looks identical to a
            // slow boot from the UI. Identity check: a Stop->Start
            // replaces serverProcess, so a stale watcher from the
            // previous boot can never fire on the new one.
            thread(name = "boot-stall-hint", isDaemon = true) {
                Thread.sleep(5 * 60_000L)
                if (process.isAlive && !ready &&
                    serverProcess === process && !cancelRequested) {
                    log("[PatatasMC] Still starting after 5 minutes. " +
                        "First boot/world creation can be slow, but if " +
                        "the log above stopped moving, a plugin may be " +
                        "stuck loading -- check the last lines, or Stop " +
                        "and start again. The server was NOT stopped.")
                }
            }
            val lan = lanAddress()?.let { "$it:25565 (same Wi-Fi)" }
            setState(
                state.copy(
                    phase = Phase.STARTING, error = null,
                    lanAddress = lan ?: state.lanAddress,
                    // Public Playit address wins over LAN, always. The
                    // old check only recognised *.playit.gg, so a real
                    // *.tun.ply.gg tunnel was overwritten by 10.x LAN.
                    address = state.playitAddress ?: lan ?: state.address
                )
            )
            log("Server process started. First boot can take 1-3 minutes on a phone.")
            // CPU affinity: pin JVM to the big cores (best effort,
            // logged either way; Android may refuse -- see CpuTuning).
            processPid(process)?.let { pid ->
                thread(name = "cpu-affinity", isDaemon = true) {
                    // Give the JVM a moment to spawn its threads;
                    // affinity is per-process, children inherit it.
                    Thread.sleep(1500)
                    if (process.isAlive) log(CpuTuning.applyAffinity(pid, config.cores))
                }
            }

            // The tunnel is OPTIONAL and fully decoupled: the server
            // process above is already booting, and Playit claim /
            // failure / loop can never block, kill or fail it. Friends
            // on the same Wi-Fi join the LAN address regardless.
            if (config.portForward) {
                // Port-forwarding mode: no tunnel agent at all.
                // Friends join the router public IP after forwarding
                // 25565 TCP / 19132 UDP+TCP to this phone (Advanced card
                // shows LAN IP, steps and a UPnP button).
                val lanIp = PortForward.lanIp(context)
                log("Port-forwarding mode: no Playit tunnel. Forward " +
                    "25565 TCP (Java) and 19132 UDP + TCP (Bedrock) " +
                    "on your " +
                    "router to this phone" +
                    (if (lanIp != null) " ($lanIp)" else "") +
                    ", friends join your public IP.")
                if (lanIp != null) setState(state.copy(
                    lanAddress = "$lanIp:25565 (same Wi-Fi)",
                    address = "$lanIp:25565 (same Wi-Fi)"))
            } else if (config.tunnel) {
                try {
                    startPlayit(context)
                } catch (e: Exception) {
                    log("Playit tunnel could not start (${e.message}); " +
                        "server keeps booting -- same-Wi-Fi friends can " +
                        "join the LAN address, fix the tunnel later " +
                        "with Connect free.")
                }
            } else {
                log("No tunnel and no port forwarding: server boots " +
                    "anyway, same-Wi-Fi friends join " +
                    (lanAddress()?.let { "$it:25565" } ?: "the phone LAN IP") +
                    ". Turn on the free tunnel or port forwarding " +
                    "for outside friends.")
            }
            if (config.webDashboard) WebDashboard.start(
                Prefs.dashboardToken(context), ::log)
            playerCount = 0
            emptySinceMs = System.currentTimeMillis()
            startSleepMonitor(context, config, process)

            val genAtLaunch = stopGeneration
            thread(name = "server-wait") {
                val code = process.waitFor()
                val wasReady = ready
                log("Server stopped (exit code $code)")
                pendingCdsArchive?.let { archive ->
                    pendingCdsArchive = null
                    if (wasReady && archive.length() > 10_240) {
                        log("[PatatasMC] Patatas OpenJDK boost: CDS " +
                            "cache saved (${archive.length() / 1024} KB); " +
                            "next start reuses it, no download.")
                    } else {
                        runCatching {
                            archive.setWritable(true)
                            archive.delete()
                        }
                        log("[PatatasMC] Patatas OpenJDK boost: CDS " +
                            "cache discarded (server did not reach " +
                            "Done); it will be rebuilt on a full boot.")
                    }
                }
                serverProcess = null
                serverStdin = null
                // NOT stopPlayit() here: route fallback / auto-restart
                // reuse the same agent, and a pending claim page needs
                // it online even if the server died. maybeStopPlayit()
                // runs only in the final branches below (and even then
                // keeps the agent while a claim is pending).
                val ranMs = System.currentTimeMillis() - startedAtMs
                if (state.phase != Phase.STOPPING && code != 0 && !ready &&
                    stopGeneration == genAtLaunch &&
                    ranMs < 600_000 && config.engine != Engine.PUMPKIN &&
                    routeIndex + 1 < routeCount &&
                    !serverStartedLoading && serverFatalReason == null
                ) {
                    log("Route ${routeIndex + 1} failed before Done (exit $code), " +
                        "trying route ${routeIndex + 2}…")
                    setState(phaseState(Phase.FAILED))
                    start(context, config, routeIndex + 1)
                } else if (state.phase != Phase.STOPPING && code != 0 && config.autoRestart &&
                    stopGeneration == genAtLaunch &&
                    restartCount < 3 && ranMs >= 60_000
                ) {
                    restartCount++
                    val why = synchronized(logBuffer) { CrashExplainer.explain(logBuffer.toList()) }
                    log("Server crashed. ${why ?: ""} Auto-restart $restartCount/3 in 5 seconds…")
                    Thread.sleep(5000)
                    if (state.phase != Phase.STOPPING &&
                        stopGeneration == genAtLaunch) {
                        setState(phaseState(Phase.FAILED))
                        start(context, config)
                    } else {
                        log("Auto-restart cancelled by Stop.")
                        if (state.phase != Phase.STOPPED)
                            setState(phaseState(Phase.STOPPED))
                    }
                } else if (sleeping && code == 0) {
                    // Auto-sleep: keep Playit + service, listen for join.
                    setState(state.copy(phase = Phase.STOPPED, sleeping = true))
                    WakeProxy.start(config.name, ::log) {
                        sleeping = false
                        setState(state.copy(sleeping = false))
                        ServerService.pendingConfig = lastConfig
                        ServerService.start(context)
                    }
                } else if (state.phase != Phase.STOPPING) {
                    maybeStopPlayit("server exited")
                    val why = serverFatalReason ?: synchronized(logBuffer) {
                        CrashExplainer.explain(logBuffer.toList()) }
                    // A config crash stops the server gracefully
                    // (exit code 0, worlds saved) -- that is still a
                    // failure the user must see, not a clean stop.
                    setState(
                        if (code == 0 && (ready || why == null))
                            phaseState(Phase.STOPPED)
                        else phaseState(Phase.FAILED, why ?:
                            "Server exited with code $code before Done. " +
                                "See console lines above for the error.")
                    )
                } else if (sleeping) {
                    setState(state.copy(phase = Phase.STOPPED, sleeping = true))
                    WakeProxy.start(config.name, ::log) {
                        sleeping = false
                        setState(state.copy(sleeping = false))
                        ServerService.pendingConfig = lastConfig
                        ServerService.start(context)
                    }
                } else {
                    setState(phaseState(Phase.STOPPED))
                }
            }
        } catch (e: Exception) {
            log("ERROR: ${e.message}")
            maybeStopPlayit("server start failed")
            setState(phaseState(Phase.FAILED, e.message))
        } finally {
            preparing.set(false)
        }
    }


    /** JVM launch routes: 0 native launcher+libjvm, 1 direct java,
     *  2 linker64. Shared by Leaf/Fabric/NeoForge + NeoForge installer. */
    private fun buildJavaRoutes(
        context: Context, java: File, javaHome: File,
        jvmFlags: List<String>, mainClass: String?,
        classPath: String, extraJvm: List<String>, gameArgs: List<String>,
        cdsFlags: List<String> = emptyList()
    ): List<List<String>> {
        val launcher = Paths.bundledNative(context, "libjvmlauncher.so")
        val libcxx = Paths.bundledNative(context, "libc++_shared.so")
        val libjvm = Installer.findLibjvm(javaHome)
        log("Diagnostics: launcher=${launcher?.absolutePath ?: "MISSING"} " +
            "libc++=${libcxx?.absolutePath ?: "MISSING"} " +
            "libjvm=${libjvm?.absolutePath ?: "MISSING"} " +
            "mainClass=${mainClass ?: "MISSING"} java=${java.absolutePath}")
        val routes = mutableListOf<List<String>>()
        if (launcher != null && libjvm != null && mainClass != null) {
            routes += listOf(
                launcher.absolutePath, libcxx?.absolutePath ?: "-",
                libjvm.absolutePath, mainClass
            ) + jvmFlags + listOf(
                "-Djava.class.path=$classPath",
                "-Djava.home=${javaHome.absolutePath}",
                "-Djava.library.path=${File(javaHome, "lib").absolutePath}:" +
                    context.applicationInfo.nativeLibraryDir,
                "--"
            ) + gameArgs
        }
        val direct = listOf(java.absolutePath) + jvmFlags +
            listOf("-cp", classPath) +
            (if (mainClass != null) listOf(mainClass) else emptyList()) + gameArgs
        routes += direct
        routes += listOf(
            if (Installer.isArm64()) "/system/bin/linker64"
            else "/system/bin/linker") + direct
        // Last-resort route without the CDS flags: if this Android
        // OpenJDK build ever rejects ArchiveClassesAtExit/
        // SharedArchiveFile at VM init, route fallback lands here
        // and the server still boots (boost off, never a brick).
        if (cdsFlags.isNotEmpty()) {
            routes += listOf(java.absolutePath) +
                (jvmFlags - cdsFlags.toSet()) +
                listOf("-cp", classPath) +
                (if (mainClass != null) listOf(mainClass) else emptyList()) +
                gameArgs
        }
        return routes
    }

    /**
     * Patatas OpenJDK boost -- AppCDS dynamic class-data sharing.
     *
     * First full boot runs with -XX:ArchiveClassesAtExit=<archive>:
     * HotSpot writes the classes it loaded to filesDir/patatasmc/cds/.
     * Later boots run -Xshare:auto -XX:SharedArchiveFile=<archive>,
     * memory-mapping those classes instead of loading/parsing them
     * again (faster start, less class-loading RAM/CPU; estimate
     * 2-8% faster boot on a phone, TPS unchanged -- this is a
     * startup boost, not a tick boost).
     *
     * Safety, all validated on a real JVM before shipping:
     *  - ArchiveClassesAtExit + SharedArchiveFile together FAIL VM
     *    init ("DynamicDumpSharedSpaces is unsupported when base CDS
     *    archive is not loaded"), so exactly one is passed per boot.
     *  - -Xshare:auto with a corrupt/stale archive falls back to
     *    running without CDS (exit 0), never a boot failure.
     *  - Archive key = engine + Minecraft version + Java version +
     *    server jar name/size, so changing any of them builds
     *    a fresh archive instead of reusing a stale one.
     *  - An archive from a boot that never reached Done is deleted
     *    in the wait thread (partial cache is not trusted).
     *  - Leaf/Fabric only (single launcher jar on the app classpath;
     *    their libraries/mods load via custom classloaders and are
     *    honestly NOT in the archive). NeoForge's module-path launch
     *    is skipped. A no-CDS fallback route exists regardless.
     * This is tuning of the stock Android OpenJDK -- the own
     * Patatas Java fork remains a future project, not this build.
     */
    private fun patatasCdsFlags(
        context: Context, config: ServerConfig, jar: File?
    ): List<String> {
        pendingCdsArchive = null
        if (jar == null || !jar.exists()) {
            if (config.engine == Engine.NEOFORGE)
                log("[PatatasMC] Patatas OpenJDK boost: CDS skipped " +
                    "on NeoForge (module-path launch); G1 boosts on.")
            return emptyList()
        }
        return try {
            val dir = Paths.cdsDir(context)
            val key = listOf(
                config.engine.name.lowercase(), config.mcVersion,
                "java${config.javaVersion}", jar.name,
                jar.length().toString()
            ).joinToString("-").replace(Regex("[^A-Za-z0-9._-]"), "_")
            val archive = File(dir, "$key.jsa")
            // Keep the cache folder bounded: newest 4 archives.
            dir.listFiles { f -> f.name.endsWith(".jsa") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(4)?.forEach { runCatching {
                    it.setWritable(true); it.delete() } }
            if (archive.length() > 10_240) {
                log("[PatatasMC] Patatas OpenJDK boost: using cached " +
                    "CDS archive ${archive.name} " +
                    "(${archive.length() / 1024} KB, no download).")
                listOf("-Xshare:auto",
                    "-XX:SharedArchiveFile=${archive.absolutePath}")
            } else {
                runCatching { archive.setWritable(true); archive.delete() }
                pendingCdsArchive = archive
                log("[PatatasMC] Patatas OpenJDK boost: building CDS " +
                    "class cache this boot (${archive.name}); it is " +
                    "kept only if the server reaches Done, then " +
                    "reused on later starts.")
                listOf("-XX:ArchiveClassesAtExit=${archive.absolutePath}")
            }
        } catch (e: Exception) {
            pendingCdsArchive = null
            log("[PatatasMC] Patatas OpenJDK boost: CDS unavailable " +
                "(${e.message}); booting without it.")
            emptyList()
        }
    }

    /** Parse NeoForge unix_args.txt: main class, classpath, JVM module
     *  args, game args. Paths stay relative to the server folder. */
    private fun parseNeoForgeArgs(
        argsFile: File
    ): Quadruple<String, String, List<String>, List<String>> {
        val tokens = argsFile.readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        var classPath = ""
        val jvm = mutableListOf<String>()
        var mainClass: String? = null
        val game = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                mainClass != null -> game += t
                t == "-cp" || t == "-classpath" || t == "--class-path" -> {
                    classPath = tokens.getOrElse(i + 1) { "" }; i++
                }
                t == "-p" || t == "--module-path" -> {
                    jvm += t; jvm += tokens.getOrElse(i + 1) { "" }; i++
                }
                t.startsWith("-") -> {
                    jvm += t
                    // --add-opens/--add-exports take a value token
                    if ((t == "--add-opens" || t == "--add-exports" ||
                            t == "--add-modules" || t == "--add-reads") &&
                        i + 1 < tokens.size && !tokens[i + 1].startsWith("-")) {
                        jvm += tokens[i + 1]; i++
                    }
                }
                else -> mainClass = t
            }
            i++
        }
        return Quadruple(
            mainClass ?: throw IllegalStateException(
                "NeoForge args file has no main class"),
            classPath, jvm, game)
    }

    data class Quadruple<A, B, C, D>(val first: A, val second: B,
        val third: C, val fourth: D)

    /** Auto-sleep: empty server stops after N minutes, wake on join. */
    private fun startSleepMonitor(
        context: Context, config: ServerConfig, process: Process
    ) {
        if (config.autoSleepMinutes <= 0) return
        thread(name = "auto-sleep", isDaemon = true) {
            log("Auto-sleep on: stops after ${config.autoSleepMinutes} empty " +
                "minutes, wakes when a friend joins.")
            while (process.isAlive) {
                Thread.sleep(20_000)
                if (ready && playerCount == 0 &&
                    System.currentTimeMillis() - emptySinceMs >=
                    config.autoSleepMinutes * 60_000L) {
                    log("Empty for ${config.autoSleepMinutes} minutes — sleeping.")
                    sleeping = true
                    stop(keepPlayitForWake = true)
                    break
                }
            }
        }
    }

    /**
     * Stop that actually stops (phone 0.2.0: "Stopping…" forever,
     * pressing Stop did nothing).
     *
     * Causes fixed: the Stop button was disabled while STOPPING, a
     * second press only re-sent the console "stop" and started
     * another 30s wait, destroyForcibly() alone is not a reliable
     * SIGKILL for the native-launcher JVM on Android, and a pending
     * Playit claim kept the agent + foreground service alive after
     * Stop. Now:
     *  - 1st press: console "stop" (world saves), Playit agent and
     *    dashboard stop too (explicit Stop overrides claim
     *    keep-alive; Connect free restarts the claim any time).
     *  - Escalation: still alive after 8s -> SIGTERM, after 15s ->
     *    SIGKILL to the JVM pid and its children.
     *  - 2nd press while STOPPING (button stays enabled, labelled
     *    "Force stop"): immediate SIGKILL of JVM + Playit.
     * [keepPlayitForWake] is only for auto-sleep, which needs the
     * tunnel + wake listener alive; a manual Stop never sets it.
     */
    fun stop(force: Boolean = false, keepPlayitForWake: Boolean = false) {
        // Manual Stop invalidates any pending route-fallback /
        // auto-restart relaunch from the current wait thread.
        // Auto-sleep (keepPlayitForWake) must not: its wake path
        // relaunches through ServerService.start() as a new launch.
        if (!keepPlayitForWake) stopGeneration++
        // Manual Stop while already sleeping cancels the wake.
        if (state.sleeping && !keepPlayitForWake) {
            sleeping = false
            WakeProxy.stop()
            WebDashboard.stop()
            stopPlayitForce("stop pressed while sleeping")
            setState(state.copy(phase = Phase.STOPPED, sleeping = false))
            log("Sleep cancelled, server and tunnel stopped.")
            return
        }
        val process = serverProcess
        if (process == null || !process.isAlive) {
            // Preparing/downloading, Playit-only, or already stopped:
            // cancel any pending launch and take everything offline.
            if (state.phase == Phase.PREPARING || state.phase == Phase.STARTING)
                cancelRequested = true
            if (!keepPlayitForWake) {
                WakeProxy.stop()
                WebDashboard.stop()
                stopPlayitForce("stop pressed")
            }
            if (state.phase != Phase.FAILED)
                setState(state.copy(phase = Phase.STOPPED, sleeping = false))
            log("Stopped.")
            return
        }
        if (force || state.phase == Phase.STOPPING) {
            log("Force stop: killing server and Playit now.")
            forceKillServer(process, "force stop pressed")
            if (!keepPlayitForWake) stopPlayitForce("force stop pressed")
            WebDashboard.stop()
            WakeProxy.stop()
            if (!keepPlayitForWake) sleeping = false
            return
        }
        setState(state.copy(phase = Phase.STOPPING))
        log("[PatatasMC] Stopping server (saving world)… press Stop again to force-kill.")
        try {
            // Flush chunks/playerdata to disk first, then stop:
            // console commands run in order, so the world on disk is
            // complete even if the stop itself is slow on a phone.
            if (ready && lastConfig?.engine != Engine.PUMPKIN)
                sendCommand("save-all flush")
            sendCommand("stop")
        } catch (e: Exception) {
            log("Console stop failed (${e.message}); escalating to signals.")
        }
        if (!keepPlayitForWake) stopPlayitForce("stop pressed")
        WebDashboard.stop()
        thread(name = "server-stop") {
            // Graceful window, then SIGTERM, then SIGKILL. Saving a
            // world on phone flash can take longer than the old 8s,
            // and SIGTERM mid-save risks chunk/playerdata loss, so
            // the world gets 20s + 10s before signals. A second
            // Stop press still force-kills immediately.
            if (waitForExit(process, 20_000)) return@thread
            log("Server still stopping after 20s, sending SIGTERM…")
            signalProcess(process, 15) // SIGTERM
            try { process.destroy() } catch (_: Exception) {}
            if (waitForExit(process, 10_000)) return@thread
            log("Server did not stop in 30s, force-killing (SIGKILL)…")
            forceKillServer(process, "stop timeout")
            if (!waitForExit(process, 3_000)) {
                log("Server process still alive after SIGKILL; " +
                    "Android is holding it. Force-stop the app in " +
                    "Android Settings if it does not exit.")
                setState(state.copy(phase = Phase.FAILED,
                    error = "Server would not die; force-stop the app in Android Settings."))
            }
        }
    }

    private fun waitForExit(process: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (process.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(250)
        }
        return !process.isAlive
    }

    /** SIGKILL the server pid and any children it spawned (JVM
     *  helper processes), not just destroyForcibly() -- on Android
     *  that can degrade to a polite destroy the native launcher
     *  JVM ignores while saving/stuck. */
    private fun forceKillServer(process: Process, reason: String) {
        val pid = processPid(process)
        if (pid != null) {
            for (child in childPids(pid)) signalPid(child, 9)
            signalPid(pid, 9)
        }
        try { process.destroyForcibly() } catch (_: Exception) {}
        try { process.destroy() } catch (_: Exception) {}
        log("Force-killed server process${if (pid != null) " (pid $pid)" else ""}: $reason.")
    }

    private fun signalProcess(process: Process, signal: Int) {
        processPid(process)?.let { signalPid(it, signal) }
    }

    private fun signalPid(pid: Int, signal: Int) {
        try {
            android.os.Process.sendSignal(pid, signal)
        } catch (_: Exception) {
            if (signal == 9) try {
                android.os.Process.killProcess(pid)
            } catch (_: Exception) {}
        }
    }

    /** Direct children of [pid] from /proc (ppid field). */
    private fun childPids(pid: Int): List<Int> {
        val children = mutableListOf<Int>()
        try {
            File("/proc").listFiles()
                ?.filter { it.name.all { c -> c.isDigit() } }
                ?.forEach { dir ->
                    try {
                        val stat = File(dir, "stat").readText()
                        val fields = stat.substringAfterLast(") ").split(" ")
                        // fields[0]=state, [1]=ppid (stat fields 3,4)
                        if (fields.getOrNull(1)?.toIntOrNull() == pid)
                            dir.name.toIntOrNull()?.let { children += it }
                    } catch (_: Exception) {}
                }
        } catch (_: Exception) {}
        return children
    }

    /** Explicit user Stop: agent dies even with a claim pending.
     *  The claim can be restarted with Connect free; a Stop button
     *  that keeps things running is worse. Address/claimed state
     *  are kept, so the next start shows Connected immediately. */
    private fun stopPlayitForce(reason: String) {
        if (playitWanted || playitProcess != null || playitCliProcess != null ||
            state.claimPending)
            log("Stopping Playit agent ($reason).")
        stopPlayit()
    }

    fun sendCommand(command: String) {
        val writer = serverStdin ?: throw IllegalStateException("Server is not running")
        // One command per send: an embedded CR/LF (pasted text in
        // the console field, dashboard POST, or a level-name with
        // a newline smuggled into the Chunky line) would otherwise
        // run every extra line as its own console command. Keep
        // only the first non-blank line and say so in the log.
        // Bound the paste before splitting: a multi-MB clipboard
        // dump would otherwise be split into lines and written
        // whole to the server stdin, stalling the console thread.
        // 16k chars is far above any hand-typed command (long
        // give/tellraw NBT included); longer input is a paste
        // accident, so reject it whole instead of truncating a
        // command into a different one.
        if (command.length > 16384)
            throw IllegalArgumentException(
                "Command too long (${command.length} chars, max 16384)")
        val lines = command.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val single = lines.firstOrNull()
            ?: throw IllegalArgumentException("Empty command")
        // Other control chars (NUL, ESC, ...) have no place in a
        // console command and can corrupt the server terminal
        // parsing; tab stays (argument separator). isISOControl
        // also covers DEL and the C1 range (incl. NEL U+0085),
        // which a plain `it < ' '` check missed; U+2028/U+2029
        // are line separators some terminals split on, and the
        // bidi overrides / BOM would only spoof the echoed log
        // line. ZWJ (U+200D) stays: emoji in say/tellraw need it.
        if (single.any {
                (it.isISOControl() && it != '\t') ||
                    it == '\u2028' || it == '\u2029' || it == '\uFEFF' ||
                    it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
            })
            throw IllegalArgumentException(
                "Command contains control characters")
        // Same lock as the auto-TPS probe: UI, dashboard thread
        // and stop can all send at once, and unsynchronised
        // write/newLine/flush triples interleave into merged or
        // split console lines.
        synchronized(writer) {
            writer.write(single)
            writer.newLine()
            writer.flush()
        }
        log("> $single")
        if (lines.size > 1)
            log("[PatatasMC] Ignored ${lines.size - 1} extra line(s): " +
                "one console command at a time.")
    }

    /**
     * Start Chunky pre-generation around spawn (0,0) on the running
     * server: select world, centre, radius (blocks), start. Returns
     * false when the server is not Running yet -- caller then makes
     * sure Chunky is selected for install on next start instead.
     * Chunky itself reports progress/%/ETA in the console; running it
     * while friends play is heavy on a phone, so the UI warns first.
     */
    fun startChunkyPreload(context: Context, radiusBlocks: Int): Boolean {
        if (state.phase != Phase.RUNNING || serverStdin == null) return false
        val radius = radiusBlocks.coerceIn(100, 5000)
        // World name from server.properties level-name (import may
        // have patched it); default "world".
        val levelName = try {
            File(Paths.serverDir(context), "server.properties")
                .takeIf { it.exists() }?.readLines()
                ?.firstOrNull { it.startsWith("level-name=") }
                ?.substringAfter("=")?.trim()?.ifBlank { null }
        } catch (_: Exception) { null } ?: "world"
        return try {
            sendCommand("chunky world $levelName")
            sendCommand("chunky center 0 0")
            sendCommand("chunky radius $radius")
            sendCommand("chunky start")
            log("[PatatasMC] Chunky pre-generating radius $radius blocks " +
                "around spawn in '$levelName'. Progress in console; " +
                "'chunky cancel' in console stops it.")
            true
        } catch (e: Exception) {
            log("[PatatasMC] Chunky start failed: ${e.message} " +
                "(is Chunky installed? Plugins -> Chunky, then restart)")
            false
        }
    }

    /** Connect-free entry point: agent can run (and be claimed) even
     *  with the Minecraft server stopped. */
    fun ensurePlayit(context: Context) {
        appContext = context.applicationContext
        playitStandalone = true
        loadStoredPlayit(context)
        startPlayit(context)
    }

    /**
     * Playit supervisor (0.1.10). Owns playitd + playit-cli setup and
     * keeps both alive/reconnecting while [playitWanted]:
     *  - setup CLI is NOT killed after 90s any more. It polls
     *    claim_exchange; killing it abandoned the claim while the
     *    browser page kept checking every 5s -> "Agent is offline".
     *    A generous 30 min cap only restarts setup with a fresh link;
     *    the daemon is never touched by a setup timeout.
     *  - daemon exit (crash/killed) -> backoff relaunch (reconnect),
     *    same socket/secret paths, claim page comes back by itself.
     *  - setup exit before claimed -> backoff rerun, fresh claim link.
     * Only stopPlayit() (explicit Stop with no claim pending) ends it.
     */
    private fun startPlayit(context: Context) {
        loadStoredPlayit(context)
        var generation = 0
        var supervisorStarted = false
        var revive: PlayitSetupParams? = null
        synchronized(playitLock) {
            playitWanted = true
            if (playitSupervisorAlive) {
                // Daemon alive but the setup thread gave up while
                // still unclaimed: relaunch setup against the same
                // daemon instead of dead-ending on a stale claim
                // link. Generation/process identity checks keep a
                // Stop->Start race from reviving stale setup (the
                // supervisor finally-block spawns the new
                // generation in that case).
                val params = playitSetupParams
                if (!playitSetupDone && !playitSetupAlive && params != null &&
                    params.generation == playitGeneration &&
                    params.process === playitProcess && params.process.isAlive) {
                    playitSetupAlive = true
                    playitSetupOwner = params.process
                    revive = params
                }
            } else {
                playitSupervisorAlive = true
                supervisorStarted = true
                // Capture inside the lock: stopPlayit() bumps the
                // generation under the same lock (Stop->Start race).
                generation = playitGeneration
            }
        }
        revive?.let { params ->
            log("Playit setup: retrying claim (agent stayed online).")
            // Drop the stale link from the dead setup run (keep
            // pending so the service stays): the button then waits
            // for and auto-opens the fresh link instead of sending
            // the user back to the expired claim page.
            if (state.claimUrl != null)
                setState(state.copy(claimUrl = null, claimPending = true))
            thread(name = "playit-setup") {
                try { runPlayitSetup(context, params) }
                finally { finishPlayitSetup(params.process) }
            }
            return
        }
        if (!supervisorStarted) return
        thread(name = "playit-supervisor") {
            var attempt = 0
            try {
                while (playitWanted && generation == playitGeneration) {
                    try {
                        runPlayitOnce(context, generation) { attempt = 0 }
                    } catch (e: Exception) {
                        if (playitWanted && generation == playitGeneration)
                            log("Playit tunnel failed: ${e.message}")
                    }
                    if (!playitWanted || generation != playitGeneration) break
                    attempt++
                    if (attempt >= 10) {
                        // Crash-loop cap: 10 straight unhealthy exits
                        // (healthy 60s resets the counter). Stop
                        // burning battery; Play/Connect retries.
                        log("Playit agent kept crashing — giving up " +
                            "for now to save battery. Check internet, " +
                            "then press Play or Connect free to retry.")
                        synchronized(playitLock) {
                            if (generation == playitGeneration)
                                playitWanted = false
                        }
                        break
                    }
                    val waitSec = minOf(30, 2 shl minOf(attempt, 4))
                    log("Playit agent offline — reconnecting in ${waitSec}s. " +
                        "Keep the claim page open, it updates by itself.")
                    setState(state.copy(playitOnline = false))
                    var slept = 0
                    while (slept < waitSec * 1000 && playitWanted &&
                        generation == playitGeneration) {
                        Thread.sleep(250); slept += 250
                    }
                }
            } finally {
                // This thread is the only supervisor (startPlayit
                // returns while alive), so always clear the flag:
                // after Stop->Start the generation has moved on,
                // and the old same-generation check left it stuck
                // true with no supervisor running, so Playit could
                // never restart. If that Start already asked for
                // the agent again, spawn the new supervisor now.
                val restart = synchronized(playitLock) {
                    playitSupervisorAlive = false
                    playitWanted && generation != playitGeneration
                }
                setState(state.copy(playitOnline = false))
                if (restart) startPlayit(context)
            }
        }
    }

    /** One daemon lifetime. Returns when the daemon exits; the
     *  supervisor then reconnects. [onHealthy] resets backoff. */
    private fun runPlayitOnce(context: Context, generation: Int, onHealthy: () -> Unit) {
        // 0.1.7: bundled libplayit.so is playitd, the DAEMON, not the
        // old all-in-one agent. Explicit app-private paths (default
        // /run + /etc do not exist in an app sandbox) and bundled
        // playit-cli `setup` against the socket prints the claim link.
        val playit = Installer.ensurePlayit(context, ::log)
        val cli = Installer.ensurePlayitCli(context, ::log)
        // Stop (or Stop->Connect) during a slow ensure/download:
        // playitProcess was still null, so stopPlayit() killed
        // nothing. Without this check the daemon below would start
        // AFTER the Stop and stay online, and on Stop->Connect its
        // stale generation would make the IPC/setup loops exit at
        // once while waitFor() blocks the supervisor forever, so
        // the claim/address could never arrive. Returning lets the
        // supervisor finally-block spawn the new generation.
        if (!playitWanted || generation != playitGeneration) return
        val home = File(Paths.binDir(context), "playit-home").apply { mkdirs() }
        val socket = File(home, "playitd.sock")
        val secret = File(home, "playit.toml")
        val logFile = File(home, "playitd.log")
        // Daemon log is never rotated by playitd itself: cap it
        // before each start so months of restarts cannot fill the
        // phone. Keep one .old generation for crash diagnosis;
        // parsePlayitLogFile only ever tail-reads the live file.
        try {
            if (logFile.length() > 5L * 1024 * 1024) {
                val old = File(home, "playitd.log.old")
                old.delete()
                if (!logFile.renameTo(old)) logFile.delete()
            }
        } catch (_: Exception) {}
        socket.delete() // stale socket from a killed daemon
        writePlayitResolver(context, home)
        // A provisioned secret means this agent was already claimed;
        // never re-run setup / issue a new claim link then. (Size
        // only -- the secret itself is never read or logged.)
        if (secret.length() > 10) {
            playitSetupDone = true
            Prefs.savePlayitClaimed(context, true)
            setState(state.copy(
                playitClaimed = true, claimPending = false, claimUrl = null,
                address = state.playitAddress ?: state.address))
        }
        log("Starting Playit tunnel…")
        val process = NativeExec.start(
            listOf(
                playit.absolutePath,
                "--socket-path", socket.absolutePath,
                "--secret-path", secret.absolutePath,
                "--log-path", logFile.absolutePath
            ),
            home,
            mapOf("HOME" to home.absolutePath)
        )
        // Publish under playitLock, rechecking the generation:
        // stopPlayit() bumps it under the same lock, so either the
        // assignment happens first (Stop then sees and kills this
        // process) or the bump happened first and this just-started
        // daemon is stale and must die here instead of leaking.
        val stale = synchronized(playitLock) {
            if (playitWanted && generation == playitGeneration) {
                playitProcess = process; false
            } else true
        }
        if (stale) {
            process.destroyForcibly()
            process.waitFor()
            return
        }
        thread(name = "playit-daemon-output") {
            try {
                process.inputStream.bufferedReader().forEachLine { handlePlayitLine(it) }
            } catch (_: Exception) {}
        }
        var waited = 0
        while (!socket.exists() && process.isAlive && waited < 15_000) {
            Thread.sleep(250); waited += 250
        }
        if (!socket.exists()) {
            log("Playit daemon did not create its socket; restarting it.")
            process.destroyForcibly()
            process.waitFor()
            if (playitProcess === process) playitProcess = null
            return
        }
        // Backoff resets only after 60s alive: a daemon that makes
        // its socket then dies must not loop every ~4s forever.
        thread(name = "playit-healthy") {
            Thread.sleep(60_000)
            if (process.isAlive && generation == playitGeneration) onHealthy()
        }
        setState(state.copy(playitOnline = true))
        log("Playit agent online. " + if (playitSetupDone)
            "Already linked to your Playit account."
            else "Open the Connect free link to link it (free account, once).")
        // The daemon stdout/log does not reliably print the public
        // tunnel address (phone: lotion-strike.tun.ply.gg existed in
        // the dashboard while the app showed LAN). The IPC subscribe
        // snapshot/events carry TunnelState.display_address +
        // destination -- read those directly, and also scan the
        // daemon log file as a fallback.
        parsePlayitLogFile(logFile)
        thread(name = "playit-ipc") {
            monitorPlayitIpc(context, socket, process, generation)
        }

        // Setup loop runs beside the daemon: claim can take minutes
        // (sign-up in browser), so no short kill. 30 min cap restarts
        // setup only, with a fresh link; daemon stays online.
        val setupParams = PlayitSetupParams(
            cli, socket, secret, home, process, generation)
        playitSetupParams = setupParams
        val setupThread = if (!playitSetupDone) {
            synchronized(playitLock) {
                playitSetupAlive = true
                playitSetupOwner = process
            }
            thread(name = "playit-setup") {
                try { runPlayitSetup(context, setupParams) }
                finally { finishPlayitSetup(process) }
            }
        } else null

        val code = process.waitFor()
        if (playitProcess === process) playitProcess = null
        setState(state.copy(playitOnline = false))
        playitCliProcess?.destroyForcibly()
        setupThread?.join(3000)
        if (playitWanted && generation == playitGeneration)
            log("Playit agent exited (code $code).")
    }

    /** Clear the setup-alive flag only if this daemon still owns
     *  it: an old setup thread finishing after a daemon restart
     *  must not mark the new daemon's setup dead (that would let
     *  Connect free spawn a duplicate setup CLI). */
    private fun finishPlayitSetup(owner: Process) {
        synchronized(playitLock) {
            if (playitSetupOwner === owner) playitSetupAlive = false
        }
    }

    /** Claim setup loop for one daemon lifetime. Also relaunched
     *  by startPlayit() after it gave up, while the daemon lives. */
    private fun runPlayitSetup(context: Context, params: PlayitSetupParams) {
        val process = params.process
        val generation = params.generation
        val socket = params.socket
        val secret = params.secret
        val home = params.home
        // Resolve again on revival: cli may have been missing when
        // the daemon started, and Connect free must still retry.
        val cli = params.cli ?: Installer.ensurePlayitCli(context, ::log)
        if (cli == null) {
            log("Playit setup unavailable: bundled playit-cli missing; " +
                "agent stays online. Press Connect free to retry.")
            return
        }
        run {
            var setupAttempt = 0
            while (playitWanted && generation == playitGeneration &&
                process.isAlive && !playitSetupDone) {
                try {
                    log("Playit setup: checking claim…")
                    val cliProcess = NativeExec.start(
                        listOf(cli.absolutePath, "--socket-path", socket.absolutePath, "setup"),
                        home,
                        mapOf("HOME" to home.absolutePath, "TERM" to "dumb", "NO_COLOR" to "1")
                    )
                    playitCliProcess = cliProcess
                    val cliReader = thread(name = "playit-cli-output") {
                        try {
                            cliProcess.inputStream.bufferedReader().forEachLine { handlePlayitLine(it) }
                        } catch (_: Exception) {}
                    }
                    // Poll instead of one long waitFor: detect claim
                    // completion via provisioned secret even if the
                    // CLI lingers, and enforce the 30 min cap.
                    val deadline = System.currentTimeMillis() + 30 * 60_000L
                    var finished = false
                    while (System.currentTimeMillis() < deadline) {
                        if (cliProcess.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                            finished = true; break
                        }
                        if (!playitWanted || generation != playitGeneration || !process.isAlive) break
                        if (secret.length() > 10) { markPlayitClaimed(); break }
                    }
                    if (!finished && cliProcess.isAlive) {
                        // Cap or shutdown: stop ONLY the setup CLI.
                        // Daemon/agent stays online for the claim page.
                        cliProcess.destroyForcibly()
                        if (playitWanted && generation == playitGeneration &&
                            process.isAlive && !playitSetupDone)
                            log("Playit claim link expired after 30 min — " +
                                "issuing a fresh link, agent stays online.")
                    }
                    cliReader.join(2000)
                    if (playitCliProcess === cliProcess) playitCliProcess = null
                    if (finished && cliProcess.exitValue() == 0) {
                        markPlayitClaimed()
                        log("Playit setup finished. Create a Minecraft Java " +
                            "tunnel to 127.0.0.1:25565 in the Playit dashboard " +
                            "(and UDP + TCP 19132 tunnels for Bedrock; " +
                            "Playit free allows 4 ports, so voice chat " +
                            "then needs Premium or no voice tunnel).")
                        break
                    }
                    if (playitSetupDone) break
                } catch (e: Exception) {
                    if (playitWanted && generation == playitGeneration)
                        log("Playit setup failed: ${e.message}")
                }
                if (!playitWanted || generation != playitGeneration ||
                    !process.isAlive || playitSetupDone) break
                setupAttempt++
                if (setupAttempt >= 5) {
                    // Break the claim loop: setup kept failing/exiting
                    // without claiming. Daemon + server stay up; the
                    // user can retry explicitly with Connect free.
                    log("Playit setup did not finish after 5 tries; " +
                        "stopping setup retries (server and agent stay " +
                        "online). Press Connect free to try again.")
                    // Keep claimUrl + pending so button stays
                    // "Finish Playit claim" while link is valid.
                    if (state.claimUrl != null)
                        setState(state.copy(claimPending = true))
                    break
                }
                val waitSec = minOf(60, 15 shl minOf(setupAttempt - 1, 2))
                log("Playit setup retry in ${waitSec}s (agent stays online).")
                var slept = 0
                while (slept < waitSec * 1000 && playitWanted &&
                    generation == playitGeneration && process.isAlive) {
                    Thread.sleep(250); slept += 250
                }
            }
        }
    }

    private fun markPlayitClaimed() {
        // IPC "running" events call this repeatedly: once claimed,
        // do not rewrite prefs / re-notify listeners every event.
        if (playitSetupDone && state.playitClaimed && !state.claimPending &&
            state.claimUrl == null) return
        val already = playitSetupDone && state.playitClaimed && !state.claimPending
        playitSetupDone = true
        appContext?.let { Prefs.savePlayitClaimed(it, true) }
        setState(state.copy(
            playitClaimed = true, claimPending = false, claimUrl = null,
            address = state.playitAddress ?: state.address))
        if (!already) log("Playit agent linked to your account. Agent stays online " +
            "while the server runs; press Stop to take it offline.")
    }

    /** Record a public tunnel address: state + prefs, display wins
     *  over LAN, and seeing one proves the agent is claimed.
     *  Regex/log fallback ONLY (audit Bug D): the text carries no
     *  port/protocol, so a Bedrock/voice tunnel address must never
     *  land in the Java slot. It may only fill an empty slot before
     *  IPC has spoken; IPC + stored prefs are authoritative. */
    private fun recordPlayitAddress(raw: String) {
        val address = raw.trim().trim(',', ';', '"', '\'', '(', ')', '[', ']')
        if (address.isBlank() || address.contains("://")) return
        if (playitIpcConfirmed) return
        val existing = state.playitAddress
        if (existing != null && existing != address) return
        if (existing == address && state.playitClaimed && !state.claimPending) {
            playitSetupDone = true
            return
        }
        val changed = state.playitAddress != address
        playitSetupDone = true
        appContext?.let { Prefs.savePlayitAddress(it, address) }
        setState(state.copy(
            playitAddress = address, address = address,
            playitClaimed = true, claimPending = false, claimUrl = null))
        if (changed) log("Playit public address: $address — friends join with this.")
    }

    /** Stop the agent only when no claim is pending. While the claim
     *  page is open the agent must stay online even if the Minecraft
     *  server stopped/crashed -- otherwise the page flips to
     *  "Agent is offline" and the claim can never complete. */
    private fun maybeStopPlayit(reason: String) {
        if (state.claimPending && playitStandalone) {
            log("Keeping Playit agent online for the claim page " +
                "($reason). Finish the claim, then press Stop to take it offline.")
            return
        }
        if (state.claimPending) {
            // Server exited/failed mid-claim: do not leave agent +
            // service looping forever behind a FAILED server. The
            // claim restarts cleanly from Connect free.
            log("Stopping Playit agent ($reason); claim was still " +
                "pending -- press Connect free to restart it. " +
                "The server does not need the tunnel to boot.")
        }
        if (playitWanted || playitProcess != null || playitCliProcess != null)
            log("Stopping Playit agent ($reason).")
        stopPlayit()
    }

    // Playit log dedupe state. Daemon stdout and setup-CLI stdout
    // call handlePlayitLine concurrently, so every check-and-set
    // below runs under playitLogLock (volatile alone let both
    // threads pass a throttle check and double-log, and lost
    // suppressed-count increments).
    private val playitLogLock = Any()
    private val playitClaimRegex =
        Regex("https://playit\\.gg/claim/[A-Za-z0-9_-]+")
    private val playitDigitsRegex = Regex("\\d+")
    /** Normalized line -> [lastLoggedMs, suppressedSince]. */
    private val playitLineSeen = HashMap<String, LongArray>()
    @Volatile private var playitClaimLogAtMs: Long = 0
    @Volatile private var playitErrorLogAtMs: Long = 0
    @Volatile private var playitErrorSuppressed: Int = 0

    /** Static-musl Playit reads /etc/resolv.conf, which Android does not
     *  have (bionic uses netd), so DNS to api.playit.gg failed in a loop.
     *  Bundled binaries are string-patched to read ./resolv.conf and
     *  ./hosts from their working directory; write real Android DNS
     *  servers there, with public fallbacks. */
    private fun writePlayitResolver(context: Context, home: File) {
        val dns = linkedSetOf<String>()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getLinkProperties(cm.activeNetwork)?.dnsServers?.forEach {
                it.hostAddress?.let { a -> dns += a }
            }
        } catch (_: Exception) {}
        dns += listOf("8.8.8.8", "1.1.1.1", "9.9.9.9")
        File(home, "resolv.conf").writeText(
            dns.joinToString("\n") { "nameserver $it" } + "\n")
        File(home, "hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
        log("Playit DNS: ${dns.joinToString(", ")}")
    }

    private fun handlePlayitLine(line: String) {
        synchronized(playitLogLock) { handlePlayitLineLocked(line) }
    }

    private fun handlePlayitLineLocked(line: String) {
        val lower = line.lowercase()
        val claim = playitClaimRegex.find(line)?.value
        // Phone 2026-12-30: setup CLI alternates two claim lines, so
        // consecutive-only dedupe never fired and console flooded.
        // One note per 5 min (immediately for a fresh link, so a
        // re-issued claim is never silently swallowed); state is
        // only re-notified when the link/pending flag changes.
        if (claim != null || "open this link to finish" in lower) {
            val isNewLink = claim != null && claim != lastClaimUrlSeen
            if (claim != null) lastClaimUrlSeen = claim
            if (claim != null && !state.playitClaimed && !playitSetupDone &&
                (state.claimUrl != claim || !state.claimPending))
                setState(state.copy(claimUrl = claim, claimPending = true))
            val now = System.currentTimeMillis()
            if (!state.playitClaimed &&
                (isNewLink || now - playitClaimLogAtMs > 5 * 60_000L)) {
                playitClaimLogAtMs = now
                log("[playit] Claim link ready — tap Finish Playit " +
                    "claim (repeats hidden).")
            }
            return
        }
        // Repeated ClientError/Io code 103 while claim polling:
        // show once a minute, count the rest.
        if ("clienterror" in lower || "code: 103" in lower) {
            val now = System.currentTimeMillis()
            if (now - playitErrorLogAtMs > 60_000L) {
                val extra = if (playitErrorSuppressed > 0)
                    " (+$playitErrorSuppressed repeats hidden)" else ""
                playitErrorLogAtMs = now; playitErrorSuppressed = 0
                log("[playit] Connection hiccup while claiming; " +
                    "agent keeps retrying$extra.")
            } else playitErrorSuppressed++
            return
        }
        // State effects before log dedupe: a repeat whose log line
        // is suppressed must still apply claimed/address parsing.
        if (!state.playitClaimed && ("already claimed" in lower ||
                "already setup" in lower || "already set up" in lower ||
                "already registered" in lower || "agent is claimed" in lower)) {
            markPlayitClaimed()
        }
        parsePlayitAddressFromText(line)?.let { recordPlayitAddress(it) }
        // Normalized repeat suppression (60s): consecutive-only
        // dedupe missed A/B/A/B alternation and lines that differ
        // only by timestamp/retry count. Digits and the claim code
        // are folded into the key; the log itself never carries
        // the claim URL (bearer link, screenshot-safe).
        val key = line.lowercase()
            .replace(playitClaimRegex, "<claim>")
            .replace(playitDigitsRegex, "#").trim()
        val now = System.currentTimeMillis()
        val seen = playitLineSeen[key]
        if (seen != null && now - seen[0] < 60_000L) {
            seen[1]++
            return
        }
        val extra = if (seen != null && seen[1] > 0)
            " (+${seen[1]} repeats hidden)" else ""
        if (playitLineSeen.size > 64) playitLineSeen.clear()
        playitLineSeen[key] = longArrayOf(now, 0)
        log("[playit] " + line.replace(playitClaimRegex,
            "https://playit.gg/claim/<hidden>") + extra)
    }

    /**
     * Public tunnel addresses are NOT only *.playit.gg. The test
     * phone's Minecraft Java tunnel is lotion-strike.tun.ply.gg, and
     * Playit also assigns *.ply.gg / *.joinmc.link and paid domains
     * like *.playit.pub/.game/.cafe. Match the known free suffixes
     * (with optional port); the IPC parser below is authoritative and
     * accepts any display_address for the 25565 tunnel.
     */
    private fun parsePlayitAddressFromText(text: String): String? {
        if (text.contains("/claim/") || text.contains("api.playit.gg")) return null
        // This fallback feeds the JAVA slot only, and
        // recordPlayitAddress persists the first address and then
        // refuses a different one. A Bedrock (19132) or voice
        // (24454) tunnel line in the daemon log/stdout would land
        // in the Java slot, be saved, and block the real Java
        // address until IPC confirms. The IPC parser is
        // authoritative and port-aware; this text fallback must
        // stay conservative and skip non-Java tunnel lines.
        val lower = text.lowercase()
        if ("19132" in lower || "24454" in lower ||
            "bedrock" in lower || "voice" in lower) return null
        val match = Regex(
            "(?i)\\b[a-z0-9][a-z0-9-]*\\.(?:tun\\.ply\\.gg|ply\\.gg|" +
                "[a-z0-9-]+\\.playit\\.gg|playit\\.(?:gg|pub|game|cafe|quest|city|fan|buzz|ooo)|" +
                "[a-z0-9-]+\\.joinmc\\.link)(?::\\d{1,5})?\\b"
        ).find(text)?.value?.lowercase() ?: return null
        if (match.startsWith("api.") || match == "playit.gg") return null
        return match
    }

    /** Scan the daemon log file (it may contain tunnel lines stdout
     *  never showed). Bounded tail read; never logs the secret. */
    private fun parsePlayitLogFile(logFile: File) {
        try {
            if (!logFile.exists() || logFile.length() == 0L) return
            // Bounded tail only: daemon log is never rotated, whole-
            // file readLines() on a 4GB phone is an OOM/slow-start risk.
            val tailBytes = 256L * 1024
            val text = java.io.RandomAccessFile(logFile, "r").use { raf ->
                val start = maxOf(0L, raf.length() - tailBytes)
                raf.seek(start)
                val buf = ByteArray((raf.length() - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
            for (line in text.lines().takeLast(300))
                parsePlayitAddressFromText(line)?.let {
                    recordPlayitAddress(it)
                }
        } catch (_: Exception) {}
    }

    /**
     * Playit IPC subscribe client (protocol v3, bundled agent 2.1.1):
     * line-delimited JSON over the daemon's Unix socket. Server sends
     * a hello, we send {"ipc_version":N,"request_id":1,"request":
     * {"type":"subscribe"}}, then a snapshot + lifecycle events whose
     * tunnels[] carry display_address + destination. Pick the enabled
     * tunnel pointing at local port 25565 (Minecraft Java); fall back
     * to the first enabled tunnel. Generic JSON walk (org.json) so a
     * protocol tweak does not break parsing, and any failure just
     * leaves the log/regex fallback in charge.
     */
    private fun monitorPlayitIpc(
        context: Context, socket: File, process: Process, generation: Int
    ) {
        var attempt = 0
        while (playitWanted && generation == playitGeneration && process.isAlive) {
            var local: LocalSocket? = null
            try {
                local = LocalSocket()
                local.connect(LocalSocketAddress(
                    socket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                local.soTimeout = 60_000
                val reader = BufferedReader(InputStreamReader(local.inputStream))
                val writer = local.outputStream.bufferedWriter()
                var ipcVersion = 3
                var subscribed = false
                attempt = 0
                while (playitWanted && generation == playitGeneration &&
                    process.isAlive) {
                    val line = try { reader.readLine() } catch (_: Exception) { null }
                        ?: break
                    if (line.isBlank()) continue
                    // Hello carries the daemon IPC version; echo it back
                    // in the subscribe request instead of hard-coding.
                    Regex("\"ipc_version\"\\s*:\\s*(\\d+)").find(line)?.let {
                        ipcVersion = it.groupValues[1].toIntOrNull() ?: ipcVersion
                    }
                    if (!subscribed && line.contains("\"hello\"")) {
                        writer.write(
                            "{\"ipc_version\":$ipcVersion,\"request_id\":1," +
                                "\"request\":{\"type\":\"subscribe\"}}\n")
                        writer.flush()
                        subscribed = true
                        continue
                    }
                    handlePlayitIpcLine(line)
                }
            } catch (e: Exception) {
                if (playitWanted && generation == playitGeneration && process.isAlive &&
                    !playitIpcFailureLogged) {
                    playitIpcFailureLogged = true
                    log("Playit address check via IPC failed (${e.message}); " +
                        "using stored/log address if available.")
                }
            } finally {
                try { local?.close() } catch (_: Exception) {}
            }
            if (!playitWanted || generation != playitGeneration || !process.isAlive) break
            attempt++
            val waitMs = minOf(30_000L, 2_000L shl minOf(attempt, 4))
            var slept = 0L
            while (slept < waitMs && playitWanted &&
                generation == playitGeneration && process.isAlive) {
                Thread.sleep(250); slept += 250
            }
        }
    }

    /** Protocol of one IPC tunnel object: "tcp", "udp", "both", or
     *  null when the object carries no recognisable protocol hint.
     *  The exact IPC field name is not phone-confirmed yet, so scan
     *  every string value (except address/destination/name/id, which
     *  could contain misleading substrings) for tcp/udp or the
     *  Playit game types minecraft-java (TCP) / minecraft-bedrock
     *  and voice (UDP). Null = unknown, caller keeps old behaviour. */
    private fun playitTunnelProtocol(tunnel: org.json.JSONObject): String? {
        val hints = mutableListOf<String>()
        fun walk(key: String, value: Any?) {
            when (value) {
                is org.json.JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k !in setOf("display_address", "destination",
                                "name", "id", "tunnel_id"))
                            walk(k, value.opt(k))
                    }
                }
                is org.json.JSONArray ->
                    for (i in 0 until value.length()) walk(key, value.opt(i))
                is String -> hints += value.lowercase()
                is Number -> if ("proto" in key.lowercase()) {
                    if (value.toInt() == 6) hints += "tcp"
                    if (value.toInt() == 17) hints += "udp"
                }
                is Boolean -> if (value) {
                    val k = key.lowercase()
                    if (k == "udp" || k == "is_udp") hints += "udp"
                    if (k == "tcp" || k == "is_tcp") hints += "tcp"
                }
            }
        }
        walk("", tunnel)
        val text = hints.joinToString(" ")
        val tcp = Regex("(?<![a-z])tcp(?![a-z])").containsMatchIn(text) ||
            Regex("minecraft[-_ ]?java").containsMatchIn(text)
        val udp = Regex("(?<![a-z])udp(?![a-z])").containsMatchIn(text) ||
            Regex("minecraft[-_ ]?bedrock").containsMatchIn(text) ||
            Regex("(?<![a-z])bedrock(?![a-z])").containsMatchIn(text) ||
            Regex("(?<![a-z])voice(?![a-z])").containsMatchIn(text)
        return when {
            tcp && udp -> "both"
            tcp -> "tcp"
            udp -> "udp"
            Regex("(?<![a-z])both(?![a-z])").containsMatchIn(text) -> "both"
            else -> null
        }
    }

    /** Extract tunnel address + claimed/pending state from one IPC
     *  JSON line. Never logs the raw line (it can carry account data). */
    private fun handlePlayitIpcLine(line: String) {
        try {
            val root = org.json.JSONObject(line)
            val tunnels = mutableListOf<org.json.JSONObject>()
            var sawTunnelsArray = false
            fun walk(value: Any?) {
                when (value) {
                    is org.json.JSONObject -> {
                        if (value.has("display_address") && value.has("destination"))
                            tunnels += value
                        if (value.opt("tunnels") is org.json.JSONArray)
                            sawTunnelsArray = true
                        val keys = value.keys()
                        while (keys.hasNext()) walk(value.opt(keys.next()))
                    }
                    is org.json.JSONArray ->
                        for (i in 0 until value.length()) walk(value.opt(i))
                }
            }
            walk(root)
            val enabled = tunnels.filter { !it.optBoolean("is_disabled", false) }
            // An authoritative empty tunnels[] after claim means every
            // tunnel was deleted: clear stale stored addresses too.
            if (tunnels.isNotEmpty() ||
                (sawTunnelsArray && (playitSetupDone || state.playitClaimed))) {
                // Per-port addresses; NO first-enabled fallback (a
                // Bedrock/voice tunnel must never pose as Java).
                // Protocol must match too (audit Bug E): Java 25565
                // is TCP, Bedrock 19132 / voice 24454 are UDP. A
                // tunnel whose IPC object says the opposite protocol
                // (e.g. NetherNet TCP 19132 signaling) never fills
                // the slot; unknown protocol shape stays accepted
                // (field names unconfirmed on phone) but an exact
                // protocol match always wins over an unknown one.
                fun addrFor(port: String, proto: String): String? {
                    val candidates = enabled.filter {
                        val dest = it.optString("destination").trim()
                        dest.substringAfterLast(":") == port &&
                            (dest.startsWith("127.0.0.1:") ||
                             dest.startsWith("localhost:") ||
                             dest.startsWith("[::1]:"))
                    }
                    val pick = candidates.firstOrNull {
                        val p = playitTunnelProtocol(it)
                        p == proto || p == "both"
                    } ?: candidates.firstOrNull {
                        playitTunnelProtocol(it) == null
                    }
                    return pick?.optString("display_address")?.trim()
                        ?.takeIf { it.isNotBlank() }
                }
                fun wrongProtoOnly(port: String, proto: String): Boolean {
                    val candidates = enabled.filter {
                        val dest = it.optString("destination").trim()
                        dest.substringAfterLast(":") == port &&
                            (dest.startsWith("127.0.0.1:") ||
                             dest.startsWith("localhost:") ||
                             dest.startsWith("[::1]:"))
                    }
                    return candidates.isNotEmpty() && candidates.all {
                        val p = playitTunnelProtocol(it)
                        p != null && p != proto && p != "both"
                    }
                }
                val java = addrFor("25565", "tcp")
                val bedrock = addrFor("19132", "udp")
                // NetherNet signaling half (audit Bug A). Unknown
                // protocol shape matches both addrFor calls, so no
                // false "missing TCP" warning until IPC field names
                // are phone-confirmed; an explicit UDP-only tunnel
                // correctly leaves this null.
                val bedrockTcp = addrFor("19132", "tcp")
                val voice = addrFor("24454", "udp")
                playitIpcConfirmed = true
                val changed = java != state.playitAddress ||
                    bedrock != state.playitBedrockAddress ||
                    bedrockTcp != lastPlayitBedrockTcpAddress ||
                    voice != state.playitVoiceAddress
                lastPlayitBedrockTcpAddress = bedrockTcp
                playitSetupDone = true
                // Repeated identical snapshots must not rewrite
                // prefs / re-notify UI+service listeners each time.
                if (changed || !state.playitClaimed || state.claimPending ||
                    state.claimUrl != null ||
                    state.address != (java ?: state.lanAddress)) {
                    appContext?.let {
                        Prefs.savePlayitPortAddresses(it, java, bedrock, voice)
                    }
                    setState(state.copy(
                        playitAddress = java,
                        playitBedrockAddress = bedrock,
                        playitVoiceAddress = voice,
                        address = java ?: state.lanAddress,
                        playitClaimed = true, claimPending = false,
                        claimUrl = null))
                }
                if (changed) log(
                    "Playit tunnels: Java ${java ?: if (
                        wrongProtoOnly("25565", "tcp"))
                        "none — the 25565 tunnel is UDP, Java needs " +
                            "a TCP tunnel to 127.0.0.1:25565"
                    else "none — create a Minecraft Java tunnel to " +
                        "127.0.0.1:25565 in the Playit dashboard"}" +
                        (bedrock?.let {
                            " · Bedrock $it" +
                                if (bedrockTcp == null)
                                    " · Bedrock outside also needs a " +
                                        "TCP 19132 tunnel (signaling)"
                                else ""
                        } ?: if (wrongProtoOnly("19132", "udp"))
                                " · Bedrock: the 19132 tunnel is TCP " +
                                    "only, Bedrock needs a UDP 19132 " +
                                    "tunnel too"
                            else " · Bedrock outside needs its own UDP " +
                                "and TCP 19132 tunnels") +
                        (voice?.let { " · Voice $it" } ?: ""))
                return
            }
            // No tunnel yet: lifecycle tells us claimed vs waiting.
            when {
                line.contains("\"waiting_for_secret\"") ->
                    if (!state.playitClaimed && !state.claimPending)
                        setState(state.copy(claimPending = true))
                line.contains("\"running\"") && playitSetupDone ->
                    markPlayitClaimed()
            }
        } catch (_: Exception) {
            // Not JSON / shape changed: regex fallback on the same line.
            parsePlayitAddressFromText(line)?.let { recordPlayitAddress(it) }
        }
    }

    /** Intentional, final agent stop. Bumping the generation makes
     *  supervisor/setup loops exit instead of reconnecting. */
    private fun stopPlayit() {
        synchronized(playitLock) {
            playitWanted = false
            playitGeneration++
        }
        // Fresh claim on next Connect: stale dedupe timestamps
        // would swallow its first claim/error notes, and stale
        // setup params must never revive against a dead daemon.
        playitSetupParams = null
        synchronized(playitLogLock) {
            playitLineSeen.clear()
            playitClaimLogAtMs = 0
            playitErrorLogAtMs = 0
            playitErrorSuppressed = 0
            lastClaimUrlSeen = null
        }
        playitCliProcess?.let { cli ->
            processPid(cli)?.let { signalPid(it, 9) }
            try { cli.destroyForcibly() } catch (_: Exception) {}
        }
        playitCliProcess = null
        playitProcess?.let { daemon ->
            // SIGTERM first (clean socket/secret), SIGKILL right
            // after if needed: Stop must not leave playitd running.
            signalProcess(daemon, 15)
            try { daemon.destroy() } catch (_: Exception) {}
            thread(name = "playit-kill", isDaemon = true) {
                if (!waitForExit(daemon, 2_000)) {
                    processPid(daemon)?.let { signalPid(it, 9) }
                    try { daemon.destroyForcibly() } catch (_: Exception) {}
                }
            }
        }
        playitProcess = null
        // Keep playitAddress/playitClaimed: stopping the agent does not
        // un-claim it or change the public address friends use. A
        // pending claim IS cancelled by an explicit Stop (Connect
        // free issues a fresh link); crash paths use maybeStopPlayit,
        // which still keeps the agent online for the claim page.
        setState(state.copy(
            playitOnline = false,
            claimPending = false,
            claimUrl = null,
            address = state.playitAddress ?: state.address))
    }

    @Volatile private var systemReportNoteShown: Boolean = false

    private fun pipeOutput(process: Process, tag: String) {
        thread(name = "$tag-output") {
            // Stack-frame collapse state: a Configurate/YAML crash
            // prints hundreds of "at org.spongepowered..." frames and
            // buries the ERROR/Caused by lines (phone 2026-12-25).
            // Show the first frames of each stack, count the rest,
            // and always show ERROR / exception / Caused by lines.
            var stackShown = 0
            var stackHidden = 0
            // Geyser libdatachannel run state: once the specific
            // native-lib failure is seen, swallow that stack's
            // frames only, until the first non-frame line. The old
            // per-line match on any "org.geysermc" / "GeyserImpl." /
            // "bedrock.nethernet" line erased every later Geyser
            // stack (join/auth/bind errors) from the console too.
            var datachannelRun = false
            var datachannelRuns = 0
            val harmlessNotesShown = mutableSetOf<String>()
            fun flushStackNote() {
                if (stackHidden > 0) {
                    log("[PatatasMC] … $stackHidden more stack lines " +
                        "hidden (full log: logs/latest.log)")
                    stackHidden = 0
                }
                stackShown = 0
            }
            fun isStackFrame(trimmed: String): Boolean =
                stackFrameRegex.matches(trimmed) ||
                    stackMoreRegex.matches(trimmed)
            try {
                process.inputStream.bufferedReader().forEachLine { raw ->
                    // Strip ANSI colour codes: they can split the
                    // "Done (...)" line so status never left
                    // Downloading/preparing while the server was up.
                    val line = raw.replace(ansiRegex, "")
                    val trimmed = line.trimStart()
                    val frame = isStackFrame(trimmed)
                    // Geyser NetherNet native-lib failure (Android
                    // bionic libc / no Android libdatachannel build):
                    // collapse THAT stack to one plain note. Only
                    // specific loader markers count, and a non-frame
                    // line must also read as a failure -- a normal
                    // Geyser INFO/WARN line is never swallowed, and
                    // the note must not claim Bedrock join works:
                    // with NetherNet down it may not (join unverified).
                    val datachannelMarker =
                        line.contains("libdatachannel") ||
                            line.contains("LinuxLibc.detect") ||
                            line.contains("Platform.detectArch") ||
                            line.contains("Platform.loadExplicitLibrary") ||
                            line.contains("NetherNet is not available") ||
                            line.contains("NetherNet will not start") ||
                            line.contains("WebRTC native library") ||
                            line.contains("Cannot identify the JVM's libc")
                    val errorHeader = line.contains("ERROR") ||
                        line.contains("SEVERE") ||
                        trimmed.startsWith("Caused by:") ||
                        trimmed.startsWith("Suppressed:")
                    val datachannelFailure = frame ||
                        line.contains("UnsatisfiedLink") ||
                        line.contains("NoClassDefFound") ||
                        line.contains("fail", ignoreCase = true) ||
                        line.contains("unable", ignoreCase = true) ||
                        line.contains("could not", ignoreCase = true) ||
                        line.contains("unsupported", ignoreCase = true) ||
                        line.contains("not supported", ignoreCase = true) ||
                        line.contains("not available", ignoreCase = true) ||
                        line.contains("will not start", ignoreCase = true) ||
                        line.contains("cannot identify", ignoreCase = true)
                    if (datachannelRun) {
                        if (frame) return@forEachLine
                        // Same failure stays collapsed: its cause
                        // chain, and its exception header after the
                        // WARN header that opened the run (otherwise
                        // the run ended there and a second note
                        // printed). Any other line ends the run and
                        // shows below (fail-open if threads
                        // interleave mid-stack).
                        if (datachannelMarker &&
                            (trimmed.startsWith("Caused by:") ||
                                trimmed.startsWith("Suppressed:")))
                            return@forEachLine
                        if (datachannelMarker && datachannelFailure &&
                            !errorHeader)
                            return@forEachLine
                        if (!(errorHeader && datachannelMarker))
                            datachannelRun = false
                    }
                    if (datachannelMarker && datachannelFailure) {
                        if (!datachannelRun) {
                            flushStackNote()
                            datachannelRun = true
                            datachannelRuns++
                            log(if (datachannelRuns == 1)
                                "[PatatasMC] Geyser NetherNet native " +
                                    "library unsupported on Android; " +
                                    "stack hidden (full log: " +
                                    "logs/latest.log). If Bedrock join " +
                                    "fails, this is likely why."
                            else "[PatatasMC] Geyser native-lib stack " +
                                "hidden again (full log: logs/latest.log).")
                        }
                        // ERROR/SEVERE/Caused by headers still show;
                        // only their frames collapse via the run above.
                        if (!errorHeader) return@forEachLine
                    }
                    // Harmless known warnings (phone-verified boot):
                    // offline-mode banner, Floodgate language, Netty
                    // MAC. Collapse each to one plain note per boot;
                    // real ERROR / SEVERE / Caused by lines are never
                    // matched here.
                    val harmlessNote = when {
                        line.contains("SERVER IS RUNNING IN OFFLINE") ||
                            line.contains("will make no attempt to authenticate") ||
                            line.contains("While this makes the game possible") ||
                            line.contains("set \"online-mode\" to true") ->
                            "offline"
                        line.contains("[floodgate]") &&
                            line.contains("is not a supported") -> "floodgate-lang"
                        line.contains("io.netty.util.internal.MacAddress") -> "netty-mac"
                        else -> null
                    }
                    if (harmlessNote != null && !errorHeader &&
                        !line.contains("Caused by")) {
                        // A non-frame line ends any stack run: flush
                        // its hidden count before this note, in order,
                        // instead of merging it into the next stack.
                        if (!frame) flushStackNote()
                        if (harmlessNotesShown.add(harmlessNote)) {
                            log(when (harmlessNote) {
                                "offline" -> "[PatatasMC] Offline mode is on " +
                                    "(Bedrock/cracked friendly). Use whitelist " +
                                    "or AuthMe if the address is public."
                                "floodgate-lang" -> "[PatatasMC] Floodgate " +
                                    "language warning hidden; Bedrock still works."
                                else -> "[PatatasMC] Netty MAC-address " +
                                    "warning hidden; networking still works."
                            })
                        }
                        return@forEachLine
                    }
                    // Minecraft SystemReport preload stack on Android
                    // (Files.getFileStore unsupported): harmless, the
                    // server continues. Collapse the frame spam to one
                    // note instead of a screen of stack trace.
                    if (line.contains("SystemReport.") ||
                        line.contains("CrashReport.preload") ||
                        line.contains("Files.getFileStore") ||
                        line.contains("Failed retrieving info for group") ||
                        line.trimStart().startsWith("at oshi.") ||
                        line.trimStart().startsWith("at com.sun.jna.")) {
                        // OSHI/JNA hardware-probe frames only: the
                        // surrounding crash/stop lines still show, so
                        // a real crash reason is never hidden.
                        if (!frame) flushStackNote()
                        if (!systemReportNoteShown) {
                            systemReportNoteShown = true
                            log("[PatatasMC] Harmless SystemReport/OSHI warning " +
                                "hidden (Android hardware-info unsupported); server continues.")
                        }
                        return@forEachLine
                    }
                    // Frame = "at ...(...)" / "... N more" only. The
                    // old trimmed.contains(".jar//") also classed any
                    // ERROR/INFO header naming a jar path as a frame:
                    // after 6 frames it was hidden outright and never
                    // reached Done/boot tracking below. Real jar//
                    // frames already match stackFrameRegex.
                    if (frame) {
                        if (stackShown < 6) {
                            stackShown++
                            log(line)
                        } else stackHidden++
                        return@forEachLine
                    }
                    // Any real line (ERROR, Caused by, exception
                    // header, INFO...) ends the stack run and is
                    // always shown -- the root cause stays visible.
                    flushStackNote()
                    if (tag == "server" && handleTpsLine(line)) {
                        // Auto-TPS probe reply: consumed, not console spam.
                    } else log(line)
                    if (tag == "server") trackServerBootLine(line)
                    if (line.contains("joined the game")) {
                        playerCount++
                        log("[PatatasMC] Players online: $playerCount")
                    }
                    if (line.contains("left the game")) {
                        playerCount = (playerCount - 1).coerceAtLeast(0)
                        if (playerCount == 0)
                            emptySinceMs = System.currentTimeMillis()
                        log("[PatatasMC] Players online: $playerCount")
                    }
                    val done = doneRegex.containsMatchIn(line) ||
                        line.contains("For help, type") ||
                        line.contains("Server started", ignoreCase = true)
                    if (done && !ready) {
                        ready = true
                        emptySinceMs = System.currentTimeMillis()
                        restartCount = 0
                        setState(state.copy(phase = Phase.RUNNING))
                        log("Server is ready. Friends can join now.")
                        startAutoTpsMonitor()
                    }
                }
            } catch (_: Exception) {
            } finally {
                // Even if the reader dies mid-stack, report how many
                // frames were hidden instead of dropping the count.
                flushStackNote()
            }
        }
    }

    private fun writeServerFiles(serverDir: File, config: ServerConfig) {
        // Broken YAML config (truncated save, duplicate keys, hand
        // edit) crashes Leaf inside Configurate before Done and
        // buries the cause under stack frames (phone 2026-12-25).
        // Back up + regenerate provably broken configs first; only
        // config files are touched, never world/player data.
        YamlGuard.repairBrokenConfigs(serverDir, ::log)
        AtomicFiles.writeText(File(serverDir, "eula.txt"), "eula=true\n")
        val props = File(serverDir, "server.properties")
        // Keep the user's world/settings on later starts; only seed once,
        // then patch the keys the GUI controls.
        // Strip a UTF-8 BOM (Windows editor / imported pack): it
        // would hide the first key from isKey below and corrupt it
        // for java.util.Properties, so the GUI value duplicates.
        val lines = if (props.exists()) props.readLines()
            .mapIndexed { i, l ->
                if (i == 0) l.removePrefix("\uFEFF") else l
            }.toMutableList() else mutableListOf()
        // java.util.Properties also accepts "key : value" / "key value"
        // and the LAST duplicate wins, so a hand-edited spaced line or
        // a later duplicate would silently override the GUI value set
        // on the first "key=" line. Match every spelling, drop dupes.
        fun isKey(line: String, key: String): Boolean {
            val t = line.trimStart()
            if (t.startsWith("#") || t.startsWith("!")) return false
            if (!t.startsWith(key)) return false
            val rest = t.substring(key.length)
            return rest.isEmpty() || rest[0] in "=:\t \u000c"
        }
        fun keyValue(line: String, key: String): String =
            line.trimStart().substring(key.length)
                .trimStart().removePrefix("=").removePrefix(":")
                .trim()
        fun set(key: String, value: String) {
            val idx = lines.indexOfFirst { isKey(it, key) }
            if (idx >= 0) {
                lines[idx] = "$key=$value"
                for (i in lines.lastIndex downTo idx + 1)
                    if (isKey(lines[i], key)) lines.removeAt(i)
            } else lines += "$key=$value"
        }
        fun seed(key: String, value: String) {
            if (lines.none { isKey(it, key) }) lines += "$key=$value"
        }
        set("server-port", "25565")
        // Server name is only the MOTD. The world folder is pinned
        // by WorldStore: an existing saved world always wins over a
        // stale/blank level-name, across Easy/Advanced, name/engine/
        // version changes and APK install-over updates, so re-entry
        // never generates a new empty world beside the real one.
        val recordedLevel = lines.lastOrNull { isKey(it, "level-name") }
            ?.let { keyValue(it, "level-name") }
        set("level-name",
            WorldStore.resolveLevelName(serverDir, recordedLevel, ::log))
        // config.name is free user text, but server.properties is
        // parsed with java.util.Properties escapes: a trailing "\"
        // continues onto the next line (swallowing online-mode, so
        // cracked mode silently reverts to online), "\u12" is a
        // malformed unicode escape that crashes properties loading,
        // and "\w" drops the backslash. Escape "\" and controls so
        // the MOTD round-trips exactly; other values here are
        // app-controlled (numbers/booleans/folder names).
        fun propertiesEscape(s: String): String = buildString(s.length) {
            for (c in s) when (c) {
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
        // Blank/control-only or huge names: empty MOTD looks broken
        // to kids and a pasted essay bloats every server-list ping.
        // Strip controls (except tab, escaped above), cap 100 chars,
        // fall back to the default name when nothing printable left.
        val motdName = config.name
            .filter { it == '\t' || !it.isISOControl() }
            .trim().take(100).trim()
            .ifBlank { "PatatasMC" }
        set("motd", propertiesEscape(motdName))
        set("online-mode", (!config.cracked).toString())
        // Seed only: no GUI control for max-players, so an explicit
        // user edit in server.properties must survive restarts
        // (default 20 on first start, phone-friendly).
        seed("max-players", "20")
        // View/render + simulation distance from the Advanced sliders
        // (defaults view 6 / simulation 3 chunks, phone-friendly).
        // The GUI is authoritative now, so both keys are written on
        // every start; Easy carries the saved Advanced values through
        // unchanged instead of resetting them. Chunk ticking is the
        // main CPU cost on a phone -- the sliders warn when heavy.
        set("view-distance", config.viewDistance.coerceIn(2, 32).toString())
        set("simulation-distance",
            config.simulationDistance.coerceIn(2, 32).toString())
        // Seed only: no GUI control, so a user-set spawn-protection
        // radius must survive restarts (0 on first start: kids'
        // friends can build at spawn, no op needed).
        seed("spawn-protection", "0")
        // Phone watchdog: vanilla kills the server if one tick takes
        // max-tick-time (default 60s) -- world gen / Geyser startup on
        // a phone legitimately stalls longer (watchdog ERROR dump on
        // the test phone). 5 minutes instead of 1.
        set("max-tick-time", "300000")
        set("white-list", config.whitelist.toString())
        set("enforce-whitelist", config.whitelist.toString())
        // Chunk writes off the main thread; safe on phone flash and a
        // standard Paper/Leaf recommendation. Only seed it: a user's
        // explicit sync-chunk-writes choice is preserved.
        seed("sync-chunk-writes", "false")
        applyCompressionSettings(serverDir, lines)
        // Network compression boost toggle is authoritative (128 on,
        // vanilla 256 off); region LZ4 from compression v1 stays.
        set("network-compression-threshold",
            if (config.boostNetworkCompression) "128" else "256")
        if (config.boostAutosaveLighting) set("sync-chunk-writes", "false")
        AtomicFiles.writeText(props, lines.joinToString("\n") + "\n")
        patchSpigotWatchdog(serverDir)
        if (config.engine == Engine.LEAF) {
            applyPhoneOptimizations(serverDir, config)
            applyBoosts(serverDir, config)
        }
    }

    /**
     * RAM/bandwidth compression, applied ONCE (marker file), only
     * replacing vanilla defaults -- a user's own non-default value is
     * never overwritten, and deleting the marker re-applies:
     *  - network-compression-threshold 256 -> 128: more packets
     *    compressed, less tunnel/mobile-uplink bandwidth and smaller
     *    send buffers, at a small CPU cost. Chunk packets are far
     *    above either value, so this mainly helps entity/inventory
     *    traffic on slow uplinks.
     *  - region-file-compression deflate -> lz4 (vanilla since
     *    1.20.5, all Leaf versions here support it): chunk load/save
     *    uses far less CPU and transient RAM than deflate, at the
     *    cost of larger region files on disk. Existing deflate
     *    chunks stay readable; only newly written chunks use LZ4,
     *    and the mixed world still opens in vanilla 1.20.5+.
     * JVM-side RAM compression (compressed oops/class pointers, G1
     * string deduplication) lives in Arm64Tuning.jvmFlags.
     */
    private fun applyCompressionSettings(
        serverDir: File, lines: MutableList<String>
    ) {
        try {
            val marker = File(serverDir, ".patatasmc-compression-v1")
            if (marker.exists()) return
            fun setIfDefault(key: String, default: String, value: String) {
                // Last duplicate is the effective Properties value.
                val idx = lines.indexOfLast { line ->
                    val t = line.trimStart()
                    !t.startsWith("#") && !t.startsWith("!") &&
                        t.startsWith(key) &&
                        (t.length == key.length ||
                            t[key.length] in "=:\t \u000c")
                }
                val current = if (idx >= 0) lines[idx].trimStart()
                    .substring(key.length).trimStart()
                    .removePrefix("=").removePrefix(":").trim() else null
                when {
                    idx < 0 -> lines += "$key=$value"
                    current == default -> lines[idx] = "$key=$value"
                    // else: user chose something else, keep it.
                }
            }
            setIfDefault("network-compression-threshold", "256", "128")
            setIfDefault("region-file-compression", "deflate", "lz4")
            marker.writeText(
                "PatatasMC compression v1 applied once: " +
                    "network-compression-threshold=128, " +
                    "region-file-compression=lz4 (vanilla defaults " +
                    "only; your edits are preserved).\n")
            log("RAM compression on: compressed oops + G1 string " +
                "deduplication (JVM), network compression threshold " +
                "128, chunk region compression LZ4 (faster load/save, " +
                "larger world files). Applied once; edit " +
                "server.properties freely.")
        } catch (e: Exception) {
            log("Could not apply compression settings: ${e.message}")
        }
    }


    /**
     * Boost toggles (Advanced, Leaf): applied on EVERY start so the
     * switches are authoritative, unlike the one-time phone
     * optimizations above. Turning a toggle off writes the vanilla/
     * Paper default back. Keys verified against Paper world config
     * reference 2026-12-24 (anticheat.anti-xray, misc.redstone-
     * implementation, hopper.*, environment.optimize-explosions,
     * chunks.max-auto-save-chunks-per-tick) and Spigot world-settings
     * (entity-activation-range, tick-inactive-villagers, merge-radius,
     * ticks-per.hopper-*, max-tnt-per-tick).
     */
    private fun applyBoosts(serverDir: File, config: ServerConfig) {
        try {
            val configDir = File(serverDir, "config").apply { mkdirs() }
            val world = mutableListOf<Pair<List<String>, String>>()
            // Anti-xray: OFF is the boost (default). Unchecking the
            // toggle turns Paper anti-xray ON (engine-mode 1).
            world += listOf("anticheat", "anti-xray", "enabled") to
                (!config.boostAntiXrayOff).toString()
            if (!config.boostAntiXrayOff)
                world += listOf("anticheat", "anti-xray", "engine-mode") to "1"
            // Redstone: Alternate Current vs vanilla.
            world += listOf("misc", "redstone-implementation") to
                if (config.boostRedstone) "ALTERNATE_CURRENT" else "VANILLA"
            // Hoppers.
            world += listOf("hopper", "cooldown-when-full") to
                config.boostHoppers.toString()
            world += listOf("hopper", "disable-move-event") to
                config.boostHoppers.toString()
            // Explosions.
            world += listOf("environment", "optimize-explosions") to
                config.boostExplosions.toString()
            // Autosave/lighting: gentler autosave spread + no move
            // into unloaded chunks; async lighting below if Leaf has it.
            world += listOf("chunks", "max-auto-save-chunks-per-tick") to
                if (config.boostAutosaveLighting) "8" else "24"
            world += listOf("chunks", "prevent-moving-into-unloaded-chunks") to
                config.boostAutosaveLighting.toString()
            // Entities: armor stands don't tick, fewer collisions,
            // spawners tick half as often.
            world += listOf("entities", "armor-stands", "tick") to
                (!config.boostEntities).toString()
            world += listOf("collisions", "max-entity-collisions") to
                if (config.boostEntities) "4" else "8"
            world += listOf("tick-rates", "mob-spawner") to
                if (config.boostEntities) "2" else "1"
            patchYaml(File(configDir, "paper-world-defaults.yml"), world)

            // Leaf async lighting only where this build has the module.
            if (config.boostAutosaveLighting) {
                patchYaml(File(configDir, "leaf-global.yml"), listOf(
                    listOf("async", "async-lighting", "enabled") to "true",
                    listOf("async", "async-chunk-send", "enabled") to "true"
                ), onlyIfParentExists = setOf("async-lighting"))
            }

            // Spigot layer: activation ranges / villagers / hoppers / TNT.
            val spigot = mutableListOf<Pair<List<String>, String>>()
            fun ws(vararg path: String) =
                listOf("world-settings", "default") + path.toList()
            if (config.boostEntities) {
                spigot += ws("entity-activation-range", "animals") to "16"
                spigot += ws("entity-activation-range", "monsters") to "24"
                spigot += ws("entity-activation-range", "raiders") to "48"
                spigot += ws("entity-activation-range", "misc") to "8"
                spigot += ws("entity-activation-range", "water") to "8"
                spigot += ws("entity-activation-range", "flying-monsters") to "32"
                spigot += ws("merge-radius", "item") to "2.5"
                spigot += ws("merge-radius", "exp") to "3.0"
                spigot += ws("mob-spawn-range") to
                    minOf(4, config.simulationDistance).coerceAtLeast(1).toString()
            }
            // Villagers: DAB (Leaf) + inactive villagers don't tick.
            spigot += ws("entity-activation-range", "villagers") to
                if (config.boostVillagers) "16" else "32"
            spigot += ws("tick-inactive-villagers") to
                (!config.boostVillagers).toString()
            if (config.boostHoppers) {
                spigot += ws("ticks-per", "hopper-transfer") to "8"
                spigot += ws("ticks-per", "hopper-check") to "8"
            }
            spigot += ws("max-tnt-per-tick") to
                if (config.boostExplosions) "60" else "100"
            patchYaml(File(serverDir, "spigot.yml"), spigot)

            val on = listOfNotNull(
                if (config.boostAutoTpsView) "auto-TPS-view" else null,
                if (config.boostEntities) "entities" else null,
                if (config.boostRedstone) "redstone(AlternateCurrent)" else null,
                if (config.boostHoppers) "hoppers" else null,
                if (config.boostVillagers) "villagers" else null,
                if (config.boostAntiXrayOff) "anti-xray OFF" else "anti-xray ON",
                if (config.boostExplosions) "explosions" else null,
                if (config.boostAutosaveLighting) "autosave/lighting-async" else null,
                if (config.boostNetworkCompression) "network-compression-128" else null
            )
            log("[PatatasMC] Boosts: ${on.joinToString(", ")}. " +
                "Toggle in Advanced, applies on start.")
        } catch (e: Exception) {
            log("Could not apply boosts: ${e.message}")
        }
    }

    /**
     * Auto TPS view: probe `tps` every 60s while Running (Leaf).
     * Paper/Leaf has no console command to change view-distance
     * live (that needs a plugin API), so the honest mechanism is:
     * two low readings (<18 TPS) lower the saved view-distance by 1
     * (floor 4) for the NEXT start; two good readings (>=19.8)
     * restore it step by step up to the slider value at boot.
     * Every adjustment is logged; the slider shows it next open.
     */
    private fun startAutoTpsMonitor() {
        val config = lastConfig ?: return
        if (!config.boostAutoTpsView || config.engine != Engine.LEAF) return
        val generation = ++autoTpsGeneration
        autoTpsLowStreak = 0; autoTpsGoodStreak = 0
        thread(name = "auto-tps-view", isDaemon = true) {
            while (generation == autoTpsGeneration &&
                state.phase == Phase.RUNNING) {
                Thread.sleep(60_000)
                if (generation != autoTpsGeneration ||
                    state.phase != Phase.RUNNING) break
                try {
                    val writer = serverStdin ?: break
                    expectingTpsLine = true
                    synchronized(writer) {
                        writer.write("tps"); writer.newLine(); writer.flush()
                    }
                } catch (_: Exception) { break }
            }
        }
        log("[PatatasMC] Auto TPS view on: TPS checked every 60s; " +
            "sustained low TPS lowers view distance for next start.")
    }

    /** Returns true if [line] was our TPS probe reply (consumed). */
    private fun handleTpsLine(line: String): Boolean {
        if (!expectingTpsLine) return false
        val m = Regex("""TPS from last 1m, 5m, 15m:\s*\*?([0-9]+(?:\.[0-9]+)?)""")
            .find(line) ?: return false
        expectingTpsLine = false
        val tps = m.groupValues[1].toDoubleOrNull() ?: return true
        val config = lastConfig ?: return true
        val ctx = appContext ?: return true
        val saved = Prefs.load(ctx)
        when {
            tps < 18.0 -> {
                autoTpsGoodStreak = 0
                if (++autoTpsLowStreak >= 2 && saved.viewDistance > 4) {
                    autoTpsLowStreak = 0
                    val lowered = saved.viewDistance - 1
                    Prefs.save(ctx, saved.copy(viewDistance = lowered))
                    log("[PatatasMC] Auto TPS view: TPS $tps low -- " +
                        "view distance ${saved.viewDistance} -> $lowered " +
                        "chunks from next start (slider updated).")
                }
            }
            tps >= 19.8 -> {
                autoTpsLowStreak = 0
                if (++autoTpsGoodStreak >= 2 &&
                    saved.viewDistance < config.viewDistance) {
                    autoTpsGoodStreak = 0
                    val raised = saved.viewDistance + 1
                    Prefs.save(ctx, saved.copy(viewDistance = raised))
                    log("[PatatasMC] Auto TPS view: TPS $tps healthy -- " +
                        "view distance restored to $raised chunks " +
                        "from next start.")
                }
            }
            else -> { autoTpsLowStreak = 0; autoTpsGoodStreak = 0 }
        }
        return true
    }

    /**
     * One-time Leaf/Paper phone optimizations (async pathfinding etc).
     *
     * Applied ONCE, guarded by a marker file: the first start after
     * this update patches the generated defaults in place (comments,
     * order and every other user line preserved), later starts touch
     * nothing -- so if the user edits/disables any of these in the
     * file manager, their setting wins forever. Fresh installs get
     * minimal seed files that Leaf/Paper then complete with defaults.
     * Deliberately NOT enabled: parallel-world-ticking (experimental,
     * concurrency risk), throttle-mob-spawning / spawn-limit cuts and
     * faster-random worldgen (gameplay/world changes, not safe wins).
     */
    private fun applyPhoneOptimizations(serverDir: File, config: ServerConfig) {
        try {
            val marker = File(serverDir, ".patatasmc-optimizations-v2")
            if (marker.exists()) return
            val cores = config.cores.coerceAtLeast(1)
            val pathThreads = (cores / 4).coerceIn(1, 2)
            val chunkWorkers = (cores / 3).coerceIn(1, 2)
            val configDir = File(serverDir, "config").apply { mkdirs() }

            // Leaf: async work off the tick thread, thread counts capped
            // for a phone (big.LITTLE, thermals, GC/JIT already running).
            patchYaml(File(configDir, "leaf-global.yml"), listOf(
                listOf("async", "async-pathfinding", "enabled") to "true",
                listOf("async", "async-pathfinding", "max-threads") to pathThreads.toString(),
                listOf("async", "async-pathfinding", "queue-size") to "512",
                listOf("async", "async-pathfinding", "reject-policy") to "CALLER_RUNS",
                listOf("async", "async-mob-spawning", "enabled") to "true",
                listOf("async", "async-chunk-send", "enabled") to "true",
                listOf("async", "async-playerdata-save", "enabled") to "true",
                listOf("async", "async-entity-tracker", "enabled") to "true",
                listOf("async", "async-entity-tracker", "threads") to "1",
                listOf("async", "async-target-finding", "enabled") to "true",
                listOf("async", "async-locator", "enabled") to "true",
                listOf("async", "async-locator", "threads") to "1",
                listOf("performance", "dab", "enabled") to "true",
                listOf("performance", "cache-biome", "enabled") to "true",
                listOf("performance", "cache-biome", "mob-spawning") to "true",
                listOf("performance", "optimize-mob-despawn") to "true",
                listOf("performance", "only-tick-items-in-hand") to "true",
                listOf("performance", "optimized-powered-rails") to "true",
                listOf("performance", "sleeping-block-entity") to "true",
                listOf("performance", "use-virtual-thread", "bukkit-async-scheduler") to "true",
                listOf("performance", "use-virtual-thread", "async-chat-executor") to "true",
                listOf("performance", "use-virtual-thread", "download-pool") to "true",
                listOf("performance", "use-virtual-thread", "auth-pool") to "true"
            ), onlyIfParentExists = setOf(
                // Newer/optional Leaf modules: only enable when this
                // Leaf build actually has the section, never invent keys
                // an older build would reject/warn about.
                "async-target-finding", "async-locator", "sleeping-block-entity"
            ))

            // Paper global: cap chunk threads for the phone and smooth
            // chunk load/send/generate bursts so exploration cannot
            // monopolise the tick or the radio.
            patchYaml(File(configDir, "paper-global.yml"), listOf(
                listOf("chunk-system", "worker-threads") to chunkWorkers.toString(),
                listOf("chunk-system", "io-threads") to "1",
                listOf("chunk-loading-basic", "player-max-chunk-send-rate") to "50.0",
                listOf("chunk-loading-basic", "player-max-chunk-load-rate") to "50.0",
                listOf("chunk-loading-basic", "player-max-chunk-generate-rate") to "20.0"
            ))

            // Paper world defaults: per-player mob spawns (required for
            // Leaf async-mob-spawning), gentler autosave per tick, and
            // cached explosion entity lookups.
            patchYaml(File(configDir, "paper-world-defaults.yml"), listOf(
                listOf("entities", "spawning", "per-player-mob-spawns") to "true",
                listOf("chunks", "max-auto-save-chunks-per-tick") to "8",
                listOf("chunks", "delay-chunk-unloads-by") to "15s",
                listOf("environment", "optimize-explosions") to "true"
            ))

            marker.writeText(
                "PatatasMC phone optimizations v2 applied once.\n" +
                    "Edit leaf-global.yml / paper-*.yml freely; the app will not overwrite them.\n" +
                    "Delete this marker only to re-apply the defaults above.\n")
            log("Leaf phone optimizations on: async pathfinding " +
                "($pathThreads threads), async mob spawning/chunk send/" +
                "entity tracker, DAB, Paper chunk caps. Applied once; " +
                "your later config edits are preserved.")
        } catch (e: Exception) {
            log("Could not apply Leaf phone optimizations: ${e.message}")
        }
    }

    /**
     * Patch block-style YAML values by key path, preserving comments,
     * order and all other lines. Missing parents/keys are appended in
     * the right section (or seeded if the file does not exist yet, in
     * which case Leaf/Paper fill in their defaults around them).
     * [onlyIfParentExists]: leaf keys whose parent section must already
     * exist in the file (optional modules of some Leaf builds).
     */
    private fun patchYaml(
        file: File,
        entries: List<Pair<List<String>, String>>,
        onlyIfParentExists: Set<String> = emptySet()
    ) {
        val lines = if (file.exists()) file.readLines()
            .mapIndexed { i, l ->
                if (i == 0) l.removePrefix("\uFEFF") else l
            }.toMutableList()
            else mutableListOf()
        fun indentOf(line: String) = line.takeWhile { it == ' ' }.length
        fun keyOf(line: String): String? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") ||
                trimmed.startsWith("-")) return null
            val idx = trimmed.indexOf(':')
            if (idx <= 0) return null
            return trimmed.substring(0, idx).trim().trim('"', '\'')
        }
        fun sectionEnd(parentIdx: Int): Int {
            val parentIndent = indentOf(lines[parentIdx])
            var j = parentIdx + 1
            var lastContent = parentIdx
            while (j < lines.size) {
                val line = lines[j]
                if (line.isNotBlank() && !line.trim().startsWith("#")) {
                    // Sequence items may sit at the parent indent
                    // (key:\n- item); they still belong to the section.
                    val isItem = line.trim() == "-" ||
                        line.trim().startsWith("- ")
                    if (indentOf(line) <= parentIndent && !isItem) break
                    if (indentOf(line) < parentIndent) break
                    lastContent = j
                }
                j++
            }
            return lastContent + 1
        }
        // Indent of the direct mapping children of a section, or
        // null when it has none (empty, inline value, or a sequence).
        fun childIndentOf(parentIdx: Int): Int? {
            val end = sectionEnd(parentIdx)
            for (j in parentIdx + 1 until end) {
                val line = lines[j]
                if (line.isBlank() || line.trim().startsWith("#")) continue
                if (line.trim() == "-" || line.trim().startsWith("- "))
                    return null
                return if (keyOf(line) != null) indentOf(line) else null
            }
            return null
        }
        val topIndent = lines.mapNotNull {
            if (keyOf(it) != null) indentOf(it) else null
        }.minOrNull() ?: 0
        // Locate the line index of a key path, or -1. Direct
        // children only, at the section's real child indent: the
        // old scan matched any deeper same-name key (e.g. a nested
        // "enabled:"), replaced the wrong line, and on the next
        // start inserted a duplicate sibling -- duplicate keys are
        // exactly what Configurate/SnakeYAML crashes on.
        fun findPath(path: List<String>): Int {
            var start = 0
            var end = lines.size
            var expectedIndent: Int? = topIndent
            for ((depth, key) in path.withIndex()) {
                val want = expectedIndent ?: return -1
                var found = -1
                for (i in start until end) {
                    val line = lines[i]
                    if (line.isBlank() || line.trim().startsWith("#"))
                        continue
                    if (indentOf(line) == want && keyOf(line) == key) {
                        found = i
                        break
                    }
                }
                if (found < 0) return -1
                if (depth == path.lastIndex) return found
                end = sectionEnd(found)
                start = found + 1
                expectedIndent = childIndentOf(found)
            }
            return -1
        }
        fun valueOf(line: String): String =
            line.trim().substringAfter(':', "").trim()
                .substringBefore(" #").trim()
        for ((path, value) in entries) {
            val parentKey = path.getOrNull(path.size - 2)
            if (parentKey != null && parentKey in onlyIfParentExists &&
                findPath(path.dropLast(1)) < 0) continue
            val existing = findPath(path)
            if (existing >= 0) {
                val indent = " ".repeat(indentOf(lines[existing]))
                lines[existing] = "$indent${path.last()}: $value"
                continue
            }
            // Insert missing parents, then the leaf, at the file's
            // real indents (not an assumed 2 spaces per level).
            var insertAt = lines.size
            var nextIndent = topIndent
            var depth = 0
            var skip = false
            while (depth < path.size - 1) {
                val parentIdx = findPath(path.subList(0, depth + 1))
                if (parentIdx >= 0) {
                    if (valueOf(lines[parentIdx]).isNotEmpty()) {
                        // Parent holds a scalar/flow value; adding
                        // block children under it would corrupt the
                        // YAML. Leave the user's value alone.
                        skip = true
                        break
                    }
                    insertAt = sectionEnd(parentIdx)
                    nextIndent = childIndentOf(parentIdx)
                        ?: (indentOf(lines[parentIdx]) + 2)
                    depth++
                } else {
                    lines.add(insertAt, "${" ".repeat(nextIndent)}${path[depth]}:")
                    insertAt++
                    nextIndent += 2
                    depth++
                    while (depth < path.size - 1) {
                        lines.add(insertAt,
                            "${" ".repeat(nextIndent)}${path[depth]}:")
                        insertAt++; nextIndent += 2; depth++
                    }
                    break
                }
            }
            if (!skip)
                lines.add(insertAt,
                    "${" ".repeat(nextIndent)}${path.last()}: $value")
        }
        file.parentFile?.mkdirs()
        AtomicFiles.writeText(file,
            lines.joinToString("\n").trimEnd() + "\n")
    }

    /** Spigot watchdog: settings.timeout-time (default 60s) dumps/kills
     *  a server whose main thread stalls -- too short for phone world
     *  generation and plugin startup. Patch only that key (and keep
     *  restart-on-crash off: the app owns auto-restart, there is no
     *  start.sh for Spigot to run), preserving every other user line. */
    private fun patchSpigotWatchdog(serverDir: File) {
        try {
            val file = File(serverDir, "spigot.yml")
            if (!file.exists()) {
                AtomicFiles.writeText(file,
                    "settings:\n  timeout-time: 300\n  restart-on-crash: false\n")
                return
            }
            val lines = file.readLines()
                .mapIndexed { i, l ->
                    if (i == 0) l.removePrefix("\uFEFF") else l
                }.toMutableList()
            fun patch(key: String, value: String) {
                val settingsIdx = lines.indexOfFirst { it.trim() == "settings:" }
                if (settingsIdx < 0) {
                    lines += "settings:"
                    lines += "  $key: $value"
                    return
                }
                var i = settingsIdx + 1
                while (i < lines.size &&
                    (lines[i].startsWith(" ") || lines[i].isBlank())) {
                    if (lines[i].trim().startsWith("$key:")) {
                        lines[i] = "  $key: $value"
                        return
                    }
                    i++
                }
                lines.add(settingsIdx + 1, "  $key: $value")
            }
            patch("timeout-time", "300")
            patch("restart-on-crash", "false")
            AtomicFiles.writeText(file, lines.joinToString("\n") + "\n")
        } catch (e: Exception) {
            log("Could not patch spigot.yml watchdog: ${e.message}")
        }
    }

    /**
     * Same-Wi-Fi LAN IPv4 only (Wi-Fi/Ethernet transport). Mobile-data
     * addresses (10.238.x.x etc.) are never returned: no router or
     * same-Wi-Fi friend can reach them. See PortForward.lanIp.
     */
    fun lanAddress(): String? = PortForward.lanIp(appContext)

    /** Record boot progress / fatal server errors from console lines. */
    private fun trackServerBootLine(line: String) {
        val lower = line.lowercase()
        if ("starting minecraft server" in lower ||
            "loading minecraft" in lower ||
            "[server thread" in lower ||
            "starting server" in lower ||
            "done (" in lower) {
            serverStartedLoading = true
        }
        val fatal = when {
            "failed to bind to port" in lower || "address already in use" in lower ->
                "Port 25565 is already in use -- another server is still " +
                    "running. Press Stop (twice for force stop), wait a " +
                    "few seconds, then Start again."
            "session.lock" in lower || "already locked" in lower ->
                "The world is locked by a server process that is still " +
                    "running. Force-stop, wait, then Start again."
            "you need to agree to the eula" in lower ->
                "Minecraft EULA was not accepted. Press Start and accept it."
            "unsupportedclassversionerror" in lower ->
                "Wrong Java version for this Minecraft version. Pick the " +
                    "version again so Java matches."
            "outofmemoryerror" in lower || "java heap space" in lower ||
                "could not reserve enough space" in lower ->
                "Server ran out of RAM. Lower the RAM slider / view " +
                    "distance, or close other apps, then Start again."
            "failed to load world" in lower || "exception loading world" in lower ->
                "The world could not be loaded (corrupt or from a newer " +
                    "Minecraft version). Restore a backup or import again."
            // Configurate/YAML config crash (phone 2026-12-25): the
            // stack frames are collapsed in the console, so name the
            // cause plainly here. The first ERROR/Caused by line in
            // the console carries the exact file/line.
            "configurate" in lower || "duplicate key" in lower ||
                "mapping values are not allowed" in lower ||
                "while parsing a block mapping" in lower ||
                "could not find expected" in lower ||
                ("failed to load" in lower && ".yml" in lower) ||
                "cannot load configuration" in lower -> {
                val fileName = Regex("""[\w./-]+\.ya?ml""")
                    .find(line)?.value
                "A YAML config file is broken" +
                    (if (fileName != null) " ($fileName)" else "") +
                    ". Press Start again: PatatasMC backs the broken " +
                    "file up under backups/config-backups/ and " +
                    "generates a fresh default. World and player " +
                    "data are not touched."
            }
            else -> null
        }
        if (fatal != null && serverFatalReason == null) {
            serverFatalReason = fatal
            log("[PatatasMC] $fatal")
        }
    }

    /**
     * Fail once, clearly, if 25565 is already held -- instead of three
     * JVM routes each exiting 1. Waits up to 5s for a dying previous
     * server to release the port. Tunnel state is irrelevant here.
     */
    private fun checkJavaPortFree() {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            try {
                java.net.ServerSocket().use { socket ->
                    socket.reuseAddress = false
                    socket.bind(java.net.InetSocketAddress(25565))
                }
                return
            } catch (e: Exception) {
                if (System.currentTimeMillis() >= deadline) {
                    throw IllegalStateException(
                        "Port 25565 is already in use -- another server " +
                            "is still running on this phone. Press Stop " +
                            "(twice for force stop), wait a few seconds, " +
                            "then Start again. (${e.message})")
                }
                Thread.sleep(500)
            }
        }
    }

    /**
     * Non-fatal Bedrock preflight: Geyser failing to bind UDP 19132
     * does not stop the Java server (by design), but without this the
     * only sign is Bedrock players silently unable to join. Warn in
     * the log once; never block Start. A free bind is closed at once
     * so Geyser can take the port itself.
     */
    /**
     * Non-fatal low-disk preflight: downloads/imports already check
     * space, but a plain Start on a nearly-full phone died later
     * mid-save with region/playerdata write errors that look like
     * corruption. Warn once below 512 MB free; never block Start
     * (a tiny flat world may still run fine).
     */
    private fun warnLowDisk(serverDir: java.io.File) {
        try {
            val free = serverDir.usableSpace
            if (free in 1 until 512L * 1024 * 1024) {
                log("[PatatasMC] Warning: only ${free / (1024 * 1024)} MB " +
                    "free storage -- world saves/backups may fail. " +
                    "Free space or delete old backups/logs.")
            }
        } catch (e: Exception) { /* preflight only, never block */ }
    }

    private fun warnBedrockPortHeld() {
        try {
            java.net.DatagramSocket(null).use { socket ->
                socket.reuseAddress = false
                socket.bind(java.net.InetSocketAddress(19132))
            }
        } catch (e: Exception) {
            log("[PatatasMC] Warning: UDP 19132 is already in use " +
                "(${e.message}) -- Bedrock/Geyser may not accept " +
                "players until the other app/server using it stops. " +
                "Java on 25565 is unaffected.")
        }
    }

}
