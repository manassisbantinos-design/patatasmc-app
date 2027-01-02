package gr.patatasmc.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * World persistence guard + videogame-style save slots.
 *
 * The live world lives in filesDir/patatasmc/server/<level-name>
 * (default "world", plus <level>_nether / <level>_the_end on
 * Paper/Leaf, DIM-1/DIM1 inside on Fabric/vanilla). Android keeps
 * filesDir across APK install-over updates, Easy/Advanced switches
 * and server-name changes (the name is only the MOTD, never the
 * level folder). The one way a "new empty world" could appear was
 * a level-name in server.properties pointing at a folder with no
 * level.dat while the real world sat in another folder -- e.g. a
 * hand edit, an imported map, or an engine switch. [WorldStore]
 * detects that before every start and re-points level-name at the
 * existing world instead of letting the server generate a fresh
 * one. It never renames, moves or deletes a world folder.
 */
object WorldStore {

    private val NON_WORLD_DIRS = setOf(
        "plugins", "mods", "config", "libraries", "logs", "backups",
        "import-staging", "tmp", "downloads", "bin", "cache",
        "crash-reports", "debug", "versions"
    )

    /** Folders in serverDir that look like a real overworld. */
    fun existingWorlds(serverDir: File): List<File> {
        val children = serverDir.listFiles()?.filter {
            it.isDirectory && it.name !in NON_WORLD_DIRS &&
                !it.name.startsWith(".") &&
                File(it, "level.dat").isFile
        } ?: return emptyList()
        val names = children.map { it.name }.toSet()
        // Paper dimension folders also carry a level.dat; they are
        // not standalone overworlds when their base world exists.
        return children.filter { dir ->
            val base = dir.name.removeSuffix("_nether")
                .removeSuffix("_the_end")
            base == dir.name || base !in names
        }
    }

    fun levelFolders(serverDir: File, levelName: String): List<File> =
        listOf(levelName, "${levelName}_nether", "${levelName}_the_end")
            .map { File(serverDir, it) }

    /** Level name recorded in server.properties, or null. */
    fun recordedLevelName(serverDir: File): String? = try {
        File(serverDir, "server.properties").takeIf { it.isFile }
            ?.readLines()
            ?.firstOrNull { it.startsWith("level-name=") }
            ?.substringAfter("=")?.trim()
            ?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private fun safeLevelName(name: String?): String? =
        name?.takeIf {
            it.isNotBlank() && !it.contains('/') && !it.contains('\\') &&
                it != "." && it != ".."
        }

    private fun regionCount(world: File): Int =
        File(world, "region").listFiles()
            ?.count { it.name.endsWith(".mca") } ?: 0

    /**
     * Decide the level-name for this start. An existing world always
     * wins over a stale/blank level-name; only a truly first start
     * (no level.dat anywhere) creates a new world, in "world".
     */
    fun resolveLevelName(
        serverDir: File, recorded: String?, log: (String) -> Unit
    ): String {
        val worlds = existingWorlds(serverDir)
        val wanted = safeLevelName(recorded)
        if (wanted != null && worlds.any { it.name == wanted }) {
            log("[PatatasMC] Existing world loaded/reused: " +
                "'$wanted' (saved on this phone, not regenerated)")
            return wanted
        }
        if (worlds.isNotEmpty()) {
            val chosen = worlds.firstOrNull { it.name == "world" }
                ?: worlds.maxWithOrNull(
                    compareBy<File> { regionCount(it) }
                        .thenBy { File(it, "level.dat").lastModified() }
                )!!
            if (wanted != null && wanted != chosen.name) {
                log("[PatatasMC] level-name was '$wanted' but the " +
                    "saved world is '${chosen.name}'; reusing " +
                    "'${chosen.name}' instead of creating a new " +
                    "empty world. Nothing was deleted.")
            } else {
                log("[PatatasMC] Existing world loaded/reused: " +
                    "'${chosen.name}' (saved on this phone, " +
                    "not regenerated)")
            }
            return chosen.name
        }
        val fresh = wanted ?: "world"
        log("[PatatasMC] No saved world yet; a new world will be " +
            "created in '$fresh' and reused on every later start.")
        return fresh
    }
}

/**
 * Save slots, like a videogame: named snapshots of the current
 * world (+ playerdata inside it, dimensions, and the config needed
 * to resume) stored under filesDir/patatasmc/saves/<id>/, so they
 * persist across restarts and APK install-over updates.
 *
 * Safety rules, no exceptions:
 *  - create/load only while the server is stopped (caller checks);
 *  - loading first backs up the current world
 *    (backups/before-load-slot-*.zip) and the current config, and
 *    rolls back on failure (WorldImporter.install);
 *  - delete/rename only ever touch the slot's own folder, and the
 *    UI asks for confirmation first;
 *  - the live world is never overwritten without that backup.
 */
object SaveSlots {

