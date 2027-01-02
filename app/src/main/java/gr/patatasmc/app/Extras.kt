package gr.patatasmc.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Kid-friendly extras: backups, health warnings, crash explanations. No accounts, all local. */
object BackupManager {
    fun backupsDir(context: Context): File =
        File(Paths.root(context), "backups").apply { mkdirs() }

    val worldFolders = listOf("world", "world_nether", "world_the_end")

    /**
     * Zip the world folders into backups/<prefix>-YYYYMMDD-HHMMSS.zip
     * (unique name, never overwrites an older backup). Returns the file.
     */
    fun backupWorld(
        context: Context, prefix: String = "world", log: (String) -> Unit
    ): File {
        val serverDir = Paths.serverDir(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var dest = File(backupsDir(context), "$prefix-$stamp.zip")
        var suffix = 2
        while (dest.exists()) {
            dest = File(backupsDir(context), "$prefix-$stamp-${suffix++}.zip")
        }
        // Back up the ACTUAL live world (resolved level-name), not
        // only the default "world" folders: a custom level-name
        // world used to be silently missing from backups.
        val level = WorldStore.resolveLevelName(
            serverDir, WorldStore.recordedLevelName(serverDir)) {}
        // Only the live level's folders, stored normalised as
        // world/ + world_nether/ + world_the_end/ so restore always
        // lands in the stable folder whatever the level-name was.
        val folders = listOf(
            level to "world",
            "${level}_nether" to "world_nether",
            "${level}_the_end" to "world_the_end")
        val liveWorld = File(serverDir, level)
        if (!File(liveWorld, "level.dat").isFile)
            throw IllegalStateException(
                "No world to back up yet — start the server once first.")
        // Fail before writing if storage clearly cannot hold the zip:
        // without this, a backup on a nearly-full phone filled the
        // last free bytes mid-zip (transient 0-free can corrupt
        // concurrent writes) and only then failed. Estimate mirrors
        // WorldImport.checkSpace (compressed ~half + 64 MB reserve);
        // usableSpace 0 = unknown, never block on it. The in-zip
        // check below is the hard guard if the estimate was low.
        val worldBytes = folders.sumOf { (name, _) ->
            File(serverDir, name).walkTopDown()
                .filter { it.isFile }.sumOf { it.length() }
        }
        val freeBefore = backupsDir(context).usableSpace
        if (freeBefore in 1 until worldBytes / 2 + 64L * 1024 * 1024)
            throw IllegalStateException(
                "Not enough free storage to back up this world safely " +
                    "(${freeBefore / (1024 * 1024)} MB free). " +
                    "Delete old backups or apps and try again.")
        // Write beside the final name and publish only a verified
        // zip: a crash/storage-full mid-backup used to leave a
        // corrupt .zip that the restore list happily offered.
        val part = File(dest.parentFile, dest.name + ".part")
        part.delete()
        var entries = 0
        try {
            ZipOutputStream(part.outputStream().buffered()).use { zip ->
                for ((name, entryRoot) in folders) {
                    val folder = File(serverDir, name)
                    if (!folder.isDirectory) continue
                    val rootPath = folder.canonicalPath
                    folder.walkTopDown().filter { it.isFile }.forEach { file ->
                        // Never ship locks/secrets, and never follow a
                        // symlink out of the world folder into a backup
                        // the user may share to Drive.
                        if (file.name == "session.lock" ||
                            file.name == "key.pem") return@forEach
                        if (!file.canonicalPath.startsWith(
                                rootPath + File.separator)) return@forEach
                        val entryName = entryRoot + "/" +
                            file.relativeTo(folder).path
                                .replace(File.separatorChar, '/')
                        zip.putNextEntry(ZipEntry(entryName))
                        // Chunked copy with a periodic free-space
                        // check, so even one huge file cannot fill
                        // the phone to 0 before the backup aborts
                        // (the catch below deletes the .part; the
                        // live world is never touched).
                        file.inputStream().buffered().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var sinceCheck = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                zip.write(buf, 0, n)
                                sinceCheck += n
                                if (sinceCheck >= 16L * 1024 * 1024) {
                                    sinceCheck = 0
                                    val freeNow =
                                        part.parentFile?.usableSpace ?: 0L
                                    if (freeNow in 1 until 64L * 1024 * 1024)
                                        throw IllegalStateException(
                                            "Not enough free storage — " +
                                                "backup cancelled, world " +
                                                "untouched. Delete old " +
                                                "backups or apps and " +
                                                "try again.")
                                }
                            }
                        }
                        zip.closeEntry()
                        entries++
                    }
                }
            }
            if (entries == 0)
                throw IllegalStateException("World folder is empty — nothing backed up.")
            verifyZip(part, "world/level.dat")
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = false)
                part.delete()
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        log("Backup saved: ${dest.name} (${dest.length() / (1024 * 1024)} MB)")
        pruneAutoBackups(context, log)
        return dest
    }

    /**
     * Full read-back verification of a just-written zip: every
     * entry is inflated to EOF (ZipFile throws on CRC mismatch)
     * and its byte count checked against the central directory,
     * and [requiredEntry] must exist non-empty. Opening the zip
     * and checking an entry exists only parses the central
     * directory -- a backup whose entry data was torn by a
     * storage-full/crash mid-write passed that check and was
     * published as good, failing only at restore time.
     */
    fun verifyZip(file: File, requiredEntry: String) {
        ZipFile(file).use { zip ->
            val required = zip.getEntry(requiredEntry)
            if (required == null || required.size == 0L)
                throw IllegalStateException(
                    "Backup verification failed (no $requiredEntry).")
            val entries = zip.entries()
            val buf = ByteArray(64 * 1024)
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                var read = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        read += n
                    }
                }
                if (entry.size >= 0 && read != entry.size)
                    throw IllegalStateException(
                        "Backup verification failed (${entry.name} " +
                            "truncated: $read of ${entry.size} bytes).")
            }
        }
    }

    /**
     * Auto backups (before-import/restore/load-slot) accumulated
     * forever and filled phone storage. Keep newest 5 per auto
     * prefix; manual "world-" backups are the user's, never pruned.
     * The just-written backup is newest, so it is never deleted.
     */
    fun pruneAutoBackups(context: Context, log: (String) -> Unit) {
        // A crash/kill mid-backup leaves backups/*.zip.part behind:
        // listBackups only shows .zip, and the next backup uses a
        // new timestamped .part name, so orphans accumulated
        // forever and ate storage. Delete only .part files older
        // than a day, so a backup running right now (fresh .part)
        // is never touched.
        val staleBefore = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        backupsDir(context).listFiles()
            ?.filter { it.name.endsWith(".zip.part") &&
                it.lastModified() in 1 until staleBefore }
            ?.forEach { old ->
                if (old.delete())
                    log("Old incomplete backup removed: ${old.name}")
            }
        val auto = listBackups(context).filter {
            it.name.startsWith("before-")
        }
        auto.groupBy { it.name.substringBeforeLast("-20") }
            .values.forEach { group ->
                group.sortedByDescending { it.lastModified() }
                    .drop(5).forEach { old ->
                        if (old.delete())
                            log("Old auto backup removed: ${old.name}")
                    }
            }
    }

    fun listBackups(context: Context): List<File> =
        backupsDir(context).listFiles()
            ?.filter { it.extension == "zip" }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    /**
     * Restore a backup zip. Goes through WorldImporter, so the zip is
     * staged and level.dat-validated first and the current world is
     * backed up (before-restore-…) before anything is replaced -- the
     * old code deleted the live world, then unzipped over it.
     * Server must be stopped.
     */
    fun restoreWorld(context: Context, zipFile: File, log: (String) -> Unit) {
        val prepared = WorldImporter.prepareFromZipFile(context, zipFile, log)
        try {
            WorldImporter.install(context, prepared, "before-restore", log)
        } catch (e: Exception) {
            WorldImporter.discard(prepared)
            throw e
        }
    }
}

