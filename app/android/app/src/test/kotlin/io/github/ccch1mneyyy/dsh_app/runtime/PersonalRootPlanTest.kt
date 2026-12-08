package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.*
import org.junit.Test

class PersonalRootPlanTest {
    private fun plan(root: File, extra: Map<String, String> = emptyMap()): DirectLaunch.Plan {
        val path = root.canonicalPath
        return DirectLaunch.Plan(listOf("$path/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "--library-path",
            "$path/usr/lib/aarch64-linux-gnu", "$path/opt/node/bin/node", "--import=$path/opt/dsh-go/direct/preload.mjs",
            "$path/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js", "web", "--host", "127.0.0.1", "--port", "3087", "--no-open"),
            mapOf("DSH_GO_DIRECT_MAIN" to "1", "DSH_GO_DIRECT_ROOTFS" to path,
                "DSH_GO_RUNTIME_ROOT" to path, "DSH_APP_WORKSPACE_RECOVERY" to "0") + extra, File(root, "root"))
    }
    @Test fun serializationKeepsTheHostPlanAndSetsRequiredDirectFlags() {
        val root = File("/tmp/personal-root")
        val text = PersonalRootPlan.render(root, plan(root, mapOf("NARB_DISABLE_NATIVE_CACHE" to "0", "HOST_NOTE" to "quote\" and \\")))
        assertTrue(text.contains("\"rootfs\":\"/tmp/personal-root\""))
        assertTrue(text.contains("\"NARB_DISABLE_NATIVE_CACHE\":\"1\""))
        assertTrue(text.contains("\"UV_USE_IO_URING\":\"0\""))
        assertTrue(text.contains("quote\\\" and \\\\"))
        assertTrue(text.contains("\"DSH_APP_WORKSPACE_RECOVERY\":\"0\""))
    }
    @Test fun secretRejectionNeverExposesNamesOrValues() {
        val root = File("/tmp/personal-root")
        for (key in listOf("DEEPSEEK_API_KEY", "MAGPIE_WEB_KEY", "TOKEN", "COOKIE", "AUTHORIZATION")) {
            val error = assertThrows(IllegalArgumentException::class.java) { PersonalRootPlan.render(root, plan(root, mapOf(key to "private-value"))) }
            assertFalse(error.message!!.contains(key)); assertFalse(error.message!!.contains("private-value"))
        }
    }
    @Test fun rootEnvironmentDropsSecretsButKeepsLaunchSettings() {
        val filtered = PersonalRootPlan.nonSecretEnvironment(mapOf(
            "DEEPSEEK_API_KEY" to "private", "TOKEN" to "private", "PATH" to "/usr/bin", "DSH_GO_RUNTIME_ROOT" to "/runtime",
        ))
        assertEquals(mapOf("PATH" to "/usr/bin", "DSH_GO_RUNTIME_ROOT" to "/runtime"), filtered)
    }
    @Test fun exportIsPrivateAtomicAndDoesNotReplaceOnValidationFailure() {
        val base = Files.createTempDirectory("personal-plan-").toFile()
        try {
            val root = File(base, "rootfs").apply { mkdirs() }
            val file = PersonalRootPlan.write(base, root, plan(root))
            val before = file.readText()
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file.toPath()))
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(file.parentFile.toPath()))
            assertThrows(IllegalArgumentException::class.java) { PersonalRootPlan.write(base, root, plan(root, mapOf("API_KEY" to "private"))) }
            assertEquals(before, file.readText())
            assertEquals(listOf("host-plan.json"), file.parentFile.list()!!.toList())
        } finally { base.deleteRecursively() }
    }
    @Test fun symlinkOutputDirectoryIsRejectedWithoutWritingItsTarget() {
        val base = Files.createTempDirectory("personal-plan-link-").toFile()
        try {
            val target = File(base, "target").apply { mkdirs() }
            Files.createSymbolicLink(File(base, "root-session").toPath(), target.toPath())
            assertThrows(IllegalStateException::class.java) { PersonalRootPlan.write(base, base, plan(base)) }
            assertTrue(target.list()!!.isEmpty())
        } finally { base.deleteRecursively() }
    }
    @Test fun chrootScriptUsesGuestShellAndRestoresNullStdin() {
        val root = File("/tmp/personal-root")
        val script = PersonalRootPlan.renderScript(root, plan(root).copy(chroot = true))
        assertTrue(script.startsWith("#!/bin/sh\n"))
        assertTrue(script.contains("exec </dev/null\nexec /usr/bin/env -i "))
        assertFalse(script.contains("/system/bin"))
        val direct = PersonalRootPlan.renderScript(root, plan(root))
        assertTrue(direct.startsWith("#!/system/bin/sh\n"))
        assertFalse(direct.contains("exec </dev/null"))
    }
}
