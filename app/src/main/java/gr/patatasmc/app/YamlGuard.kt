package gr.patatasmc.app

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Atomic text writes for config files.
 *
 * A plain File.writeText truncates first and writes second: if the
 * phone kills the app / the server force-stops in between (exactly
 * the crash loop of 2026-12-25), the config is left half-written and
 * the next start dies inside Configurate/SnakeYAML with a screen of
 * stack frames. Writing a temp file in the same folder, fsyncing it
 * and renaming over the target means the config on disk is always
 * either the old complete file or the new complete file.
 */
object AtomicFiles {
    fun writeText(file: File, text: String) {
        val parent = file.parentFile ?: File(".")
        parent.mkdirs()
        // A kill mid-write orphans the hidden tmp below forever
        // (unique nanoTime name, nothing else ever lists it).
        // Prune stale siblings for this file only; a fresh one is
        // a concurrent write in progress and stays untouched.
        val staleBefore = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        parent.listFiles()?.forEach {
            if (it.name.startsWith(".${file.name}.tmp-") &&
                it.lastModified() in 1 until staleBefore) it.delete()
        }
        val tmp = File(parent, ".${file.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                try { out.fd.sync() } catch (_: Exception) {}
            }
            if (!tmp.renameTo(file)) {
                // Same-folder rename should not fail on Android; fall
                // back to copy so the save still lands.
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}

/**
 * Defensive YAML config repair, run before every server start.
 *
 * Why: on 2026-12-25 the Leaf server crashed inside
 * org.spongepowered.configurate.yaml (the YAML loader Paper/Leaf,
 * Geyser/Floodgate and LuckPerms all use) and stopped with exit
 * code 0; the root "Caused by" line was buried under hundreds of
 * stack frames. The usual causes on a phone are a config truncated
 * by a crash/force-kill during a save, duplicate keys created by
 * patching, or a hand edit in the file manager. None of those
 * should brick the server for a kid.
 *
 * The validator is deliberately conservative: it only flags
 * high-confidence corruption (empty/truncated file, invalid UTF-8,
 * control characters, tab indentation, duplicate sibling keys,
 * unbalanced flow collections, "mapping values are not allowed"
 * plain scalars, stray top-level lines). Anything it cannot prove
 * broken is left exactly as the user/plugin wrote it.
 *
 * Repair = back the broken file up under
 * server/backups/config-backups/, delete it, and let Leaf/the
 * plugin regenerate its default on this start (Geyser is re-seeded
 * with the floodgate settings immediately). Only config files are
 * ever touched -- never the world, player data, plugin data
 * folders or keys.
 */
object YamlGuard {

    data class Issue(val line: Int, val message: String) {
        override fun toString(): String =
            if (line > 0) "$message (line $line)" else message
    }

    // Real configs are KBs. A multi-MB "config" (log renamed, runaway
    // plugin dump) must not be read whole into a phone heap already
    // sharing RAM with the server: readBytes() on it can OOM-kill the
    // app before the server even starts. Oversize is not provable
    // corruption, so per the conservative rule above we skip it and
    // leave the file exactly as-is (never delete what we cannot prove
    // broken); Leaf/SnakeYAML will surface its own error if it is bad.
    private const val MAX_VALIDATE_BYTES = 16L * 1024 * 1024

    /** Null = no provable corruption found. */
    fun validate(file: File): Issue? {
        if (!file.isFile) return null
        if (file.length() > MAX_VALIDATE_BYTES) return null
        val bytes = try { file.readBytes() } catch (e: Exception) {
            return Issue(0, "cannot read file: ${e.message}")
        }
        if (bytes.isEmpty())
            return Issue(0, "file is empty (truncated save?)")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            return Issue(0, "file is not valid UTF-8 text")
        }
        if (text.isBlank() || text.lines().all {
                it.isBlank() || it.trimStart().startsWith("#")
            })
            return Issue(0, "file has no settings (truncated save?)")
        for ((i, c) in text.withIndex()) {
            if (c == '\u0000' || (c.code < 0x20 && c !in "\n\r\t"))
                return Issue(text.take(i).count { it == '\n' } + 1,
                    "control character in file (corrupt/truncated save)")
        }

        val lines = text.lines()
        val stack = mutableListOf<Pair<Int, String>>() // indent to key
        val seen = mutableMapOf<String, Int>() // path|indent|key -> line
        var blockScalarIndent: Int? = null
        var flowDepth = 0
        var listBase: Int? = null
        var seenAnyKey = false

        for ((index, raw) in lines.withIndex()) {
            val lineNo = index + 1
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = raw.takeWhile { it == ' ' }.length
            // Block scalar (| or >) content is free text: a tab
            // after the content indent is content (e.g. a MOTD or
            // lore line), not YAML indentation. Checking tabs
            // first flagged such valid configs as corrupt and
            // repairBrokenConfigs then deleted/regenerated them,
            // losing the user's settings. Only lines that end
            // the block scalar (indent <= bs) get the tab check.
            val bs = blockScalarIndent
            if (bs != null) {
                if (indent > bs) continue
                blockScalarIndent = null
            }
            if (raw.getOrNull(indent) == '\t')
                return Issue(lineNo,
                    "tab indentation (YAML forbids tabs for indent)")
            // Flow collection continuation lines.
            if (flowDepth > 0) {
                flowDepth += flowDelta(raw)
                if (flowDepth < 0)
                    return Issue(lineNo, "unbalanced flow brackets ] }")
                continue
            }
            if (trimmed == "---" || trimmed == "...") {
                stack.clear(); seen.clear(); listBase = null
                continue
            }
            if (trimmed == "-" || trimmed.startsWith("- ")) {
                // Sequence item: keys inside items repeat legally,
                // so duplicate detection pauses until dedent.
                if (listBase == null || indent < listBase!!)
                    listBase = indent
                while (stack.isNotEmpty() && stack.last().first > indent)
                    stack.removeAt(stack.lastIndex)
                continue
            }
            val key = keyOf(trimmed)
            if (key == null) {
                // Plain-scalar continuation lines are indented; a
                // stray top-level line after mappings started is a
                // truncated/corrupt config, not valid YAML.
                if (seenAnyKey && indent == 0)
                    return Issue(lineNo,
                        "line is not a 'key: value' setting (truncated config?)")
                continue
            }
            seenAnyKey = true
            val value = valueOf(trimmed)
            // Block scalar start?
            if (value != null &&
                Regex("""[|>][+-]?\d*\s*(#.*)?""").matches(value.trim()))
                blockScalarIndent = indent
            // Flow collection start?
            val v = value?.trim().orEmpty()
            if (v.startsWith("[") || v.startsWith("{")) {
                flowDepth += flowDelta(v)
                if (flowDepth < 0)
                    return Issue(lineNo, "unbalanced flow brackets ] }")
            } else if (v.isNotEmpty() && !v.startsWith("\"") &&
                !v.startsWith("'") && !v.startsWith("|") &&
                !v.startsWith(">") && !v.startsWith("&") &&
                !v.startsWith("*") && !v.startsWith("!")) {
                // Plain scalar: ": " inside (or a trailing colon)
                // is SnakeYAML's "mapping values are not allowed
                // here". Strip a trailing comment first.
                val plain = v.substringBefore(" #").trim()
                if (plain.contains(": ") || plain.endsWith(":"))
                    return Issue(lineNo,
                        "unquoted ':' inside value of '$key' " +
                            "(mapping values are not allowed here)")
            }
            // Duplicate sibling keys (outside sequences).
            val lb = listBase
            if (lb != null && indent <= lb) listBase = null
            if (listBase == null && key != "<<") {
                while (stack.isNotEmpty() && stack.last().first >= indent)
                    stack.removeAt(stack.lastIndex)
                val path = stack.joinToString("/") { it.second }
                val id = "$path|$indent|$key"
                val first = seen[id]
                if (first != null)
                    return Issue(lineNo,
                        "duplicate key '$key' (first at line $first)")
                seen[id] = lineNo
                stack += indent to key
            }
        }
        if (flowDepth > 0)
            return Issue(lines.size,
                "unbalanced flow brackets [ { (truncated config?)")
        return null
    }

    private fun keyOf(trimmed: String): String? {
        if (trimmed.startsWith("#") || trimmed.startsWith("-")) return null
        // Quoted key: "my key": value / 'my key': value
        if (trimmed.startsWith("\"") || trimmed.startsWith("'")) {
            val quote = trimmed[0]
            val end = trimmed.indexOf(quote, 1)
            if (end <= 0) return null
            val rest = trimmed.substring(end + 1).trimStart()
            if (!rest.startsWith(":")) return null
            return trimmed.substring(1, end)
        }
        val idx = trimmed.indexOf(':')
        if (idx <= 0) return null
        val after = trimmed.getOrNull(idx + 1)
        if (after != null && after != ' ' && after != '\t') return null
        val key = trimmed.substring(0, idx).trim()
        if (key.isEmpty() || key.contains(" #")) return null
        return key
    }

    private fun valueOf(trimmed: String): String? {
        val idx = if (trimmed.startsWith("\"") || trimmed.startsWith("'")) {
            val end = trimmed.indexOf(trimmed[0], 1)
            if (end <= 0) return null
            trimmed.indexOf(':', end)
        } else trimmed.indexOf(':')
        if (idx < 0) return null
        return trimmed.substring(idx + 1).trim()
    }

    /** Net [ { minus ] } outside quotes. */
    private fun flowDelta(s: String): Int {
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                quote != null -> {
                    if (c == '\\' && quote == '"') i++
                    else if (c == quote) quote = null
                }
                c == '"' || c == '\'' -> quote = c
                c == '#' && (i == 0 || s[i - 1] == ' ') -> return depth
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> depth--
            }
            i++
        }
        return depth
    }

    /**
     * Validate every config the app/server/plugin stack reads at
     * boot and repair the provably broken ones. Returns the files
     * that were backed up + removed for regeneration.
     */
    fun repairBrokenConfigs(
        serverDir: File, log: (String) -> Unit
    ): List<File> {
        val candidates = mutableListOf<File>()
        candidates += File(serverDir, "spigot.yml")
        candidates += File(serverDir, "bukkit.yml")
        File(serverDir, "config").listFiles()
            ?.filter { it.isFile && it.extension in listOf("yml", "yaml") }
            ?.sortedBy { it.name }?.let { candidates += it }
        // Fabric/NeoForge Geyser config lives under config/<mod>/.
        File(serverDir, "config").listFiles()
            ?.filter { it.isDirectory }?.sortedBy { it.name }
            ?.forEach { dir ->
                candidates += File(dir, "config.yml")
                candidates += File(dir, "config.yaml")
            }
        File(serverDir, "plugins").listFiles()
            ?.filter { it.isDirectory }?.sortedBy { it.name }
            ?.forEach { dir ->
                candidates += File(dir, "config.yml")
                candidates += File(dir, "config.yaml")
            }

        val repaired = mutableListOf<File>()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            .format(Date())
        for (file in candidates) {
            if (!file.isFile) continue
            val issue = validate(file) ?: continue
            val rel = file.relativeTo(serverDir).path
            val backupDir = File(serverDir, "backups/config-backups")
                .apply { mkdirs() }
            var backup = File(backupDir,
                rel.replace('/', '_').replace('\\', '_') +
                    ".$stamp.broken")
            var n = 2
            while (backup.exists()) {
                backup = File(backupDir,
                    rel.replace('/', '_') + ".$stamp-${n++}.broken")
            }
            try {
                file.copyTo(backup, overwrite = false)
            } catch (e: Exception) {
                log("[PatatasMC] Broken config $rel ($issue) but " +
                    "backup failed (${e.message}); leaving it untouched.")
                continue
            }
            if (!file.delete()) {
                log("[PatatasMC] Broken config $rel ($issue); backup " +
                    "saved but the file could not be removed.")
                continue
            }
            repaired += file
            log("[PatatasMC] Broken config repaired: $rel -- $issue. " +
                "Backup: backups/config-backups/${backup.name}. " +
                "A fresh default is generated on this start; world " +
                "and player data are untouched.")
            // Geyser: re-seed immediately so Bedrock keeps the
            // floodgate auth the app promises, instead of Geyser's
            // online-mode default.
            if (rel.replace('\\', '/') in listOf(
                    "plugins/Geyser-Spigot/config.yml",
                    "config/Geyser-Fabric/config.yml",
                    "config/Geyser-NeoForge/config.yml")) {
                AtomicFiles.writeText(file, GEYSER_SEED)
                log("[PatatasMC] Geyser config re-seeded " +
                    "(Bedrock 19132, auth-type floodgate).")
            }
            // Leaf/Paper defaults regenerated: let the one-time
            // phone optimizations re-apply on this start.
            if (file.parentFile?.name == "config" &&
                file.name in listOf("leaf-global.yml", "paper-global.yml",
                    "paper-world-defaults.yml")) {
                File(serverDir, ".patatasmc-optimizations-v2").delete()
            }
        }
        return repaired
    }

    const val GEYSER_SEED =
        "bedrock:\n" +
            "  address: 0.0.0.0\n" +
            "  port: 19132\n" +
            "remote:\n" +
            "  address: auto\n" +
            "  port: 25565\n" +
            "  auth-type: floodgate\n"
}
