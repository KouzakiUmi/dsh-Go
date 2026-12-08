package io.github.ccch1mneyyy.dsh_app.runtime

import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.R
import android.content.Context
import android.os.Process
import android.content.res.AssetManager
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Unpacks the bundled rootfs into app-private storage.
 *
 * Layout under filesDir/runtime:
 *   rootfs/            the active Linux root (proot -r)
 *   rootfs.version     runtimeVersion of the active rootfs
 *   staging/           in-progress extraction, swapped in atomically when done
 *   home.carry/        the user's /root while an upgrade swaps rootfs (see [activateRootfs])
 *   keep.trash/        fresh copies a restore of kept files replaced (see [restoreKept])
 * and next to it, for a reset (see [retireRuntime]):
 *   runtime.reset/     the runtime being deleted
 *   runtime-keep/      what the reset keeps, mirrored under rootfs paths, until the next install
 *
 * First install creates the system; upgrades replace only app-owned engine paths.
 * The user's Linux system, package databases and home are never rebuilt implicitly.
 * Upgrading keeps the user's /root (DSH_HOME, workspaces) from the previous rootfs.
 * Files the user added outside /root (deployed tools, edited configs, apt
 * packages incl. their dpkg db) are carried too: [snapshotExtras] diffs the
 * previous rootfs against the image inventory (`opt/dsh-go/direct/native-addons.json`)
 * and mirrors the extras into extra.carry before the swap; [restoreExtras]
 * overlays them onto the fresh rootfs so nothing user-added is lost.
 */