    data class Slot(
        val id: String,
        val name: String,
        val createdMs: Long,
        val sizeBytes: Long,
        val levelName: String,
        val mcVersion: String,
        val engine: String,
        val zip: File
    ) {
        fun label(): String {
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(Date(createdMs))
            val mb = sizeBytes / (1024.0 * 1024.0)
            val meta = listOf(mcVersion, engine)
                .filter { it.isNotBlank() }.joinToString(" · ")
            return "🎮 $name — $date · ${"%.1f".format(mb)} MB" +
                if (meta.isBlank()) "" else " · $meta"
        }
    }

    private val ID_OK = Regex("[A-Za-z0-9._-]+")

    fun savesDir(context: Context): File =
        File(Paths.root(context), "saves").apply { mkdirs() }

    private fun slotDir(context: Context, id: String): File {
        // ID_OK alone matches "." and ".." (dots are in the class),
        // which would point slotDir at the saves folder or its
        // parent. Generated ids are always "slot-<stamp>", so a
        // leading dot is never legitimate.
        require(ID_OK.matches(id) && !id.startsWith(".")) {
            "Bad save slot id"
        }
        return File(savesDir(context), id)
    }

    fun list(context: Context): List<Slot> {
        val saves = savesDir(context)
        // A kill mid-create() leaves saves/slot-<stamp>/save.zip.tmp
        // behind: catch only runs on Exception, not process death.
        // list() hides it (no save.zip), so a world-sized orphan ate
        // storage forever. Prune slot dirs with no save.zip whose
        // newest file is >24h old; a create running now is fresh
        // and stays untouched.
        val staleBefore = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        saves.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            if (File(dir, "save.zip").isFile) return@forEach
            val newest = dir.walkTopDown().filter { it.isFile }
                .maxOfOrNull { it.lastModified() } ?: dir.lastModified()
            if (newest in 1 until staleBefore &&
                dir.canonicalPath.startsWith(
                    saves.canonicalPath + File.separator)) {
                dir.deleteRecursively()
            }
        }
        val dirs = saves.listFiles()
            ?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val zip = File(dir, "save.zip")
            if (!zip.isFile) return@mapNotNull null
            val meta = Properties()
            try {
                File(dir, "meta.properties").takeIf { it.isFile }
                    ?.inputStream()?.use { meta.load(it) }
            } catch (_: Exception) {}
            Slot(
                id = dir.name,
                name = meta.getProperty("name")?.takeIf { it.isNotBlank() }
                    ?: dir.name,
                createdMs = meta.getProperty("createdMs")?.toLongOrNull()
                    ?: zip.lastModified(),
                sizeBytes = zip.length(),
                levelName = meta.getProperty("levelName") ?: "world",
                mcVersion = meta.getProperty("mcVersion") ?: "",
                engine = meta.getProperty("engine") ?: "",
                zip = zip
            )
        }.sortedByDescending { it.createdMs }
    }

    /**
     * Snapshot the current world into a new slot. World folders are
     * stored normalised as world/ + world_nether/ + world_the_end/
     * (whatever the live level-name is), so loading always lands in
     * the stable "world" folder. Config needed to resume rides
     * along under patatasmc-slot/.
     */
    fun create(
        context: Context, name: String, config: ServerConfig?,
        log: (String) -> Unit
    ): Slot {
        val serverDir = Paths.serverDir(context)
        val level = WorldStore.resolveLevelName(
            serverDir, WorldStore.recordedLevelName(serverDir), log)
        val worldDir = File(serverDir, level)
        require(File(worldDir, "level.dat").isFile) {
            "No saved world yet — start the server once, play, " +
                "stop it, then save a slot."
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date())
        var id = "slot-$stamp"
        var suffix = 2
        while (slotDir(context, id).exists()) id = "slot-$stamp-${suffix++}"
        val dir = slotDir(context, id).apply { mkdirs() }
        val tmp = File(dir, "save.zip.tmp")
        val zipFile = File(dir, "save.zip")
        try {
            ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                fun addTree(src: File, entryPrefix: String) {
                    if (!src.isDirectory) return
                    val rootPath = src.canonicalPath
                    src.walkTopDown().filter { it.isFile }.forEach { f ->
                        // Same guard as BackupManager: never ship
                        // locks/secrets, never follow a symlink out
                        // of the world folder into the slot zip.
                        if (f.name == "session.lock" ||
                            f.name == "key.pem") return@forEach
                        if (!f.canonicalPath.startsWith(
                                rootPath + File.separator)) return@forEach
                        val rel = f.relativeTo(src).path
                            .replace(File.separatorChar, '/')
                        zip.putNextEntry(ZipEntry("$entryPrefix/$rel"))
                        f.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                addTree(worldDir, "world")
                addTree(File(serverDir, "${level}_nether"), "world_nether")
                addTree(File(serverDir, "${level}_the_end"), "world_the_end")
                // Config needed to resume the same server.
                val configFiles = mutableListOf<File>()
                for (rel in listOf(
                    "server.properties", "bukkit.yml", "spigot.yml",
                    "config/paper-global.yml",
                    "config/paper-world-defaults.yml",
                    "config/leaf-global.yml"
                )) File(serverDir, rel).takeIf { it.isFile }
                    ?.let { configFiles += it }
                for (f in configFiles) {
                    val rel = f.relativeTo(serverDir).path
                        .replace(File.separatorChar, '/')
                    zip.putNextEntry(ZipEntry("patatasmc-slot/$rel"))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            require(tmp.length() > 0) { "Save slot zip came out empty" }
            // Catch truncated/corrupt zip now, not at load time:
            // full CRC read-back, not just central-directory parse
            // (see BackupManager.verifyZip).
            BackupManager.verifyZip(tmp, "world/level.dat")
            if (!tmp.renameTo(zipFile)) {
                tmp.copyTo(zipFile, overwrite = true); tmp.delete()
            }
            val meta = Properties().apply {
                setProperty("name", name.ifBlank { "Save $stamp" })
                setProperty("createdMs", System.currentTimeMillis().toString())
                setProperty("levelName", level)
                setProperty("mcVersion", config?.mcVersion ?: "")
                setProperty("engine", config?.engine?.name ?: "")
            }
            val metaTmp = File(dir, "meta.properties.tmp")
            metaTmp.outputStream().use { meta.store(it, "PatatasMC save slot") }
            if (!metaTmp.renameTo(File(dir, "meta.properties"))) {
                metaTmp.copyTo(File(dir, "meta.properties"), overwrite = true)
                metaTmp.delete()
            }
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw IllegalStateException("Could not create save slot: ${e.message}")
        }
        val slot = list(context).first { it.id == id }
        log("[PatatasMC] Save slot created: '${slot.name}' " +
            "(${slot.sizeBytes / (1024 * 1024)} MB, world '$level' " +
            "+ playerdata + config).")
        return slot
    }

    fun rename(context: Context, slot: Slot, newName: String) {
        require(newName.isNotBlank()) { "Name cannot be empty" }
        val metaFile = File(slotDir(context, slot.id), "meta.properties")
        val meta = Properties()
        try {
            metaFile.takeIf { it.isFile }?.inputStream()
                ?.use { meta.load(it) }
        } catch (_: Exception) {}
        meta.setProperty("name", newName.trim())
        // Atomic like create(): writing metaFile directly truncates
        // it in place, so a crash/power loss mid-rename would lose
        // the whole meta (name/date/version), not just the new
        // name. Keep store(OutputStream) so non-Latin1 names stay
        // \u-escaped for load(InputStream) in list().
        val metaTmp = File(metaFile.parentFile, "meta.properties.tmp")
        metaTmp.outputStream().use { meta.store(it, "PatatasMC save slot") }
        if (!metaTmp.renameTo(metaFile)) {
            metaTmp.copyTo(metaFile, overwrite = true)
            metaTmp.delete()
        }
    }

    /** Delete only this slot's own folder. UI confirms first. */
    fun delete(context: Context, slot: Slot) {
        val dir = slotDir(context, slot.id)
        require(dir.canonicalPath.startsWith(
            savesDir(context).canonicalPath + File.separator)) {
            "Refusing to delete outside the saves folder"
        }
        dir.deleteRecursively()
    }

    /**
     * Load a slot as the live world. The current world is backed up
     * first and put back if anything fails (WorldImporter.install);
     * slot config is restored afterwards with level-name pinned to
     * the stable "world" folder, and the pre-load config is kept
     * under backups/config-backups/.
     */
    fun load(context: Context, slot: Slot, log: (String) -> Unit): File? {
        val serverDir = Paths.serverDir(context)
        // Stage slot config first, before touching the live world.
        val configStage = File(Paths.root(context), "slot-config-staging")
        configStage.deleteRecursively(); configStage.mkdirs()
        var stagedConfig = 0
        // Only the config files create() writes, each capped:
        // staging used to copy any patatasmc-slot/ entry with no
        // size limit, so a crafted slot zip could fill storage
        // (zip bomb) before the world install even started.
        val allowedConfig = setOf(
            "server.properties", "bukkit.yml", "spigot.yml",
            "config/paper-global.yml",
            "config/paper-world-defaults.yml",
            "config/leaf-global.yml")
        ZipFile(slot.zip).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory ||
                    !e.name.startsWith("patatasmc-slot/")) continue
                val rel = e.name.removePrefix("patatasmc-slot/")
                if (rel !in allowedConfig) continue
                val out = File(configStage, rel)
                if (!out.canonicalPath.startsWith(
                        configStage.canonicalPath + File.separator)) continue
                out.parentFile?.mkdirs()
                var copied = 0L
                zip.getInputStream(e).use { input ->
                    out.outputStream().use { sink ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            copied += n
                            require(copied <= 1_048_576L) {
                                "Slot config $rel is too large" }
                            sink.write(buf, 0, n)
                        }
                    }
                }
                stagedConfig++
            }
        }
        val prepared = WorldImporter.prepareFromZipFile(context, slot.zip, log)
        val backup: File?
        try {
            backup = WorldImporter.install(
                context, prepared, "before-load-slot", log)
        } catch (e: Exception) {
            WorldImporter.discard(prepared)
            configStage.deleteRecursively()
            throw e
        }
        if (stagedConfig > 0) {
            try {
                // Keep the pre-load config, then restore the slot's.
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(Date())
                val keep = File(
                    File(BackupManager.backupsDir(context), "config-backups"),
                    "pre-slot-$stamp").apply { mkdirs() }
                configStage.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(configStage).path
                    val live = File(serverDir, rel)
                    if (live.isFile) {
                        val kept = File(keep, rel)
                        kept.parentFile?.mkdirs()
                        live.copyTo(kept, overwrite = true)
                    }
                    live.parentFile?.mkdirs()
                    if (rel == "server.properties") {
                        // Pin the stable folder the slot was loaded
                        // into; every other saved setting resumes.
                        val lines = f.readLines().toMutableList()
                        val idx = lines.indexOfFirst {
                            it.startsWith("level-name=")
                        }
                        if (idx >= 0) lines[idx] = "level-name=world"
                        else lines += "level-name=world"
                        AtomicFiles.writeText(
                            live, lines.joinToString("\n") + "\n")
                    } else {
                        val tmp = File(live.parentFile, live.name + ".tmp")
                        f.copyTo(tmp, overwrite = true)
                        if (!tmp.renameTo(live)) {
                            tmp.copyTo(live, overwrite = true); tmp.delete()
                        }
                    }
                }
                log("[PatatasMC] Save slot config restored " +
                    "($stagedConfig files; previous config kept in " +
                    "backups/config-backups/${keep.name}).")
            } catch (e: Exception) {
                log("[PatatasMC] World loaded, but slot config " +
                    "restore failed (${e.message}); current config kept.")
            }
        }
        configStage.deleteRecursively()
        log("[PatatasMC] Save slot loaded: '${slot.name}'. " +
            (backup?.let { "Previous world backed up to ${it.name}. " }
                ?: "") + "Start the server to play it.")
        return backup
    }
}
