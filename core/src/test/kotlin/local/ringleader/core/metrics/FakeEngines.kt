package local.ringleader.core.metrics

import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import local.ringleader.core.guesthelper.EngineMetricsReply
import local.ringleader.core.guesthelper.EngineSeries
import local.ringleader.core.guesthelper.GuestHelperException
import local.ringleader.core.guesthelper.GuestHelperFailure
import local.ringleader.core.guesthelper.GuestHelperIdentity
import local.ringleader.core.guesthelper.GuestHelperLink
import local.ringleader.core.guesthelper.GuestHelperPlace
import local.ringleader.core.guesthelper.GuestHelperSees
import local.ringleader.core.integrations.GuestRef

internal const val FAKE_SERVER = "https://example.test:8006"

internal fun fakeLink(place: GuestHelperPlace, id: String = place.toString()) =
    GuestHelperLink(id, place, if (place is GuestHelperPlace.Wsl) "127.0.0.1" else "192.0.2.7", 8696, "ab".repeat(32), "0.3.0", "fixture", Instant.EPOCH, null)

internal fun guestPlace(id: Int, server: String = FAKE_SERVER) = GuestHelperPlace.Guest(GuestRef("VM", id), server)

/**
 * Engines that are made up here, on virtual time. Each has a row every ten seconds of the last [kept] seconds and one for the
 * moment it is asked; its network counter grows by 100 bytes a second.
 */
internal class FakeEngines(private val test: TestScope, private val start: Long) : EngineMetricReads {
    data class Ask(val at: Long, val id: String, val since: Long?, val step: Int?)

    val asks = mutableListOf<Ask>()
    var paired = listOf<GuestHelperLink>()
    var takes = 0L
    var running = HashMap<String, Int>()
    var most = 0
    var page = 1000
    var kept = 86_400L
    /** Seconds the Engines' clocks are ahead of this computer's. */
    var ahead = 0.0
    var run = "a"
    /** The counter starts from zero at this second. */
    var born = 0L
    var endless = false
    var refuse: (String) -> GuestHelperFailure? = { null }
    override val changes = MutableStateFlow(0)
    override fun links() = paired

    fun pair(vararg links: GuestHelperLink) { paired = links.toList(); changes.value++ }
    fun of(id: String) = asks.filter { it.id == id }

    private suspend fun <T> answer(link: GuestHelperLink, since: Long?, step: Int?, reply: () -> T): T {
        asks += Ask(test.currentTime, link.id, since, step)
        running.merge(link.id, 1, Int::plus); most = maxOf(most, running.values.sum())
        check(running.getValue(link.id) == 1) { "One request for each Engine." }
        try {
            delay(takes)
            refuse(link.id)?.let { throw GuestHelperException(it, "Made up: $it.") }
            return reply()
        } finally { running.merge(link.id, -1, Int::plus) }
    }

    private fun nowMs() = start * 1000 + test.currentTime + (ahead * 1000).toLong()

    override suspend fun identify(link: GuestHelperLink) = answer(link, null, null) {
        val sees = GuestHelperSees(0, 0, false, false, false, false, false)
        GuestHelperIdentity("0.3.1", 1, "0".repeat(64), "fixture", "debian", "13", "Debian", "vm", "", "x86_64", 999, false, sees, 0, nowMs() / 1000)
    }

    override suspend fun metrics(link: GuestHelperLink, since: Long, step: Int) = answer(link, since, step) {
        val now = nowMs()
        val oldest = maxOf((now / 1000 - kept) / 10 * 10, born)
        val from = maxOf(oldest, since / 1000 + 1)
        val spaced = ((from + step - 1) / step * step..now / 1000 step step.toLong()).map { it * 1000 }
        // The newest reading is given whatever the step is, as the Engine does.
        val all = if (now > maxOf(since, spaced.lastOrNull() ?: 0)) spaced + now else spaced
        val times = all.take(page).toLongArray()
        val series = listOf(EngineSeries("load.1", "", false, null), EngineSeries("net.in", "eno1", true, null), EngineSeries("temp", "cpu", false, 90.0))
        EngineMetricsReply(run, now, 8, oldest * 1000, endless || all.size > page, series, times,
            times.map { doubleArrayOf(1.5, (it / 1000.0 - (if (born > 0) born else start - 90_000)) * 100, 40.0) })
    }
}