object HealthCheck {
    /** Simple-language warnings before starting. Empty list = all good. */
    fun warnings(context: Context): List<String> {
        val out = mutableListOf<String>()
        val intent = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return out
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        if (!charging) out += "Phone is not charging. Hosting drains battery fast — plug it in."
        if (percent in 0..29) out += "Battery is low ($percent%). Charge before hosting."
        if (tempC >= 40.0) out += "Phone is hot (${tempC.toInt()}°C). Let it cool, remove the case, or it will slow down."
        return out
    }
}

object CrashExplainer {
    /** Turn scary console errors into one simple sentence for kids. */
    fun explain(logLines: List<String>): String? {
        val text = logLines.takeLast(120).joinToString("\n")
        return when {
            "OutOfMemoryError" in text || "Java heap space" in text ->
                "The server ran out of RAM. Lower view-distance, remove heavy plugins, or raise the RAM slider a little."
            "FAILED TO BIND TO PORT" in text || "Address already in use" in text ->
                "Port 25565 is already used — another server is probably still running. Stop it and try again."
            "UnsupportedClassVersionError" in text ->
                "Wrong Java version for this Minecraft version. Pick the version again in the list so Java matches."
            "You need to agree to the EULA" in text ->
                "The Minecraft EULA was not accepted yet. Press Start and accept it."
            "configurate" in text.lowercase() ||
                "duplicate key" in text.lowercase() ||
                "mapping values are not allowed" in text.lowercase() ->
                "A YAML config file is broken. Press Start again: PatatasMC backs it up under backups/config-backups/ and generates a fresh default. World and player data are not touched."
            "Could not load" in text && "plugins" in text ->
                "A plugin failed to load. Remove the last plugin you added and start again."
            "No space left on device" in text ->
                "The phone storage is full. Delete old backups or apps and try again."
            else -> null
        }
    }
}

