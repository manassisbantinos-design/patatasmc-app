package gr.patatasmc.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Import a saved world / adventure map the user already has on the phone
 * (Advanced): a .zip file or a whole folder, picked with Android's file
 * picker (SAF -- no storage permission, no account).
 *
 * Accepted shapes, all common in the wild:
 *  - zip/folder whose root IS the world (level.dat + region/ + datapacks/)
 *  - zip/folder with one world folder inside (MyMap/level.dat, ...)
 *  - a PatatasMC/server backup (world/ + world_nether/ + world_the_end/)
 *  - a singleplayer world (DIM-1/ and DIM1/ inside the world folder;
 *    kept as-is -- Fabric/vanilla use them there, Paper/Leaf migrate)
 *
 * Safety, in order: everything is staged in app-private storage first,
 * level.dat is parsed as real NBT (gzip or raw) and must contain a Data
 * compound, zip entries cannot escape the staging folder (zip-slip),
 * session.lock is dropped (stale lock from another machine), and the
 * current world is backed up to backups/before-import-*.zip BEFORE
 * anything is replaced. A failed import never touches the live world;
 * a failed install rolls the old world back.
 */
object WorldImporter {

    data class WorldInfo(
        val levelName: String?,
        val dataVersion: Int?,
        val sizeBytes: Long,
        val fileCount: Int,
        val regionFiles: Int,
        val datapackCount: Int,
        val hasNether: Boolean,
        val hasEnd: Boolean
    ) {
        fun summary(sourceLabel: String): String {
            val mb = sizeBytes / (1024.0 * 1024.0)
            return buildString {
                append("Source: $sourceLabel\n")
                append("World: ${levelName ?: "(unnamed)"}")
                if (dataVersion != null) append("  ·  DataVersion $dataVersion")
                append("\nSize: ${"%.1f".format(mb)} MB · $fileCount files")
                append("\nRegion files: $regionFiles")
                append("\nDatapacks: $datapackCount")
                append("\nNether: ${if (hasNether) "yes" else "no"}")
                append("  ·  The End: ${if (hasEnd) "yes" else "no"}")
                if (regionFiles == 0)
                    append("\n\n⚠ No region (.mca) files found — " +
                        "this world may be empty or incomplete.")
                append("\n\nYour current world is backed up first " +
                    "(backups/before-import-…zip), then replaced.")
            }
        }
    }

    /** A validated world sitting in staging, ready for [install]. */
    class PreparedImport internal constructor(
        val stagingDir: File,
        val worldDir: File,
        val netherDir: File?,
        val endDir: File?,
        val info: WorldInfo,
        val sourceLabel: String
    )

    private const val MAX_FILES = 200_000
    private const val MAX_DEPTH = 32
    private const val MAX_LEVEL_DAT_BYTES = 64 * 1024 * 1024
    // Zip-bomb bound: a tiny zip can expand without limit; the
    // free-space check alone lets it eat ~2/3 of free storage
    // before failing. 32 GiB total is far above any phone world
    // yet stops an endless expansion stream.
    private const val MAX_TOTAL_BYTES = 32L * 1024 * 1024 * 1024

    private fun stagingRoot(context: Context): File =
        File(Paths.root(context), "import-staging")

    private fun freshStaging(context: Context): File {
        // One import at a time (the UI guards this); leftovers from a
        // cancelled/crashed import are safe to drop.
        stagingRoot(context).deleteRecursively()
        val dir = File(stagingRoot(context), "raw")
        dir.mkdirs()
        return dir
    }

    /** Stage + validate a picked .zip. Throws with a kid-readable message. */
    fun prepareFromZip(context: Context, uri: Uri, log: (String) -> Unit): PreparedImport {
        val label = displayName(context, uri) ?: "picked zip"
        val raw = freshStaging(context)
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not read the picked file.")
        input.use { extractZip(it, raw, log) }
        return finishPrepare(context, raw, label, log)
    }

