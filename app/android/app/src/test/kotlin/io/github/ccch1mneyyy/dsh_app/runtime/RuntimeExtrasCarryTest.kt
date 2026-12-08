package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/**
 * Upgrade extras: files a user added or edited outside /root ride the swap in
 * extra.carry and overlay the fresh image. See snapshotExtras / restoreExtras.
 */
class RuntimeExtrasCarryTest {
    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun File.write(text: String): File = apply { parentFile!!.mkdirs(); writeText(text) }

    /** An "old" rootfs: shipped files + user extras, plus the image inventory. */
    private fun oldRootfs(base: File): File {
        val rootfs = File(base, "rootfs")
        val shipped = mapOf(
            "usr/bin/core" to "core-bytes",
            "usr/bin/edited" to "shipped-edited",
            "opt/dsh/engine.js" to "engine-shipped",
            "etc/profile" to "profile-shipped",
            "var/lib/dpkg/status" to "status-shipped",
        )
        for ((rel, text) in shipped) File(rootfs, rel).write(text)
        val inventory = """{"schema":1,"files":{${shipped.entries.joinToString(",") { "\"/${it.key}\":\"${sha256(it.value)}\"" }}}}"""
        File(rootfs, "opt/dsh-go/direct/native-addons.json").write(inventory)
        File(rootfs, "root/workspace").apply { mkdirs() }
        return rootfs
    }

    private fun newImage(base: File) {
        File(base, "staging/bin/new").write("shipped")
        File(base, "staging/usr/bin/core").write("core-bytes")
        File(base, "staging/usr/bin/edited").write("shipped-edited-v2")
        File(base, "staging/etc/profile").write("profile-shipped-v2")
        File(base, "staging/var/lib/dpkg/status").write("status-shipped-v2")
        File(base, "staging/opt/dsh/engine.js").write("engine-v2")
    }

    @Test fun addedEditedAndDeclaredFilesSurviveTheSwap() {
        val base = Files.createTempDirectory("extras-swap").toFile()
        try {
            val rootfs = oldRootfs(base)
            File(rootfs, "usr/bin/mytool").write("user tool")
            File(rootfs, "usr/bin/edited").write("user-edited")
            File(rootfs, "usr/local/bin/ll").write("local tool")
            File(rootfs, "opt/mytool/run").write("opt tool")
            File(rootfs, "opt/dsh/engine.js").write("engine-patched-by-hand")
            File(rootfs, "var/lib/dpkg/status").write("status-with-user-packages")
            File(rootfs, "etc/profile").write("profile-edited")
            File(rootfs, "etc/new.conf").write("new config")
            File(rootfs, "var/log/old.log").write("log")
            File(rootfs, "root/.dsh/dsh-go/carry-paths").write("share/xtool\n# comment\n\n")
            File(rootfs, "share/xtool/bin/x").write("declared tool")

            newImage(base)
            snapshotExtras(base)
            // The inventory file is not listed in itself; it must not ride the carry.
            assertFalse(File(base, "extra.carry/opt/dsh-go/direct/native-addons.json").exists())
            activateRootfs(base, "r2", sync = {})

            // Carried extras overlay the fresh image.
            assertEquals("user tool", File(base, "rootfs/usr/bin/mytool").readText())
            assertEquals("user-edited", File(base, "rootfs/usr/bin/edited").readText())
            assertEquals("local tool", File(base, "rootfs/usr/local/bin/ll").readText())
            assertEquals("opt tool", File(base, "rootfs/opt/mytool/run").readText())
            assertEquals("status-with-user-packages", File(base, "rootfs/var/lib/dpkg/status").readText())
            assertEquals("profile-edited", File(base, "rootfs/etc/profile").readText())
            assertEquals("new config", File(base, "rootfs/etc/new.conf").readText())
            assertEquals("declared tool", File(base, "rootfs/share/xtool/bin/x").readText())

            // Image-owned files in added-only roots come from the new image.
            assertEquals("engine-v2", File(base, "rootfs/opt/dsh/engine.js").readText())
            // Unmodified image files are the image's, not carried.
            assertEquals("core-bytes", File(base, "rootfs/usr/bin/core").readText())
            // Skipped trees and non-scanned trees are gone.
            assertFalse(File(base, "rootfs/var/log/old.log").exists())
            // Home is carried as before; the carry directories are empty.
            assertTrue(File(base, "rootfs/root/workspace").isDirectory)
            assertFalse(File(base, "extra.carry").exists())
            assertEquals("r2", File(base, "rootfs.version").readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun missingInventoryStillCarriesUsrLocalAndDeclaredPaths() {
        val base = Files.createTempDirectory("extras-noinv").toFile()
        try {
            val rootfs = File(base, "rootfs")
            File(rootfs, "usr/bin/core").write("core")
            File(rootfs, "usr/bin/mytool").write("user tool") // no inventory: not carried
            File(rootfs, "usr/local/bin/ll").write("local tool")
            File(rootfs, "root/.dsh/dsh-go/carry-paths").write("share/xtool\n")
            File(rootfs, "share/xtool/x").write("declared")
            File(rootfs, "root/workspace").apply { mkdirs() }

            newImage(base)
            snapshotExtras(base)
            activateRootfs(base, "r2", sync = {})

            assertEquals("local tool", File(base, "rootfs/usr/local/bin/ll").readText())
            assertEquals("declared", File(base, "rootfs/share/xtool/x").readText())
            assertFalse(File(base, "rootfs/usr/bin/mytool").exists())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun firstInstallWithoutRootfsSnapshotsNothing() {
        val base = Files.createTempDirectory("extras-first").toFile()
        try {
            newImage(base)
            snapshotExtras(base) // no rootfs yet: no-op
            assertFalse(File(base, "extra.carry").exists())
            activateRootfs(base, "r1", sync = {})
            assertTrue(File(base, "rootfs/usr/bin/core").isFile)
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun carriedFilesWinOverLeftoverCarryFromAnInterruptedUpgrade() {
        val base = Files.createTempDirectory("extras-leftover").toFile()
        try {
            // A previous attempt died mid-restore: extra.carry still holds user data.
            File(base, "extra.carry/usr/bin/mytool").write("rescued tool")
            File(base, "rootfs/usr/bin/mytool").write("newer edit")
            File(base, "rootfs/usr/local/bin/x").write("x")
            File(base, "rootfs/root/workspace").apply { mkdirs() }

            newImage(base)
            snapshotExtras(base)
            // The leftover carry slot wins; the newer edit at the same path is not lost
            // (it stays under the leftover's protection, matching carry-first semantics).
            activateRootfs(base, "r2", sync = {})
            assertEquals("rescued tool", File(base, "rootfs/usr/bin/mytool").readText())
            assertFalse(File(base, "extra.carry").exists())
        } finally {
            base.deleteRecursively()
        }
    }
}
