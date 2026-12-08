package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

internal data class GuestAccountsResult(val changed: Boolean, val skipped: String? = null)

/**
 * Runs on freshly extracted staging, before activation; never edits a live rootfs.
 *
 * The image's account database has no entry for the App UID, which breaks more than `id`:
 * package postinst scripts that create or look up users and groups exit non-zero
 * (`fatal: Only root may add a user or group to the system`), leaving the package in the
 * half-configured `iF` state and making every later apt run fail. Add the minimum the guest
 * needs, in a form that survives every runtime upgrade:
 *
 * - a name for the App UID and its private group, so `id`, `chgrp` and `getent` resolve;
 * - the `_ssh` group openssh-client's postinst expects, with the App user as a member —
 *   `chgrp _ssh /usr/bin/ssh-agent` is then permitted for the file's non-root owner.
 *
 * Everything is append-only or one in-place line rewrite, and any surprise in the databases
 * returns a skip reason instead of writing: activation must never see a half-edited file.
 */
internal fun appendGuestAccounts(staging: File, uid: Int, gid: Int): GuestAccountsResult {
    fun skip(reason: String) = GuestAccountsResult(false, reason)
    if (uid < 10000 || gid < 0) return skip("unsupported app identity")
    val password = File(staging, "etc/passwd")
    val group = File(staging, "etc/group")
    val user = "dsh"

    fun attributes(file: File) = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    fun readLines(file: File): List<String> {
        if (!attributes(file).isRegularFile) throw IOException("not a regular file")
        return file.readBytes().toString(Charsets.UTF_8).lineSequence()
            .filter { it.isNotEmpty() }.toList()
    }
    fun longField(line: String, index: Int): Long? = line.split(':').getOrNull(index)
        ?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()

    try {
        if (!attributes(File(staging, "etc")).isDirectory) return skip("unsupported etc directory")
        val accounts = readLines(password)
        if (accounts.any { longField(it, 2) == uid.toLong() }) return GuestAccountsResult(false)
        for (line in accounts) {
            val fields = line.split(':')
            if (fields.size < 7 || fields[0].isEmpty() || fields[0].any { it.isWhitespace() }) {
                return skip("unsupported passwd database")
            }
        }
        val groups = readLines(group)
        val takenGids = mutableSetOf<Long>()
        for (line in groups) {
            val fields = line.split(':')
            if (fields.size < 4 || fields[0].isEmpty() || fields[0].any { it.isWhitespace() }) {
                return skip("unsupported group database")
            }
            longField(line, 2)?.let { takenGids.add(it) } ?: return skip("unsupported group database")
        }
        val names = groups.map { it.substringBefore(':') }.toSet()

        // _ssh keeps openssh-client's postinst working; reuse it when the image already has one.
        val sshLine = groups.indexOfFirst { it.startsWith("_ssh:") }
        val freeGid = ((if (takenGids.contains(120L)) 121 else 120)..999).firstOrNull { it.toLong() !in takenGids }

        val groupAdditions = StringBuilder()
        val rewrittenGroups = groups.toMutableList()
        if (sshLine >= 0) {
            val fields = rewrittenGroups[sshLine].split(':')
            val members = fields.getOrNull(3).orEmpty()
            if (members.split(',').none { it.trim() == user }) {
                rewrittenGroups[sshLine] = listOf(fields[0], fields[1], fields[2],
                    listOf(members, user).filter { it.isNotEmpty() }.joinToString(",")).joinToString(":")
            }
        } else {
            if (freeGid == null) return skip("no free system group id")
            groupAdditions.append("_ssh:x:$freeGid:$user\n")
        }
        if (user !in names && gid.toLong() !in takenGids) groupAdditions.append("$user:x:$gid:$user\n")

        val passwordSuffix = "$user:x:$uid:$gid:DSH user:/root:/bin/bash\n"
        if (rewrittenGroups != groups) {
            // One in-place rewrite of etc/group; write-then-rename keeps the old file intact
            // until the replacement is complete.
            val text = rewrittenGroups.joinToString("\n", postfix = "\n")
            val temporary = File(group.parentFile, ".group.tmp")
            temporary.writeText(text, Charsets.UTF_8)
            if (!temporary.renameTo(group)) {
                temporary.delete()
                return skip("group database could not be replaced")
            }
        }
        FileOutputStream(group, true).use { it.write(groupAdditions.toString().toByteArray(Charsets.UTF_8)) }
        FileOutputStream(password, true).use { it.write(passwordSuffix.toByteArray(Charsets.UTF_8)) }
        return GuestAccountsResult(true)
    } catch (_: IOException) {
        return skip("account database could not be read")
    } catch (_: SecurityException) {
        return skip("account database access denied")
    } catch (_: UnsupportedOperationException) {
        return skip("account database filesystem unsupported")
    }
}