class RuntimeInstaller(
    private val context: Context,
    private val manifest: RuntimeManifest,
    private val onLog: (String) -> Unit,
    private val sync: () -> Unit = ::syncFilesystems,
) {
    val baseDir = File(context.filesDir, "runtime")
    val rootfs = File(baseDir, "rootfs")
    private val versionFile = File(baseDir, "rootfs.version")
    private val staging = File(baseDir, "staging")
    private val retiredDir = File(context.filesDir, "runtime.reset")
    private val keepDir = File(context.filesDir, "runtime-keep")

    private val engineUpgrade = EngineUpgrade(baseDir, sync)

    /** Migrated runtimes may intentionally differ from the APK bundle; require an exact metadata match. */
    private fun inheritedVersion(): String? {
        if (engineUpgrade.isPending() || !rootfs.isDirectory) return null
        val marker = File(baseDir, "inherited-runtime.version")
        val metadata = File(rootfs, "etc/dsh-app/runtime.json")
        if (!marker.isFile || !metadata.isFile) return null
        val version = marker.readText().trim().ifEmpty { return null }
        return runCatching { JSONObject(metadata.readText()).getString("runtimeVersion") }.getOrNull()?.takeIf { it == version }
    }

    fun installedVersion(): String? = inheritedVersion()
        ?: if (!engineUpgrade.isPending() && rootfs.isDirectory && versionFile.isFile) versionFile.readText().trim().ifEmpty { null } else null

    fun isCurrent(): Boolean = inheritedVersion() != null || installedVersion() == manifest.runtimeVersion

    /** A current runtime skips install(), but an interrupted final cleanup can still need this. */
    fun cleanupCommittedUpgrade() = engineUpgrade.cleanupCommitted()

    /**
     * Extracts the bundled rootfs; [onProgress] gets (compressedBytesRead, totalCompressedBytes).
     * Fails with [KeepFailed] when what a reset kept cannot go back; [dropKept] then gives up
     * whatever cannot and installs anyway.
     */
    fun install(dropKept: Boolean = false, onProgress: (Long, Long) -> Unit) {
        // A reset killed halfway finishes first, so what it keeps is in runtime-keep for the restore.
        settleReset(baseDir, retiredDir, keepDir, dropKept, sync)
        baseDir.mkdirs()
        // The transaction owns its payload outside staging. Finish it before any
        // cleanup, including when a different APK resumes this install.
        val recoveredVersion = engineUpgrade.recover()
        staging.deleteRecursivelySafely()
        // Recovery already installed this payload. A same-version repair without a journal still extracts.
        if (recoveredVersion == manifest.runtimeVersion) return
        if (resumeRootfsInstall(baseDir, manifest.runtimeVersion, manifest.abi, manifest.raw,
                keepDir, dropKept, sync)) return
        val archives = manifest.archivesForInstall(Files.exists(rootfs.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        checkFreeSpace(archives)
        staging.mkdirs()

        val assetLengths = archives.map { assetLength("${RuntimeManifest.ASSET_DIR}/${it.asset}") }
        val totals = archives.mapIndexed { i, archive -> assetLengths[i].takeIf { it > 0 } ?: archive.bytes }
        val total = totals.sum()
        onLog("[dsh-app] install assets: ${archives.joinToString { it.asset }} ($total compressed bytes)")
        var completed = 0L
        var lastReported = 0L
        for ((index, archive) in archives.withIndex()) {
            val assetPath = "${RuntimeManifest.ASSET_DIR}/${archive.asset}"
            val progress: (Long) -> Unit = { read ->
                val aggregate = completed + read
                if (aggregate - lastReported >= 512 * 1024 || aggregate == total) {
                    lastReported = aggregate
                    onProgress(aggregate, total)
                }
            }
            val expected = archive.sha256
            if (expected != null) {
                timed("verify") {
                    // Parallel readers revisit compressed bytes; hash each selected asset once, in order.
                    val digest = MessageDigest.getInstance("SHA-256")
                    DigestInputStream(context.assets.open(assetPath, AssetManager.ACCESS_STREAMING), digest).use { input ->
                        val buffer = ByteArray(1 shl 16)
                        while (input.read(buffer) >= 0) {}
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!expected.equals(actual, ignoreCase = true)) {
                        staging.deleteRecursivelySafely()
                        throw IllegalStateException(AppStrings.get(context, R.string.service_package_checksum_failed))
                    }
                }
            }
            timed("extract") {
                val extractor = TarExtractor(staging, cleanTarget = index == 0, onProgress = progress)
                if (archive.asset.endsWith(".xz") && assetLengths[index] > 0) {
                    val decoded = ParallelXZInputStream.open(
                        { AssetSeekableInputStream(context.assets.openFd(assetPath)) }, progress,
                    )
                    extractor.extractDecoded(decoded)
                } else {
                    context.assets.open(assetPath, AssetManager.ACCESS_STREAMING).use { raw ->
                        extractor.extract(raw, archive.asset)
                    }
                }
            }
            completed += totals[index]
        }
        onProgress(total, total)

        val groupNames = appendAndroidGroupNames(staging,
            runCatching { File("/proc/self/task/${android.os.Process.myTid()}/status").readText() }.getOrNull())
        onLog("[dsh-app] install group names: " +
            (groupNames.skipped?.let { "skipped ($it)" } ?: "added ${groupNames.added}"))
        // A name for the App UID and the groups package postinst scripts expect, so
        // `chgrp`/`getent` work without root in the session. Re-applied on every install.
        val accounts = appendGuestAccounts(staging, Process.myUid(), Process.myUid())
        onLog("[dsh-app] install guest accounts: " +
            (accounts.skipped?.let { "skipped ($it)" } ?: if (accounts.changed) "added" else "unchanged"))

        timed("extras") { snapshotExtras(baseDir) }
        timed("activate") {
            activateRuntimeUpdate(baseDir, manifest.runtimeVersion, manifest.abi, manifest.raw,
                keepDir, dropKept, sync = { timed("sync") { sync() } }, onLog = onLog)
        }
    }

    private inline fun <T> timed(phase: String, block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            onLog("[dsh-app] install $phase: ${(System.nanoTime() - started) / 1_000_000} ms")
        }
    }

    private fun checkFreeSpace(archives: List<RuntimeArchive>) {
        val need = requiredRuntimeInstallSpace(archives)
        val free = context.filesDir.usableSpace
        if (free < need) {
            val mb = { b: Long -> b / (1024 * 1024) }
            throw IllegalStateException(AppStrings.get(context, R.string.service_storage_insufficient, mb(need), mb(free)))
        }
    }

    /** Deletes the runtime; [keep] (paths under the rootfs) waits in runtime-keep for the next install. */
    fun reset(keep: List<String>) {
        // tawcroot's store goes with the runtime: kept files it linked must become real files first.
        if (keep.isNotEmpty() && TawcrootLinks.pending(rootfs)) {
            val result = TawcrootLinks(rootfs, ::syncFilesystems, within = keep).run()
            if (result is TawcrootLinks.Result.NotEnoughSpace) {
                throw IllegalStateException("keep: needs ${result.need shr 20} MB free to keep files from the tawcroot launch, ${result.free shr 20} MB free")
            }
            // The store goes with the runtime: a kept name we could not convert would be lost.
            check(!(result as TawcrootLinks.Result.Done).unseen) { "keep: some files from the tawcroot launch could not be read; nothing was reset" }
        }
        retireRuntime(baseDir, retiredDir, keepDir, keep, sync)
    }

    private fun assetLength(path: String): Long = try {
        context.assets.openFd(path).use { it.length }
    } catch (_: Exception) {
        -1L // compressed asset; fall back to the manifest
    }
}

internal fun requiredRuntimeInstallSpace(archives: List<RuntimeArchive>): Long {
    val bytes = archives.sumOf { it.uncompressedBytes }
    return (bytes.takeIf { it > 0 } ?: 600L * 1024 * 1024) * 115 / 100
}

/**
 * Called after reset and engine-transaction recovery, before reserving another archive's space.
 * Only complete extracted trees are published as rootfs. If first activation stopped before
 * creating its marker, finish that tree without extracting a second copy. Existing markers
 * still take the normal route, including same-version repairs after a launch error.
 */
internal fun resumeRootfsInstall(
    base: File, version: String, abi: String, raw: JSONObject,
    keep: File? = null, dropKept: Boolean = false, sync: () -> Unit,
): Boolean {
    val rootfs = File(base, "rootfs")
    if (File(base, "rootfs.version").present() || !rootfs.isDirectory) return false
    try {
        // Reuse the installed-system checks, including the old/carry rejection. Here the
        // payload was already published, so its identity must match this APK exactly.
        checkEngineCompatibility(base, raw, version, abi, payloadTree = rootfs)
    } catch (_: RuntimeUpgradeBlocked) {
        return false
    }
    finishRootfsInstall(base, version, keep, dropKept, sync)
    return true
}

/** The production activation route, also exercised without an Android Context in JVM tests. */
internal fun activateRuntimeUpdate(
    base: File,
    version: String,
    abi: String,
    raw: JSONObject,
    keep: File? = null,
    dropKept: Boolean = false,
    sync: () -> Unit,
    onLog: (String) -> Unit = {},
) {
    val rootfs = File(base, "rootfs")
    if (Files.exists(rootfs.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        val spec = checkEngineCompatibility(base, raw, version, abi)
        // Finish an interrupted first install before the engine journal can mark it ready.
        if (keep != null && !File(base, "rootfs.version").present()) restoreKept(keep, rootfs, dropKept)
        onLog("[dsh-app] upgrading engine; preserving installed Linux system and user tools")
        EngineUpgrade(base, sync).activate(version, spec)
        File(base, "staging").deleteRecursivelySafely()
    } else {
        if (File(base, "home.carry").exists() || File(base, "rootfs.old").exists()) {
            throw RuntimeUpgradeBlocked("legacy_interrupted")
        }
        // Only first install (or an explicit user-confirmed reset) may activate
        // an entire rootfs. Never use this as an incompatible-upgrade fallback.
        if (raw.optInt("schema", 1) == 2) {
            checkLayeredFirstInstall(File(base, "staging"), raw, version, abi)
        }
        activateRootfs(base, version, keep, dropKept, sync = sync)
    }
}

/** Recursive delete that removes symlinks without following them and copes with read-only dirs. */
internal fun File.deleteRecursivelySafely() {
    if (isSymlink()) {
        delete()
        return
    }
    if (isDirectory) {
        if (!canWrite()) runCatching { android.system.Os.chmod(path, 0x1C0) } // 0700
        if (!canWrite()) setWritable(true) // no android.system off the device (JVM tests)
        listFiles()?.forEach { it.deleteRecursivelySafely() }
    }
    delete()
}

private fun File.isSymlink(): Boolean = try {
    android.system.OsConstants.S_ISLNK(android.system.Os.lstat(path).st_mode)
} catch (_: Exception) {
    // No android.system off the device (JVM tests).
    runCatching { Files.isSymbolicLink(toPath()) }.getOrDefault(false)
}

/** Exists, counting a symlink whose target is gone. */
private fun File.present(): Boolean = exists() || isSymlink()

/**
 * Swaps `staging` in as `rootfs` and moves the user's /root over. The home waits in `home.carry`,
 * never in `staging` (which every install wipes first), so an upgrade killed at any step loses
 * nothing: the next install picks up from what is on disk.
 */
internal fun activateRootfs(
    base: File,
    version: String,
    keep: File? = null,
    dropKept: Boolean = false,
    sync: () -> Unit,
    syncDirectory: (File) -> Unit = ::syncDirectory,
) {
    val rootfs = File(base, "rootfs")
    val staging = File(base, "staging")
    val retired = File(base, "rootfs.old")
    val carry = File(base, "home.carry")
    val home = File(rootfs, "root")
    val versionFile = File(base, "rootfs.version")
    // A retry may install the same version. Retire its ready marker before replacing any tree.
    if (Files.deleteIfExists(versionFile.toPath())) syncDirectory(base)
    // /opt is replaced below. Remember old direct use with the carried home so
    // saved physical cwd paths remain readable after upgrading in PRoot mode.
    DirectLaunch.preservePhysicalAlias(rootfs, if (carry.exists()) carry else home, retired)
    if (!carry.exists() && home.isDirectory && !home.renameTo(carry)) {
        throw IllegalStateException("could not keep the user's home")
    }
    retired.deleteRecursivelySafely()
    if (rootfs.exists() && !rootfs.renameTo(retired)) rootfs.deleteRecursivelySafely()
    if (!staging.renameTo(rootfs)) throw IllegalStateException("could not activate rootfs")
    if (carry.exists()) {
        home.deleteRecursivelySafely()
        if (!carry.renameTo(home)) throw IllegalStateException("could not restore the user's home")
    }
    finishRootfsInstall(base, version, keep, dropKept, sync, syncDirectory)
    retired.deleteRecursivelySafely()
}

private fun finishRootfsInstall(
    base: File, version: String, keep: File?, dropKept: Boolean, sync: () -> Unit,
    syncDirectory: (File) -> Unit = ::syncDirectory,
) {
    val rootfs = File(base, "rootfs")
    listOf("root", "root/workspace", "tmp", "dev", "proc", "sys").forEach { File(rootfs, it).mkdirs() }
    File(rootfs, "tmp").setWritable(true, false)
    // User files that were outside /root when the upgrade began (tools, configs,
    // apt state): they won the swap and overlay whatever the image ships there.
    // Whatever could not be restored stays in extra.carry and the image's own file is kept
    // (see restoreExtras); this function has no logger, so the next install retries silently.
    restoreExtras(File(base, "extra.carry"), rootfs)
    // Before the version: until everything kept is back, the runtime reads as not installed.
    if (keep != null) restoreKept(keep, rootfs, dropKept)
    // Sync restored data before publishing a complete ready marker. An interrupted
    // temporary write leaves the formal marker absent, so first-install resume can retry.
    sync()
    publishRuntimeVersion(base, version, syncDirectory)
}

internal fun syncDirectory(directory: File) {
    FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
}

/** What 「重置运行环境」 can keep of the user's /root (paths under the rootfs). */
enum class ResetKeep(val wire: String, val paths: List<String>) {
    /** `$DSH_HOME/dsh-go` (ui.json) and both user skill roots: small, written by the user, harmless. */
    UI_AND_SKILLS("uiAndSkills", listOf("root/.dsh/dsh-go", "root/.dsh/skills", "root/.agents/skills")),

    /** Installed plugins with their settings, the global settings layer and the home `.env`. */
    PLUGINS_AND_SETTINGS("pluginsAndSettings", listOf("root/.dsh/profiles", "root/.dsh/cordis.patch.yml", "root/.dsh/.env"));

    companion object {
        /** Every path a reset can keep; none lies inside another. */
        val ALL: List<String> = entries.flatMap { it.paths }

        fun fromWire(names: Collection<String>): Set<ResetKeep> = entries.filterTo(LinkedHashSet()) { it.wire in names }
    }
}

/** Native skill edits follow the kept projection until restore moves it back into rootfs. */
internal fun phoneSkillRoot(base: File, sync: () -> Unit = ::syncFilesystems): File {
    val keep = File(base.parentFile, "runtime-keep")
    settleReset(base, File(base.parentFile, "runtime.reset"), keep, sync = sync)
    val rootfs = File(base, "rootfs")
    // A ready system or an engine transaction still owns its existing home. Legacy swaps
    // and linked roots keep their original mapping; this does not recover those protocols.
    if (File(base, "rootfs.version").present() || File(base, "engine.upgrade").present() ||
        File(base, "home.carry").present() || File(base, "rootfs.old").present() || rootfs.isSymlink()) return rootfs
    return if (File(keep, "root/.dsh/skills").present()) keep else rootfs
}

/** The reset's choice of paths, written into the runtime before it is retired. */
private const val KEEP_LIST = "reset.keep"

/**
 * What a reset kept could not be moved; nothing is lost, and the install can be retried or told
 * to drop what cannot move. The message starts with `keep:` (the app's failure page looks for it).
 */
class KeepFailed(rel: String) : IllegalStateException("keep: could not move $rel")

/**
 * Deletes [base] but keeps [paths] of its rootfs in [keep]. The runtime is first renamed to [retired]
 * in one step, so from then on it reads as not installed, and the list of paths goes with it: a reset
 * killed at any point is finished by the next one or by the next install ([settleReset]). Nothing is
 * deleted before what is kept has moved.
 */
internal fun retireRuntime(base: File, retired: File, keep: File, paths: List<String>, sync: () -> Unit = ::syncFilesystems) {
    settleReset(base, retired, keep, sync = sync)
    // A second reset can change an earlier keep before the next installation.
    // Publish that choice before deleting either kept files or private skills.
    if (!base.exists()) check(base.mkdirs()) { "could not prepare the runtime reset" }
    val list = File(base, KEEP_LIST)
    list.writeText(paths.joinToString("\n"))
    if (!base.renameTo(retired)) {
        list.delete()
        throw IllegalStateException("could not retire the runtime")
    }
    settleReset(base, retired, keep, sync = sync)
}

/**
 * Finishes a retired runtime: moves its listed paths into [keep], then deletes it. A path that
 * [keep] already holds is an earlier reset's, not restored yet (the runtime never got installed),
 * so that copy is the user's and the retired one is a fresh one. If a move fails, the retired
 * runtime stays as it is and the next attempt picks up from there; with [dropFailed] it is deleted
 * with whatever could not move.
 */
internal fun settleReset(base: File, retired: File, keep: File, dropFailed: Boolean = false, sync: () -> Unit = ::syncFilesystems) {
    if (!retired.present()) return
    val list = File(retired, KEEP_LIST)
    val listed = readKeepList(list)
    // activateRootfs keeps the authoritative home here until its move back succeeds.
    // A reset during that interrupted upgrade must not keep the fresh rootfs skeleton.
    val carry = File(retired, "home.carry")
    val home = if (carry.exists()) carry else File(retired, "rootfs/root")
    for (rel in listed.orEmpty()) {
        val from = File(home, rel.removePrefix("root/"))
        val to = File(keep, rel)
        if (!from.present() || to.present()) continue
        // PRoot names still address the original rootfs even after retirement or
        // home.carry. Materialize this item before deleting its shared .l2s store.
        try {
            L2sMigration(File(base, "rootfs"), sync, within = from, relocatedStore = File(home, ".l2s")).run()
        } catch (_: Exception) {
            if (!dropFailed) throw KeepFailed(rel)
            // Still move this item: a failed conversion must not discard its ordinary files.
        }
        to.parentFile?.mkdirs()
        if (!from.renameTo(to) && !dropFailed) throw KeepFailed(rel)
    }
    // An unreadable list keeps whatever is already kept.
    if (listed != null) {
        pruneKept(keep, listed)
        prunePhoneSkills(base, listed)
    }
    // The list goes first: a delete cut short leaves nothing that a later settle would keep.
    list.delete()
    retired.deleteRecursivelySafely()
}

/** The private authority lives beside runtime; consume the same reset journal before deleting it. */
private fun prunePhoneSkills(base: File, paths: List<String>) {
    if (ResetKeep.UI_AND_SKILLS.paths.all { it in paths }) return
    val records = File(base.parentFile, "phone-skills")
    records.deleteRecursivelySafely()
    check(!records.present()) { "Could not remove private phone skills." }
}

/** The kept paths, or null when the list is missing; anything that could leave the rootfs is dropped. */
private fun readKeepList(file: File): List<String>? {
    if (!file.isFile) return null
    return file.readLines().map { it.trim() }.filter { it in ResetKeep.ALL }
}

/** Drops what [keep] holds outside [paths]: the latest reset's choice wins. */
private fun pruneKept(keep: File, paths: List<String>) {
    if (!keep.present()) return
    for (rel in ResetKeep.ALL) if (rel !in paths) File(keep, rel).deleteRecursivelySafely()
    keep.deleteEmptyDirs()
}

/**
 * Moves what a reset kept back into the new [rootfs], over the fresh copies (which wait in
 * `keep.trash` until all is back). A failed move puts that path's fresh copy back and throws
 * [KeepFailed]; what is not back yet stays in [keep] for the next install. With [dropFailed] the
 * paths that cannot move are given up instead and [keep] is cleared.
 */
internal fun restoreKept(keep: File, rootfs: File, dropFailed: Boolean = false) {
    val dropped = File(keep.parentFile, "${keep.name}.dropped")
    dropped.deleteRecursivelySafely()
    if (!keep.present()) return
    val trash = File(rootfs.parentFile, "keep.trash")
    trash.deleteRecursivelySafely()
    for (rel in ResetKeep.ALL) {
        val kept = File(keep, rel)
        if (!kept.present()) continue
        val target = File(rootfs, rel)
        val aside = File(trash, rel)
        if (target.present()) {
            aside.parentFile?.mkdirs()
            if (!target.renameTo(aside)) {
                if (dropFailed) continue
                throw KeepFailed(rel)
            }
        }
        target.parentFile?.mkdirs()
        if (!kept.renameTo(target)) {
            if (aside.present()) aside.renameTo(target)
            if (dropFailed) continue
            throw KeepFailed(rel)
        }
    }
    trash.deleteRecursivelySafely()
    if (!dropFailed) {
        keep.deleteEmptyDirs()
        return
    }
    // Out of the restore's way in one step, then deleted; a delete cut short is retried next time.
    if (keep.renameTo(dropped)) dropped.deleteRecursivelySafely() else keep.deleteRecursivelySafely()
}

/** Removes the empty directories of this tree, itself included; files (and symlinks) stay. */
private fun File.deleteEmptyDirs() {
    if (isSymlink() || !isDirectory) return
    listFiles()?.forEach { it.deleteEmptyDirs() }
    if (list()?.isEmpty() == true) delete()
}

// ---------------------------------------------------------------------------
// Upgrade extras: keep what the user added outside /root across a rootfs swap.
//
// The image inventory (`opt/dsh-go/direct/native-addons.json`, generated for the
// direct engine) lists every file the runtime ships with its sha256. Anything
// under the scan roots that is absent from the list or hashes differently is
// user-added (tools copied in, configs edited, apt packages + their db) and is
// moved into extra.carry/<rel> before the swap, then overlaid back by
// [restoreExtras]. Missing inventory still carries usr/local plus user carry-paths.
// All moves are renames inside filesDir/runtime: atomic, same volume, labels kept.

private const val EXTRAS_CARRY_DIR = "extra.carry"

/** `opt/dsh-go/direct/native-addons.json` relative to the rootfs. */
private const val EXTRAS_INVENTORY = "opt/dsh-go/direct/native-addons.json"

/**
 * Optional extra carry list: one rootfs-relative path per line in
 * `root/.dsh/dsh-go/carry-paths` (comments `#`, blanks skipped). Each listed
 * entry is carried whole, whatever the inventory says — the escape hatch for
 * tools outside the scan roots.
 */
private const val EXTRAS_PATHS_FILE = "root/.dsh/dsh-go/carry-paths"

/** Subtrees diffed file-by-file against the inventory. `usr` + `var` cover apt. */
private val EXTRAS_SCAN_ROOTS = listOf("usr", "var", "etc", "sbin", "lib", "lib64", "bin")

/** Subtrees where only *added* entries carry (name not in inventory; no hashing). */
private val EXTRAS_ADDED_ROOTS = listOf("opt")

/**
 * Trees inside the scan roots not worth diffing (transient or huge caches),
 * plus the inventory itself: it is not listed in itself, so without the skip it
 * would carry the OLD list over the new image and poison the next diff.
 */
private val EXTRAS_SKIP = setOf("var/log", "var/tmp", "var/backups", EXTRAS_INVENTORY)

/** Loads the image inventory; empty map when the file is absent or malformed. */
private fun loadExtrasInventory(rootfs: File): Map<String, String> {
    val text = try {
        File(rootfs, EXTRAS_INVENTORY).readText()
    } catch (_: Exception) {
        return emptyMap()
    }
    val files = HashMap<String, String>(4096)
    // {"schema":1,"files":{"/path":"hex",...}} — flat pairs, no nested quotes.
    val entry = Regex("\"(/[^\"]+)\":\"([0-9a-f]{64})\"")
    for (match in entry.findAll(text)) files[match.groupValues[1].removePrefix("/")] = match.groupValues[2]
    return files
}

private fun File.sha256Hex(): String = runCatching {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        var read: Int
        while (input.read(buffer).also { read = it } >= 0) digest.update(buffer, 0, read)
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}.getOrDefault("")

/**
 * Moves [src] (any entry: file, symlink, whole dir) into [carry] under [rel],
 * returning false when that carry slot is already taken. A dir that cannot move
 * whole is walked leaf by leaf so a partially carried tree still wins slots.
 */
private fun carryEntry(src: File, rel: String, carry: File): Boolean {
    val slot = File(carry, rel)
    if (slot.present()) return false
    if (src.isSymlink() || src.isFile) {
        slot.parentFile?.mkdirs()
        return src.renameTo(slot)
    }
    if (src.isDirectory) {
        slot.parentFile?.mkdirs()
        if (src.renameTo(slot)) return true
        // Directory carries a pre-carried file inside: merge leaf by leaf.
        var moved = false
        src.walkTopDown().forEach { leaf ->
            if (leaf == src) return@forEach
            val sub = "$rel/${leaf.relativeTo(src).invariantSeparatorsPath}"
            if (leaf.isDirectory && !leaf.isSymlink()) {
                File(carry, sub).mkdirs()
            } else if (carryEntry(leaf, sub, carry)) {
                moved = true
            }
        }
        src.deleteEmptyDirs()
        return moved
    }
    return true
}

/**
 * Moves user-added files outside /root into `base/extra.carry` before the swap;
 * no-op on first install. Entries already in carry (a previous attempt kept
 * them) win and are not replaced by whatever the rootfs has at that path now.
 */
internal fun snapshotExtras(base: File) {
    val rootfs = File(base, "rootfs")
    if (!rootfs.isDirectory) return
    val carry = File(base, EXTRAS_CARRY_DIR)
    val inventory = loadExtrasInventory(rootfs)

    fun isExtra(rel: String, entry: File, addedOnly: Boolean): Boolean = when {
        entry.isSymlink() -> rel !in inventory // links carry by name; the image's own links ride along
        entry.isFile -> {
            val shipped = inventory[rel]
            if (shipped == null) true else !addedOnly && entry.sha256Hex() != shipped
        }
        else -> false
    }

    fun scan(dir: File, rel: String, addedOnly: Boolean) {
        if (rel in EXTRAS_SKIP) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            val sub = if (rel.isEmpty()) child.name else "$rel/${child.name}"
            if (sub in EXTRAS_SKIP) continue
            if (isExtra(sub, child, addedOnly)) {
                carryEntry(child, sub, carry)
            } else if (child.isDirectory && !child.isSymlink()) {
                scan(child, sub, addedOnly)
            }
        }
    }

    // Strict diffs where the inventory exists; usr/local always carries (it is
    // the documented place for user tools even without an inventory file).
    if (inventory.isEmpty()) {
        File(rootfs, "usr/local").takeIf { it.isDirectory }?.let { scan(it, "usr/local", addedOnly = true) }
    } else {
        for (root in EXTRAS_SCAN_ROOTS) File(rootfs, root).takeIf { it.isDirectory }?.let { scan(it, root, addedOnly = false) }
        for (root in EXTRAS_ADDED_ROOTS) File(rootfs, root).takeIf { it.isDirectory }?.let { scan(it, root, addedOnly = true) }
    }

    // User-declared carry paths (whole entries; survives as long as /root does).
    try {
        File(rootfs, EXTRAS_PATHS_FILE).readLines().forEach { raw ->
            val rel = raw.trim().removePrefix("/")
            if (rel.isEmpty() || rel.startsWith("#") || rel.startsWith("root/") || ".." in rel.split('/')) return@forEach
            File(rootfs, rel).takeIf { it.present() }?.let { carryEntry(it, rel, carry) }
        }
    } catch (_: Exception) {
        // Missing or unreadable list: the scan roots still carry the common cases.
    }
}

/**
 * Overlays `base/extra.carry` onto the fresh [rootfs] (carried files win over the
 * image's at their path), then removes the empty carry tree. Called from
 * [activateRootfs] before the version marker, so an interrupted restore reruns.
 */
private fun restoreExtras(carry: File, rootfs: File): List<String> {
    if (!carry.isDirectory) return emptyList()
    val kept = mutableListOf<String>()
    carry.walkTopDown().forEach { leaf ->
        if (leaf == carry) return@forEach
        val rel = leaf.relativeTo(carry).invariantSeparatorsPath
        val target = File(rootfs, rel)
        if (leaf.isDirectory && !leaf.isSymlink()) {
            target.mkdirs()
        } else {
            target.parentFile?.mkdirs()
            // Restore by copying over the image's file, so a failed restore leaves the
            // image copy in place instead of deleting it. (Observed on the 1.0.14
            // upgrade: usr/local/bin/dpkg vanished because the old code removed the
            // target first and the rename then failed.)
            val restored = runCatching {
                if (leaf.isSymlink()) {
                    val link = Files.readSymbolicLink(leaf.toPath())
                    target.deleteRecursivelySafely()
                    Files.createSymbolicLink(target.toPath(), link)
                } else {
                    leaf.copyTo(target, overwrite = true)
                }
            }.isSuccess
            if (restored) {
                leaf.deleteRecursivelySafely()
            } else {
                kept += rel
            }
        }
    }
    carry.deleteEmptyDirs()
    return kept
}
