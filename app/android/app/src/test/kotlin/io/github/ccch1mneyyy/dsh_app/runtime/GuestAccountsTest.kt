package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * The image has no account for the App UID; package postinst scripts that add or look up
 * users and groups then exit non-zero and leave the package half configured (`iF`), which
 * makes every later apt run fail. See appendGuestAccounts.
 */
class GuestAccountsTest {
    private fun staging(base: File, passwd: String, group: String): File {
        val staging = File(base, "staging")
        File(staging, "etc").mkdirs()
        File(staging, "etc/passwd").writeText(passwd)
        File(staging, "etc/group").writeText(group)
        return staging
    }

    private val shippedPasswd = "root:x:0:0:root:/root:/bin/bash\nnobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin\n"
    private val shippedGroup = "root:x:0:\nusers:x:100:\n"

    @Test
    fun addsAppUserAndPrivateGroup() {
        val base = createTempDir()
        val staging = staging(base, shippedPasswd, shippedGroup)
        assertEquals(GuestAccountsResult(true), appendGuestAccounts(staging, 10461, 10461))
        val passwd = File(staging, "etc/passwd").readText()
        assertTrue(passwd.contains("dsh:x:10461:10461:DSH user:/root:/bin/bash"))
        val group = File(staging, "etc/group").readText()
        assertTrue(group.contains("dsh:x:10461:dsh"))
        // Shipped lines survive untouched.
        assertTrue(group.startsWith(shippedGroup))
        assertEquals(shippedPasswd, passwd.substringBefore("dsh:"))
    }

    @Test
    fun addsSshGroupWithAppUserAsMemberSoChgrpIsPermitted() {
        val base = createTempDir()
        val staging = staging(base, shippedPasswd, shippedGroup)
        appendGuestAccounts(staging, 10461, 10461)
        assertTrue(File(staging, "etc/group").readText().contains("_ssh:x:120:dsh"))
    }

    @Test
    fun joinsAnExistingSshGroupInsteadOfAddingASecondOne() {
        val base = createTempDir()
        val staging = staging(base, shippedPasswd, "$shippedGroup" + "_ssh:x:120:other\n")
        assertEquals(GuestAccountsResult(true), appendGuestAccounts(staging, 10461, 10461))
        val group = File(staging, "etc/group").readText()
        assertEquals(1, Regex("^_ssh:", RegexOption.MULTILINE).findAll(group).count())
        assertTrue(group.contains("_ssh:x:120:other,dsh"))
    }

    @Test
    fun neverDuplicatesAnExistingAppUser() {
        val base = createTempDir()
        val staging = staging(base, "$shippedPasswd" + "dsh:x:10461:10461:DSH user:/root:/bin/bash\n", shippedGroup)
        val before = File(staging, "etc/passwd").readText()
        val groupBefore = File(staging, "etc/group").readText()
        assertEquals(GuestAccountsResult(false), appendGuestAccounts(staging, 10461, 10461))
        assertEquals(before, File(staging, "etc/passwd").readText())
        assertEquals(groupBefore, File(staging, "etc/group").readText())
    }

    @Test
    fun skipsAnUnexpectedDatabaseInsteadOfWritingHalfOfIt() {
        val base = createTempDir()
        val staging = staging(base, shippedPasswd, "broken-line-without-colons\n")
        val result = appendGuestAccounts(staging, 10461, 10461)
        assertNotNull(result.skipped)
        assertEquals(shippedPasswd, File(staging, "etc/passwd").readText())
        assertEquals("broken-line-without-colons\n", File(staging, "etc/group").readText())
    }

    @Test
    fun skipsAMissingAccountDatabase() {
        val base = createTempDir()
        val staging = File(base, "staging")
        File(staging, "etc").mkdirs()
        assertNotNull(appendGuestAccounts(staging, 10461, 10461).skipped)
        assertFalse(File(staging, "etc/passwd").exists())
    }

    @Test
    fun rejectsANonAppIdentity() {
        val base = createTempDir()
        val staging = staging(base, shippedPasswd, shippedGroup)
        assertEquals("unsupported app identity", appendGuestAccounts(staging, 1000, 1000).skipped)
        assertEquals(shippedPasswd, File(staging, "etc/passwd").readText())
    }

    private fun createTempDir(): File = File.createTempFile("guest-accounts", "").let {
        it.delete(); it.mkdirs(); it
    }
}
