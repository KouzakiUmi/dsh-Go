package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** Private, non-secret snapshot of the host's actual DirectLaunch.Plan; not an owner/daemon protocol. */
internal object PersonalRootPlan {
    private val secret = Regex("SECRET|TOKEN|PASSWORD|COOKIE|CREDENTIAL|AUTHORIZATION|(?:^|_)KEY(?:_|$)", RegexOption.IGNORE_CASE)
    private val envName = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /** Root plans never carry secrets; the guest reads its inherited credential store instead. */
    fun nonSecretEnvironment(environment: Map<String, String>): Map<String, String> =
        environment.filterKeys { !secret.containsMatchIn(it) }

    fun render(rootfs: File, plan: DirectLaunch.Plan): String {
        val root = rootfs.canonicalPath
        require(plan.argv.size in 12..64 && plan.argv.firstOrNull() == "$root/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1") {
            "personal root export requires the arm64 direct web plan"
        }
        require(plan.environment.size <= 96) { "personal root environment too large" }
        fun clean(text: String) = text.none { it == '\u0000' || it == '\n' || it == '\r' }
        require(plan.argv.all(::clean) && clean(plan.cwd.path)) { "invalid personal root plan" }
        for ((key, value) in plan.environment) {
            require(envName.matches(key) && clean(value)) { "invalid personal root environment" }
            // Error never contains key or value; caller may report its message through a platform channel.
            require(!secret.containsMatchIn(key)) { "secret environment cannot be exported to a plan file" }
        }
        val env = plan.environment.toMutableMap()
        // Required for root-started glibc Node regardless of the host's own launch-time defaults.
        env["NARB_DISABLE_NATIVE_CACHE"] = "1"
        env["UV_USE_IO_URING"] = "0"
        val text = "{\"rootfs\":" + json(root) + ",\"argv\":[" + plan.argv.joinToString(",", transform = ::json) +
            "],\"environment\":{" + env.entries.joinToString(",") { json(it.key) + ":" + json(it.value) } +
            "},\"cwd\":" + json(plan.cwd.canonicalPath) + "}\n"
        require(text.toByteArray(Charsets.UTF_8).size <= 256 * 1024) { "personal root plan too large" }
        return text
    }

    /** Serialize the same host Plan for the native launcher; no Node exporter is needed in the App. */
    fun renderScript(rootfs: File, plan: DirectLaunch.Plan): String {
        render(rootfs, plan) // Apply the same path/secret/size validation before producing any bytes.
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        val environment = plan.environment + mapOf("NARB_DISABLE_NATIVE_CACHE" to "1", "UV_USE_IO_URING" to "0")
        val shell = if (plan.chroot) "/bin/sh" else "/system/bin/sh"
        val envProgram = if (plan.chroot) "/usr/bin/env" else "/system/bin/env"
        // Native chroot feeds this script to the dropped shell on stdin. Restore the engine's
        // normal null stdin before the final exec; direct mode still executes the file by path.
        val stdinReset = if (plan.chroot) "exec </dev/null\n" else ""
        val script = "#!$shell\nset -eu\ncd " + quote(plan.cwd.canonicalPath) + "\n" + stdinReset +
            "exec $envProgram -i " + environment.entries.joinToString(" ") { quote(it.key + "=" + it.value) } +
            " " + plan.argv.joinToString(" ", transform = ::quote) + "\n"
        require(script.toByteArray(Charsets.UTF_8).size <= 128 * 1024) { "personal root script too large" }
        return script
    }

    fun writeScript(runtimeDir: File, rootfs: File, plan: DirectLaunch.Plan): File =
        writePrivate(runtimeDir, "engine-plan.sh", renderScript(rootfs, plan))

    /** Caller is the App UID. Render before writing, never publishing partially rejected secret input. */
    fun write(runtimeDir: File, rootfs: File, plan: DirectLaunch.Plan): File =
        writePrivate(runtimeDir, "host-plan.json", render(rootfs, plan))

    private fun writePrivate(runtimeDir: File, name: String, content: String): File {
        val base = runtimeDir.canonicalFile
        check(runtimeDir.absoluteFile.path == base.path && base.isDirectory) { "invalid runtime directory" }
        val directory = File(base, "root-session")
        check(!Files.isSymbolicLink(directory.toPath())) { "root session directory is a link" }
        check(directory.isDirectory || directory.mkdir()) { "cannot prepare root session directory" }
        check(directory.setReadable(false, false) && directory.setWritable(false, false) && directory.setExecutable(false, false) &&
            directory.setReadable(true, true) && directory.setWritable(true, true) && directory.setExecutable(true, true)) {
            "cannot restrict root session directory"
        }
        val output = File(directory, name)
        if (Files.exists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            check(!Files.isSymbolicLink(output.toPath()) && output.isFile) { "invalid root plan output" }
        }
        val temp = File.createTempFile(".host-plan-", ".tmp", directory)
        try {
            check(temp.setReadable(false, false) && temp.setWritable(false, false) &&
                temp.setReadable(true, true) && temp.setWritable(true, true)) { "cannot restrict root plan" }
            FileOutputStream(temp).use { file -> file.write(content.toByteArray(Charsets.UTF_8)); file.fd.sync() }
            Files.move(temp.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
        return output
    }

    private fun json(text: String): String = buildString {
        append('"')
        for (c in text) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            in '\u0000'..'\u001f' -> append("\\u" + c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
        append('"')
    }
}
