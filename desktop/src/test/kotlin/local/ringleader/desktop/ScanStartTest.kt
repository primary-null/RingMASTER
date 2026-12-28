package local.ringleader.desktop

import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import local.ringleader.core.AdapterFact
import local.ringleader.core.NetworkFacts
import local.ringleader.core.NetworkFactsRead
import local.ringleader.core.NetworkScanner
import local.ringleader.core.ScanInterface

class ScanStartTest {
    @Test fun aRecentReadStartsWithoutCheckingCardsAgain() = withScan {
        session.refresh()
        waitFor("the initial read to finish") { !session.reading }

        session.start()
        waitFor("the scan to finish") { !session.running }
        assertEquals(1, env.scansStarted)
        assertEquals(1, env.cardReads)
        assertEquals(1, env.factReads)
    }

    @Test fun sameCardsStartBeforeFreshFactsAndKeepTheRunningPlan() = withScan {
        readAndAge()
        val updated = readFacts(AdapterFact(7, "Ethernet", category = "Public"))
        env.facts = updated
        val factsHold = holdFacts()
        val scanHold = holdScan()

        session.start()
        waitFor("the scan to probe while the facts read is held") { seen.isNotEmpty() && env.factReads == 2 }
        assertSame(initialFacts, session.facts)
        assertTrue(session.reading)

        factsHold.complete(Unit)
        waitFor("the background read to finish") { !session.reading }
        assertSame(updated, session.facts)
        assertEquals(listOf("10.20.30.0/30"), session.plan.swept.map { it.id })

        scanHold.complete(Unit)
        waitFor("the scan to finish") { !session.running }
        assertEquals(setOf("10.20.30.1", "10.20.30.2"), seen)
        assertFalse(session.plan.hasWork)
    }

    @Test fun changedCardsWaitForFactsAndSweepOnlyTheNewNetwork() = withScan {
        readAndAge()
        env.cards = listOf(other)
        env.facts = readFacts(AdapterFact(8, "Wi-Fi", hardware = true))
        val factsHold = holdFacts()

        session.start()
        waitFor("the new card and the pending facts read") { session.cards == listOf(other) && env.factReads == 2 }
        assertEquals(0, env.scansStarted)

        factsHold.complete(Unit)
        waitFor("the scan to finish") { !session.running }
        assertEquals(setOf("10.20.40.1", "10.20.40.2"), seen)
    }

    @Test fun theSameCardsInAnotherOrderStartWithoutWaitingForFacts() = withScan {
        env.cards = listOf(lan, other)
        readAndAge()
        env.cards = env.cards.reversed()
        val factsHold = holdFacts()

        session.start()
        waitFor("the scan to start while the facts read is held") { env.scansStarted == 1 && env.factReads == 2 }
        assertEquals(listOf(lan, other), session.cards)
        factsHold.complete(Unit)
        waitFor("the scan and read to finish") { !session.running && !session.reading }
    }

    @Test fun startWithNoReadYetWaitsForTheFirstFacts() = withScan {
        val first = quietSession(scope, env)
        env.facts = readFacts(AdapterFact(7, "Ethernet", virtual = true))
        val factsHold = holdFacts()

        first.start()
        waitFor("the first read to reach facts") { env.factReads == 1 }
        assertTrue(first.running)
        assertEquals(0, env.scansStarted)

        factsHold.complete(Unit)
        waitFor("Start to settle with the first facts") { !first.running }
        assertEquals(NO_NETWORK_TO_SCAN, first.message)
        assertEquals(0, env.scansStarted)
    }

    @Test fun startWithProvisionalCardsSharesTheReadAlreadyInProgress() = withScan {
        env.facts = readFacts(AdapterFact(7, "Ethernet", virtual = true))
        val factsHold = holdFacts()
        session.refresh()
        waitFor("the provisional cards") { session.cards != null && env.factReads == 1 }
        assertNull(session.facts)

        session.start()
        delay(5)
        assertTrue(session.running)
        assertEquals(0, env.scansStarted)

        factsHold.complete(Unit)
        waitFor("Start to settle with the first facts") { !session.running }
        assertEquals(NO_NETWORK_TO_SCAN, session.message)
        assertEquals(0, env.scansStarted)
        assertEquals(1, env.cardReads)
        assertEquals(1, env.factReads)
    }