object UpdateChecker {
    /** Check Leaf + selected plugins for newer builds. Log-only, no auto-install. */
    fun check(context: Context, config: ServerConfig, log: (String) -> Unit) {
        try {
            val build = LeafApi.latestBuild(config.mcVersion)
            val marker = File(Paths.serverDir(context), ".leaf-build")
            // Marker is mcVersion|fileName|size|sha256; comparing the
            // whole marker to the file name always claimed an update.
            val parts = if (marker.exists())
                marker.readText().trim().split('|') else emptyList()
            val current = when {
                parts.size >= 4 -> parts[1]
                parts.isNotEmpty() -> parts[0]
                else -> "none"
            }
            if (current == build.fileName)
                log("[PatatasMC] Leaf ${config.mcVersion} is up to date " +
                    "(${build.fileName}); cached file kept, no download.")
            else log("[PatatasMC] Leaf update available: $current -> " +
                "${build.fileName}. Your cached build keeps being " +
                "reused; nothing downloads until you change version.")
        } catch (e: Exception) {
            log("Update check failed (offline?): ${e.message}")
        }
        try {
            val assets = GitHubApi.releaseAssets("Pumpkin-MC/Pumpkin")
            val android = assets.firstOrNull { it.name == "pumpkin-aarch64-android" }
            log(
                if (android != null)
                    "Pumpkin (Rust) latest Android ARM64 build is available " +
                        "(${android.size / (1024 * 1024)} MB); it downloads on first Pumpkin start."
                else "Pumpkin Android ARM64 build not found in latest release."
            )
        } catch (e: Exception) {
            log("Pumpkin update check failed: ${e.message}")
        }
        for (slug in config.plugins) {
            try {
                val file = ModrinthApi.latestPlugin(slug, config.mcVersion)
                log("Plugin $slug latest: ${file?.fileName ?: "no build for ${config.mcVersion}"}")
            } catch (e: Exception) {
                log("Plugin $slug update check failed: ${e.message}")
            }
        }
    }
}
