package local.ringleader.core.tools

import java.util.concurrent.TimeUnit
import local.ringleader.core.findExecutable
import org.junit.jupiter.api.Assumptions.assumeFalse

/**
 * True only when the system's own ping says it may not open its socket, as in a build sandbox without CAP_NET_RAW.
 * Any other ping failure is left for the test to report.
 */
internal val pingForbidden: Boolean by lazy {
    val ping = findExecutable("ping")
    if (windowsOs() || ping == null) return@lazy false
    val process = ProcessBuilder(ping, "-c", "1", "-W", "1", "127.0.0.1").redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() != 0 && output.contains("Operation not permitted")
}

internal fun assumePingAllowed() = assumeFalse(pingForbidden, "This system does not let ping open its socket")