    @Test fun aChoiceMadeDuringAScanIsShownAtOnce() = withScan {
        session.refresh()
        waitFor("the initial read to finish") { !session.reading }
        val scanHold = holdScan()
        session.start()
        waitFor("the scan to probe") { seen.isNotEmpty() }

        session.setChoice("10.20.30.0/30", false)
        assertTrue(session.running)
        assertFalse(session.plan.hasWork)
        scanHold.complete(Unit)
        waitFor("the scan to finish") { !session.running }
        assertEquals(setOf("10.20.30.1", "10.20.30.2"), seen, "the running scan keeps what it started with")
    }

    @Test fun failedBackgroundFactsKeepTheLastGoodReadAndTheNextStartRetries() = withScan {
        readAndAge()
        val failure = NetworkFactsRead(null, "Could not read routes.")
        env.facts = failure

        session.start()
        waitFor("the scan and failed background read to finish") { env.factReads == 2 && !session.running && !session.reading }
        assertSame(initialFacts, session.facts)
        assertNull(session.plan.problem)

        val recovered = readFacts(AdapterFact(7, "New Ethernet name", hardware = true))
        env.facts = recovered
        session.start()
        waitFor("the second scan and retry to finish") { !session.running && !session.reading }
        assertEquals(3, env.factReads)
        assertSame(recovered, session.facts)

        env.facts = failure
        session.refresh(force = true)
        waitFor("the explicit refresh to finish") { !session.reading }
        assertSame(failure, session.facts)
        assertEquals(failure.problem, session.plan.problem)
    }

    @Test fun cancellingTheScanLeavesTheBackgroundReadRunning() = withScan {
        readAndAge()
        val updated = readFacts(AdapterFact(7, "New Ethernet name", hardware = true))
        env.facts = updated
        val factsHold = holdFacts()
        holdScan()

        session.start()
        waitFor("the scan and background read to be in flight") { seen.isNotEmpty() && env.factReads == 2 }
        session.cancel()
        waitFor("the scan to cancel") { !session.running }
        assertEquals(SCAN_CANCELLED, session.message)
        assertTrue(session.reading)

        factsHold.complete(Unit)
        waitFor("the background read to finish after cancellation") { !session.reading }
        assertSame(updated, session.facts)
    }

    private fun withScan(test: suspend Fixture.() -> Unit) = runBlocking {
        val job = SupervisorJob(coroutineContext[Job])
        try {
            Fixture(CoroutineScope(coroutineContext + job)).test()
        } finally {
            job.cancelAndJoin()
        }
    }

    private class Fixture(val scope: CoroutineScope) {
        val lan = ScanInterface("Ethernet", "10.20.30.1", 30, index = 7)
        val other = ScanInterface("Wi-Fi", "10.20.40.1", 30, index = 8)
        val initialFacts = readFacts(AdapterFact(7, "Ethernet", hardware = true))
        val seen = ConcurrentHashMap.newKeySet<String>()
        @Volatile private var scanHold: CompletableDeferred<Unit>? = null
        val env = FakeScanEnvironment(listOf(lan), initialFacts, make = {
            NetworkScanner { ip, _ ->
                seen += ip
                scanHold?.await()
                emptyList()
            }
        })
        private var now = 0L
        val session = ScanSession(scope, env, ScanChoices.inMemory(), nanoTime = { now })

        suspend fun readAndAge() {
            session.refresh()
            waitFor("the initial read to finish") { !session.reading }
            now += 31_000_000_000L
        }

        fun holdFacts() = CompletableDeferred<Unit>().also { env.hold = it }
        fun holdScan() = CompletableDeferred<Unit>().also { scanHold = it }
    }
}

private fun readFacts(adapter: AdapterFact) = NetworkFactsRead(NetworkFacts(listOf(adapter), emptyList()), null)

private suspend fun waitFor(what: String, condition: () -> Boolean) {
    val completed = withTimeoutOrNull(8_000L) {
        while (!condition()) delay(5)
        true
    }
    check(completed == true) { "Timed out waiting for $what" }
}
