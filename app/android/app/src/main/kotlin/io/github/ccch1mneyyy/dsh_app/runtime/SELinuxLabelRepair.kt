package io.github.ccch1mneyyy.dsh_app.runtime

import android.os.Process
import java.io.File

/**
 * Root sessions create files in the App's own data tree labelled app_data_file:s0 without the
 * App's categories (the KernelSU su domain cannot set filecon/fscreate — verified on device),
 * and the App domain can no longer read or unlink them. The end-of-session sweep in the
 * supervisor keeps future sessions clean; this fixes the backlog left behind by earlier runs
 * or by manual root work: on a confirmed access-denied during preparation, one `su` repair
 * pass restores the App's own label so the failed step can run once more.
 */
internal object SELinuxLabelRepair {

    private fun appContext(): String? {
        val uid = Process.myUid()
        if (uid < 10000) return null
        val appId = uid - 10000
        return "u:object_r:app_data_file:s0:c${appId and 0xff},c${256 + (appId shr 8 and 0xff)},c512,c768"
    }

    /**
     * The `su -c` command [run] executes: relabel every app_data_file entry under
     * [dataRoot] that lacks the App's categories, in place (symlinks included).
     *
     * Device-shell constraints this script is written around (do not reintroduce):
     *   - no NUL pipes: toybox `awk printf "%s\0"` outputs nothing, so `xargs -0`
     *     would pass one giant argument and exec fails with E2BIG;
     *   - no `find -exec cmd {} +`: it batches past ARG_MAX and silently drops
     *     whole directories on a large backlog (the failure that hid `usr/bin/ld.so`);
     *   - no `xargs` in general: toybox xargs has no working size cap here.
     * `ls -lZR` streams the tree in one pass (no exec batching, no ARG_MAX); the
     * awk reads the directory headers and emits newline-separated paths — rootfs
     * paths carry no newlines by construction — and the loop chcons them one by
     * one. `chcon -h` relabels the link itself, never its (often root-owned,
     * host-absolute) target.
     */
    internal fun repairScript(dataRoot: File, context: String, uid: Int): String {
        val script = """
            R=${quote(dataRoot.canonicalPath)}
            C=${quote(context)}
            U=$(stat -c %u "${'$'}R" 2>/dev/null) || exit 1
            [ "${'$'}U" = "$uid" ] || exit 2
            ls -lZR "${'$'}R" 2>/dev/null | \
              awk -v c="${'$'}C" '
                /^\/.*:${'$'}/ { dir=substr(${'$'}0,1,length(${'$'}0)-1); next }
                /^total/ { next }
                NF>=9 {
                  ctx=${'$'}5; name=${'$'}9
                  for(i=10;i<=NF;i++){ if(${'$'}i=="->") break; name=name" "${'$'}i }
                  if (name=="." || name=="..") next
                  if (index(ctx,c)!=1 && ctx ~ /:app_data_file:/) print dir "/" name
                }' | \
              while IFS= read -r f; do chcon -h "${'$'}C" "${'$'}f" || exit 3; done
        """.trimIndent()
        return script.replace('\n', ';')
    }

    /** One bounded root repair of app_data_file labels under [dataRoot]. Returns true when the
     * pass ran and reported success; false on a missing su, a bad root or a failed command. */
    fun run(dataRoot: File): Boolean {
        val context = appContext() ?: return false
        val script = repairScript(dataRoot, context, Process.myUid())
        return runCatching {
            val process = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
            process.outputStream.close()
            process.inputStream.use { it.readBytes() } // drain so a full buffer cannot stall exit
            if (!process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroy()
                return@runCatching false
            }
            process.exitValue() == 0
        }.getOrDefault(false)
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