    /** Stage + validate a picked folder (SAF document tree). */
    fun prepareFromTree(context: Context, uri: Uri, log: (String) -> Unit): PreparedImport {
        val tree = DocumentFile.fromTreeUri(context, uri)
            ?: throw IllegalStateException("Could not open the picked folder.")
        val label = tree.name ?: "picked folder"
        val raw = freshStaging(context)
        var files = 0
        var bytes = 0L
        fun copyDir(src: DocumentFile, dest: File, depth: Int) {
            if (depth > MAX_DEPTH) throw IllegalStateException("Folder is nested too deep.")
            dest.mkdirs()
            // Same guards as extractZip, which this path lacked:
            // a DocumentFile display name is provider-controlled
            // text, not a safe path segment (".." or "a/b" would
            // write outside staging), and some providers (Drive)
            // allow two siblings with the SAME name, so the second
            // level.dat/region file silently overwrote the first
            // -- the swapped-file trick the zip guard stops.
            val seen = HashSet<String>()
            for (child in src.listFiles()) {
                val name = child.name ?: continue
                if (skipName(name)) continue
                if (name.isBlank() || name == "." || name == ".." ||
                    name.contains('/') || name.contains('\\'))
                    throw IllegalStateException(
                        "That folder contains an unsafe name ($name). Import cancelled.")
                if (!seen.add(name))
                    throw IllegalStateException(
                        "That folder contains duplicate $name. Import cancelled.")
                if (child.isDirectory) {
                    copyDir(child, File(dest, name), depth + 1)
                } else if (child.isFile) {
                    if (++files > MAX_FILES)
                        throw IllegalStateException("Too many files in that folder.")
                    val out = File(dest, name)
                    out.parentFile?.mkdirs()
                    val stream = context.contentResolver.openInputStream(child.uri)
                        ?: throw IllegalStateException("Could not read $name.")
                    stream.use { input ->
                        out.outputStream().buffered().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                bytes += n
                                if (bytes > MAX_TOTAL_BYTES)
                                    throw IllegalStateException(
                                        "That folder is larger than " +
                                            "32 GB. Import cancelled.")
                                checkSpace(context, bytes)
                            }
                        }
                    }
                }
            }
        }
        log("Copying world folder \"$label\"…")
        copyDir(tree, raw, 0)
        if (files == 0) throw IllegalStateException("That folder is empty.")
        return finishPrepare(context, raw, label, log)
    }

    /** Stage + validate a zip already on disk (our own backup restore). */
    fun prepareFromZipFile(context: Context, zipFile: File, log: (String) -> Unit): PreparedImport {
        val raw = freshStaging(context)
        zipFile.inputStream().buffered().use { extractZip(it, raw, log) }
        return finishPrepare(context, raw, zipFile.name, log)
    }

    private fun finishPrepare(
        context: Context, raw: File, label: String, log: (String) -> Unit
    ): PreparedImport {
        val found = locateWorld(raw)
            ?: throw IllegalStateException(
                "No Minecraft world found in \"$label\" — there is no " +
                    "level.dat. Pick the world/map folder itself, or a zip " +
                    "that contains it.")
        val (worldDir, netherDir, endDir) = found
        // Some map zips ship datapacks/ next to the world folder instead
        // of inside it; merge those in (never overwriting the world's own).
        val siblingPacks = File(raw, "datapacks")
        if (worldDir != raw && siblingPacks.isDirectory) {
            mergeMissing(siblingPacks, File(worldDir, "datapacks"))
        }
        val level = validateLevelDat(File(worldDir, "level.dat"))
        val info = summarize(worldDir, netherDir, endDir, level)
        log("Import ready: \"${info.levelName ?: label}\" " +
            "(${info.sizeBytes / (1024 * 1024)} MB, ${info.regionFiles} region files, " +
            "${info.datapackCount} datapacks). Waiting for confirmation.")
        return PreparedImport(raw.parentFile!!, worldDir, netherDir, endDir, info, label)
    }

    /**
     * Install a prepared import as server/world (+ world_nether /
     * world_the_end when the import carries them). The current world is
     * backed up first; on any failure the old world is put back.
     * Server must be stopped (caller checks).
     */
    fun install(
        context: Context, prepared: PreparedImport,
        backupPrefix: String, log: (String) -> Unit
    ): File? {
        val serverDir = Paths.serverDir(context)
        // Re-validate right before replacing anything.
        validateLevelDat(File(prepared.worldDir, "level.dat"))

        // Current live world = resolved level-name folders (a
        // custom level-name world must be backed up + parked too,
        // not left orphaned beside the imported "world").
        val level = WorldStore.resolveLevelName(
            serverDir, WorldStore.recordedLevelName(serverDir), log)
        val current = (BackupManager.worldFolders +
            listOf(level, "${level}_nether", "${level}_the_end"))
            .distinct()
            .map { File(serverDir, it) }
            .filter { it.exists() && (it.list()?.isNotEmpty() == true) }
        var backup: File? = null
        if (current.isNotEmpty()) {
            backup = BackupManager.backupWorld(context, backupPrefix, log)
            log("Current world backed up to ${backup.name} before import.")
        }

        val oldDir = File(prepared.stagingDir, "old").apply { mkdirs() }
        val movedOld = mutableListOf<Pair<File, File>>() // parked -> original
        val installed = mutableListOf<File>()
        try {
            for (folder in current) {
                val parked = File(oldDir, folder.name)
                move(folder, parked)
                movedOld += parked to folder
            }
            // Register each destination BEFORE moving: if move() fails
            // part-way (copy fallback), rollback must still delete the
            // partial new folder, or it blocks restoring the old world
            // to the same path (rename/copy onto a non-empty folder).
            installed += File(serverDir, "world")
            move(prepared.worldDir, File(serverDir, "world"))
            prepared.netherDir?.let {
                installed += File(serverDir, "world_nether")
                move(it, File(serverDir, "world_nether"))
            }
            prepared.endDir?.let {
                installed += File(serverDir, "world_the_end")
                move(it, File(serverDir, "world_the_end"))
            }
            // A stale session.lock from the source machine can make the
            // server refuse the world; it is never part of a real import.
            for (dir in installed) File(dir, "session.lock").delete()
            patchLevelName(serverDir)
        } catch (e: Exception) {
            // Roll back: drop the partial new world, put the old one back.
            installed.forEach { it.deleteRecursively() }
            for ((parked, original) in movedOld) {
                try { move(parked, original) } catch (_: Exception) {}
            }
            throw IllegalStateException(
                "Import failed (${e.message}). Your old world was put back" +
                    (backup?.let { " (backup: ${it.name})" } ?: "") + ".")
        }
        prepared.stagingDir.deleteRecursively()
        log("World imported: \"${prepared.info.levelName ?: prepared.sourceLabel}\". " +
            "Start the server to play.")
        return backup
    }

    fun discard(prepared: PreparedImport) {
        prepared.stagingDir.deleteRecursively()
    }

    // ---- locating the world inside staging -------------------------------

    private fun locateWorld(raw: File): Triple<File, File?, File?>? {
        fun hasLevel(dir: File) = File(dir, "level.dat").isFile
        fun dimensions(world: File, parent: File): Triple<File, File?, File?> {
            // Dimension folders follow the level-name, not always
            // "world": a Paper/Leaf backup with level-name=MyMap
            // ships MyMap_nether/MyMap_the_end, which the old
            // world_nether-only lookup silently left behind (fresh
            // empty nether/end after import).
            fun dim(suffix: String): File? =
                listOf(File(parent, "world$suffix"),
                    File(parent, "${world.name}$suffix"))
                    .firstOrNull { it.isDirectory && it != world }
            return Triple(world, dim("_nether"), dim("_the_end"))
        }
        // Paper dimension folders carry their own level.dat; they
        // are not standalone worlds when their base world is also
        // present (same rule as WorldStore.existingWorlds). Without
        // this, a custom level-name backup counted as 3 worlds and
        // the import was refused.
        fun overworlds(parent: File): List<File> {
            val dirs = parent.listFiles()
                ?.filter { it.isDirectory && hasLevel(it) }
                ?: return emptyList()
            val names = dirs.map { it.name }.toSet()
            return dirs.filter { dir ->
                val base = dir.name.removeSuffix("_nether")
                    .removeSuffix("_the_end")
                base == dir.name || base !in names
            }
        }
        if (hasLevel(raw)) return dimensions(raw, raw)
        val world = File(raw, "world")
        if (world.isDirectory && hasLevel(world)) return dimensions(world, raw)
        val candidates = overworlds(raw)
        if (candidates.size == 1) return dimensions(candidates[0], raw)
        if (candidates.size > 1) throw IllegalStateException(
            "That contains ${candidates.size} worlds " +
                "(${candidates.joinToString { it.name }}). " +
                "Pick one world folder at a time.")
        // Double-nested zip: one folder wrapping the world folder.
        val only = raw.listFiles()?.singleOrNull { it.isDirectory }
        if (only != null) {
            if (hasLevel(only)) return dimensions(only, raw)
            val innerWorld = File(only, "world")
            if (innerWorld.isDirectory && hasLevel(innerWorld))
                return dimensions(innerWorld, only)
            val inner = overworlds(only)
            if (inner.size == 1) return dimensions(inner[0], only)
        }
        return null
    }

    private fun summarize(
        worldDir: File, netherDir: File?, endDir: File?,
        level: LevelDatInfo
    ): WorldInfo {
        var size = 0L
        var files = 0
        var regions = 0
        for (root in listOfNotNull(worldDir, netherDir, endDir)) {
            root.walkTopDown().forEach { file ->
                if (file.isFile) {
                    files++
                    size += file.length()
                    if (file.extension.equals("mca", ignoreCase = true)) regions++
                }
            }
        }
        val packs = File(worldDir, "datapacks").listFiles()
            ?.count { it.isDirectory || it.extension.equals("zip", ignoreCase = true) }
            ?: 0
        val hasNether = netherDir != null || File(worldDir, "DIM-1").isDirectory
        val hasEnd = endDir != null || File(worldDir, "DIM1").isDirectory
        return WorldInfo(level.levelName, level.dataVersion, size, files,
            regions, packs, hasNether, hasEnd)
    }

    // ---- zip extraction ---------------------------------------------------

    private fun extractZip(input: InputStream, destDir: File, log: (String) -> Unit) {
        val canonicalDest = destDir.canonicalPath
        var files = 0
        var bytes = 0L
        var nextSpaceCheck = 16L * 1024 * 1024
        val seen = HashSet<String>()
        var sawEntry = false
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                sawEntry = true
                val name = entry.name.replace('\\', '/')
                val base = name.substringAfterLast('/')
                if (!skipName(base) && !name.startsWith("__MACOSX/")) {
                    // Normalise before the duplicate check: keyed on
                    // the raw name, "world//level.dat",
                    // "./world/level.dat" and "world/./level.dat"
                    // all bypassed it and silently overwrote the
                    // first copy -- the swapped level.dat trick the
                    // guard exists to stop. ".." segments are never
                    // legitimate in a world zip; reject them here
                    // instead of letting canonicalisation resolve
                    // them into a different duplicate key.
                    val segments = name.split('/')
                    if (segments.any { it == ".." })
                        throw IllegalStateException(
                            "That zip contains an unsafe path ($name). Import cancelled.")
                    val normalized = segments
                        .filter { it.isNotEmpty() && it != "." }
                        .joinToString("/")
                    if (normalized.isNotEmpty()) {
                    if (normalized.count { it == '/' } > MAX_DEPTH)
                        throw IllegalStateException("That zip is nested too deep.")
                    // Duplicate entries would silently overwrite the
                    // first copy (a classic swapped level.dat trick).
                    if (!entry.isDirectory && !seen.add(normalized))
                        throw IllegalStateException(
                            "That zip contains duplicate file $normalized. Import cancelled.")
                    // Zip-slip guard: nothing may land outside staging.
                    val out = File(destDir, normalized)
                    val canonical = out.canonicalPath
                    if (canonical != canonicalDest &&
                        !canonical.startsWith(canonicalDest + File.separator)) {
                        throw IllegalStateException(
                            "That zip contains an unsafe path ($name). Import cancelled.")
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        if (++files > MAX_FILES)
                            throw IllegalStateException("Too many files in that zip.")
                        out.parentFile?.mkdirs()
                        var entryBytes = 0L
                        out.outputStream().buffered().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zip.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                bytes += n
                                entryBytes += n
                                // level.dat over the cap is rejected
                                // by validation anyway; abort during
                                // extraction instead of writing it all.
                                if (base == "level.dat" &&
                                    entryBytes > MAX_LEVEL_DAT_BYTES)
                                    throw IllegalStateException(
                                        "That zip's level.dat is implausibly " +
                                            "large. Import cancelled.")
                                if (bytes > MAX_TOTAL_BYTES)
                                    throw IllegalStateException(
                                        "That zip expands to more than " +
                                            "32 GB. Import cancelled.")
                                if (bytes >= nextSpaceCheck) {
                                    checkSpace(destDir, bytes)
                                    nextSpaceCheck = bytes + 16L * 1024 * 1024
                                }
                            }
                        }
                    }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        if (!sawEntry || files == 0)
            throw IllegalStateException("That file is not a readable zip, or it is empty.")
        log("Unzipped $files files (${bytes / (1024 * 1024)} MB).")
    }

    private fun skipName(name: String): Boolean =
        name == "session.lock" || name == ".DS_Store" || name == "Thumbs.db"

    private fun checkSpace(context: Context, stagedBytes: Long) =
        checkSpace(Paths.root(context), stagedBytes)

    private fun checkSpace(near: File, stagedBytes: Long) {
        // Staging + the before-import backup both need room.
        if (near.usableSpace < stagedBytes / 2 + 64L * 1024 * 1024)
            throw IllegalStateException(
                "Not enough free storage to import this world safely. " +
                    "Delete old backups or apps and try again.")
    }

    private fun mergeMissing(src: File, dest: File) {
        dest.mkdirs()
        src.walkTopDown().forEach { file ->
            if (file.isFile) {
                val target = File(dest, file.relativeTo(src).path)
                if (!target.exists()) {
                    target.parentFile?.mkdirs()
                    file.copyTo(target)
                }
            }
        }
    }

    private fun move(src: File, dest: File) {
        dest.parentFile?.mkdirs()
        if (src.renameTo(dest)) return
        // Same app-private filesystem, so rename should work; copy as a
        // fallback and only delete the source once the copy is complete.
        src.copyRecursively(dest, overwrite = false)
        src.deleteRecursively()
    }

    private fun patchLevelName(serverDir: File) {
        val props = File(serverDir, "server.properties")
        if (!props.exists()) return
        val lines = props.readLines().toMutableList()
        val idx = lines.indexOfFirst { it.startsWith("level-name=") }
        if (idx >= 0 && lines[idx] != "level-name=world") {
            lines[idx] = "level-name=world"
            // Atomic tmp+rename, never truncate-in-place: a crash or
            // failure mid-write must not corrupt server.properties.
            // This runs inside install()'s try-block, so on failure
            // the original file is still intact and rollback (old
            // world restored) matches the untouched level-name.
            // No copy-over fallback -- that would truncate the live
            // file again; same-folder rename should not fail, and
            // if it does, throwing keeps rollback consistent.
            val tmp = File(serverDir, "server.properties.tmp")
            try {
                tmp.outputStream().use { out ->
                    out.write((lines.joinToString("\n") + "\n")
                        .toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                if (!tmp.renameTo(props))
                    throw IllegalStateException(
                        "Could not update server.properties.")
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        DocumentFile.fromSingleUri(context, uri)?.name
    } catch (_: Exception) {
        null
    }

    // ---- level.dat (NBT) validation --------------------------------------

    class LevelDatInfo(val levelName: String?, val dataVersion: Int?)

    /**
     * Parse level.dat as NBT (gzip-compressed or raw). A real world file
     * is a root compound holding a "Data" compound; anything else -- a
     * renamed text file, a truncated download, a Bedrock level.dat --
     * is rejected before it can replace the current world.
     */
    fun validateLevelDat(file: File): LevelDatInfo {
        if (!file.isFile || file.length() == 0L)
            throw IllegalStateException("level.dat is missing or empty — not a Java world.")
        if (file.length() > MAX_LEVEL_DAT_BYTES)
            throw IllegalStateException("level.dat is suspiciously large — not a Java world.")
        val raw = file.readBytes()
        val nbt = if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            try {
                // Bounded decompression: the 64 MB cap above is on
                // the compressed file, but gzip of repeated bytes
                // expands ~1000x, so readBytes() here could try to
                // allocate gigabytes and OOM-kill the app on a
                // crafted/corrupt level.dat instead of rejecting
                // it. A real level.dat decompresses to a few MB;
                // anything past the same 64 MB limit is rejected.
                val out = java.io.ByteArrayOutputStream()
                GZIPInputStream(ByteArrayInputStream(raw)).use { gz ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = gz.read(buf)
                        if (n < 0) break
                        if (out.size() + n > MAX_LEVEL_DAT_BYTES)
                            throw IllegalStateException(
                                "level.dat expands past " +
                                    "${MAX_LEVEL_DAT_BYTES / (1024 * 1024)} MB " +
                                    "when decompressed — not a Java world.")
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray()
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException("level.dat is corrupt (gzip: ${e.message}).")
            }
        } else raw
        return try {
            NbtReader(nbt).readLevelDat()
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(
                "level.dat could not be read (${e.message ?: "bad NBT"}) — " +
                    "not a valid Java world (Bedrock worlds do not work here).")
        }
    }

    /** Minimal big-endian NBT walker: finds Data.LevelName / DataVersion. */
    private class NbtReader(bytes: ByteArray) {
        private val input = DataInputStream(ByteArrayInputStream(bytes))

        fun readLevelDat(): LevelDatInfo {
            val rootType = input.readUnsignedByte()
            if (rootType != 10)
                throw IllegalStateException("level.dat root is not an NBT compound.")
            readString() // root name (usually empty)
            var levelName: String? = null
            var dataVersion: Int? = null
            var sawData = false
            readCompound { name, type ->
                if (name == "Data" && type == 10) {
                    sawData = true
                    readCompound { innerName, innerType ->
                        when {
                            innerName == "LevelName" && innerType == 8 ->
                                levelName = readString()
                            innerName == "DataVersion" && innerType == 3 ->
                                dataVersion = input.readInt()
                            else -> skip(innerType)
                        }
                    }
                } else skip(type)
            }
            if (!sawData)
                throw IllegalStateException(
                    "level.dat has no Data section — not a valid Java world.")
            return LevelDatInfo(levelName, dataVersion)
        }

        /** Read compound entries until TAG_End; handler consumes each payload. */
        private fun readCompound(handler: (String, Int) -> Unit) {
            while (true) {
                val type = try {
                    input.readUnsignedByte()
                } catch (e: EOFException) {
                    throw IllegalStateException("level.dat is truncated.")
                }
                if (type == 0) return
                if (type > 12) throw IllegalStateException("Bad NBT tag $type in level.dat.")
                val name = readString()
                handler(name, type)
            }
        }

        private fun readString(): String {
            val len = input.readUnsignedShort()
            val buf = ByteArray(len)
            input.readFully(buf)
            return String(buf, Charsets.UTF_8)
        }

        private fun skip(type: Int) {
            when (type) {
                1 -> input.skipBytes(1)
                2 -> input.skipBytes(2)
                3, 5 -> input.skipBytes(4)
                4, 6 -> input.skipBytes(8)
                7 -> skipBytes(input.readInt().toLong())
                8 -> skipBytes(input.readUnsignedShort().toLong())
                9 -> {
                    val elemType = input.readUnsignedByte()
                    val count = input.readInt()
                    if (count < 0) throw IllegalStateException("Bad NBT list in level.dat.")
                    repeat(count) { skip(elemType) }
                }
                10 -> readCompound { _, innerType -> skip(innerType) }
                11 -> skipBytes(input.readInt().toLong() * 4)
                12 -> skipBytes(input.readInt().toLong() * 8)
                else -> throw IllegalStateException("Bad NBT tag $type in level.dat.")
            }
        }

        private fun skipBytes(count: Long) {
            if (count < 0) throw IllegalStateException("Bad NBT length in level.dat.")
            var left = count
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped <= 0) throw EOFException("level.dat is truncated.")
                left -= skipped
            }
        }
    }
}
