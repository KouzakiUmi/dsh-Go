package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * The repair script must keep working under the device's toybox userland:
 * no NUL pipes, no `find -exec cmd {} +` batching, no xargs. These are the
 * bugs that left ~2960 app-unreadable files on device and reported success.
 */
class SELinuxLabelRepairTest {
    private val script by lazy {
        SELinuxLabelRepair.repairScript(
            File("/data/user/0/pkg/files"),
            "u:object_r:app_data_file:s0:c205,c257,c512,c768",
            10461,
        )
    }

    @Test fun scriptAvoidsDeviceShellPitfalls() {
        // toybox awk printf "\0" emits nothing → xargs -0 execs one huge arg → E2BIG.
        assertFalse("no NUL in awk printf", script.contains("\\0"))
        assertFalse("no xargs", script.contains("xargs"))
        // find -exec cmd {} + batches past ARG_MAX and silently drops directories.
        assertFalse("no find -exec", script.contains("-exec"))
    }

    @Test fun scriptStreamsTheTreeAndRelabelsInPlace() {
        assertTrue(script.contains("ls -lZR"))
        assertTrue(script.contains("chcon -h")) // -h: relabel the link, not its target
        assertTrue(script.contains("app_data_file"))
        assertTrue(script.contains("c205,c257,c512,c768"))
        // Ownership gate keeps the repair scoped to the App's own data tree.
        assertTrue(script.contains("10461"))
    }

    @Test fun scriptQuotesPathsSafely() {
        val quoted = SELinuxLabelRepair.repairScript(
            File("/data/user/0/p'kg/files"),
            "ctx",
            10000,
        )
        assertTrue(quoted.contains("'\\''"))
        assertFalse(quoted.contains("\"R\"")) // the root is single-quoted, never bare
    }
}
