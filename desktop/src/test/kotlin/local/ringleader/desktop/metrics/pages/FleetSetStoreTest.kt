package local.ringleader.desktop.metrics.pages

import java.nio.file.Files
import local.ringleader.core.NoVault
import local.ringleader.core.ResourceId
import local.ringleader.desktop.AppData
import local.ringleader.desktop.metrics.MetricTimePreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FleetSetStoreTest {
    private val serverA = "https://pve-a.example:8006"
    private val serverB = "https://pve-b.example:8006"

    @Test fun roundTripSaveOpenRenameDeleteAndPerServerIsolation() {
        val dir = Files.createTempDirectory("rm-fleet-sets")
        val file = dir.resolve("metric-sets.json")
        val store = FleetSetStore(file)

        val g1 = FleetTarget.GuestTarget(ResourceId(serverA, "", "VM", 101))
        val g2 = FleetTarget.GuestTarget(ResourceId(serverA, "east", "Container", 101))
        val n1 = FleetTarget.NodeTarget("pve1", "")

        val saved = store.save(serverA, "Database servers", FleetMetric.Disk, listOf(g1, g2, n1), MetricTimePreset.Hour6)
        assertNull(saved.error)
        assertNotNull(saved.set)

        val custom = store.save(
            serverA, "Incident window", FleetMetric.Cpu, listOf(g1),
            preset = null, customFrom = 1_700_000_000.0, customTo = 1_700_003_600.0,
        )
        assertNull(custom.error)
        assertNull(custom.set!!.range)
        assertEquals(1_700_000_000.0, custom.set!!.customFrom)

        val other = store.save(serverB, "Web tier", FleetMetric.Network, listOf(n1), MetricTimePreset.Day)
        assertNull(other.error)

        // Reload in a brand-new store instance.
        val reloaded = FleetSetStore(file)
        assertEquals(2, reloaded.list(serverA).size)
        assertEquals(1, reloaded.list(serverB).size)

        val first = reloaded.list(serverA).first()
        assertEquals("Database servers", first.name)
        assertEquals(FleetMetric.Disk, first.metric)
        assertEquals(MetricTimePreset.Hour6, first.range)
        assertEquals(listOf(g1, g2, n1), first.targets.mapNotNull { it.toFleetTarget(serverA) })

        // Rename and persist.
        assertNull(reloaded.rename(serverA, first.id, "Primary databases"))
        assertEquals("Primary databases", FleetSetStore(file).list(serverA).first().name)

        // Delete and persist.
        assertNull(reloaded.delete(serverA, first.id))
        assertEquals(1, FleetSetStore(file).list(serverA).size)
        assertEquals(1, FleetSetStore(file).list(serverB).size)
    }

    @Test fun enforcesMaxFiftySetsAndSixtyCharNamesAndSixTargets() {
        val dir = Files.createTempDirectory("rm-fleet-limits")
        val store = FleetSetStore(dir.resolve("metric-sets.json"))

        assertNotNull(store.save(serverA, "   ", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)
        assertNotNull(store.save(serverA, "a".repeat(61), FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)
        assertNotNull(store.save(serverA, "bad\nname", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)

        val sixty = "a".repeat(60)
        val manyTargets = (1..8).map { FleetTarget.GuestTarget(ResourceId(serverA, "", "VM", 100 + it)) }
        val ok = store.save(serverA, sixty, FleetMetric.Cpu, manyTargets, MetricTimePreset.Min30)
        assertNull(ok.error)
        assertEquals(MAX_COMPARISON_TARGETS, ok.set!!.targets.size)

        // Duplicate name rejected.
        assertNotNull(store.save(serverA, sixty, FleetMetric.Memory, emptyList(), MetricTimePreset.Min30).error)

        // Fill up to 50 sets, then verify 51st is rejected.
        for (i in 2..MAX_SAVED_SETS) {
            assertNull(store.save(serverA, "Set $i", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)
        }
        assertEquals(MAX_SAVED_SETS, store.list(serverA).size)
        assertNotNull(store.save(serverA, "Set 51", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)
    }

    @Test fun damagedFileIsLeftUntouchedAndBlocksSaving() {
        val dir = Files.createTempDirectory("rm-fleet-damaged")
        val file = dir.resolve("metric-sets.json")
        val corrupt = "{ not valid json !!!"
        Files.writeString(file, corrupt)

        val store = FleetSetStore(file)
        assertTrue(store.list(serverA).isEmpty())
        assertNotNull(store.blocked)

        val out = store.save(serverA, "Test", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30)
        assertNotNull(out.error)
        assertEquals(corrupt, Files.readString(file), "damaged file must not be overwritten")
    }

    @Test fun newerSchemaFileIsLeftUntouched() {
        val dir = Files.createTempDirectory("rm-fleet-newer")
        val file = dir.resolve("metric-sets.json")
        val newer = """{"version": 99, "connections": {}}"""
        Files.writeString(file, newer)

        val store = FleetSetStore(file)
        assertTrue(store.list(serverA).isEmpty())
        assertNotNull(store.blocked)
        assertNotNull(store.save(serverA, "Test", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)
        assertEquals(newer, Files.readString(file))
    }

    @Test fun clearAllRemovesSavedSetsAndMentionsThem() {
        val root = Files.createTempDirectory("rm-fleet-clear")
        val config = Files.createDirectories(root.resolve("config"))
        val cache = Files.createDirectories(root.resolve("cache"))
        val file = config.resolve("metric-sets.json")
        val store = FleetSetStore(file)
        assertNull(store.save(serverA, "Database servers", FleetMetric.Cpu, emptyList(), MetricTimePreset.Min30).error)
        assertTrue(Files.isRegularFile(file))

        assertEquals(emptyList(), AppData.clearAll(config, cache, NoVault("none")))
        assertFalse(Files.exists(file), "AppData.clearAll must delete metric-sets.json")
        assertTrue(AppData.removes.any { it.contains("metric sets", ignoreCase = true) })

        store.reload()
        assertTrue(store.list(serverA).isEmpty())
    }
}
