package local.ringleader.core.metrics.archive

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import local.ringleader.core.ResourceId
import local.ringleader.core.metrics.Metric
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricPoint
import local.ringleader.core.metrics.MetricTarget

class MetricArchiveFormatTest {
    @Test fun keyCodecRoundTripsAllArchivableTargetsAndEscaping() {
        val keys = listOf(
            MetricKey(MetricTarget.Node("pve-01\twith\\slash\nline"), Metric.Cpu),
            MetricKey(MetricTarget.Node("pve-02", scope = "pdm-west"), Metric.DiskRead, instance = "nvme0\t1"),
            MetricKey(MetricTarget.Guest(ResourceId("https://192.0.2.10:8006", "", "VM", 101)), Metric.MemoryUsed),
            MetricKey(MetricTarget.Guest(ResourceId("https://192.0.2.11:8006", "cluster-a", "CT", 202)), Metric.NetIn, instance = ""),
            MetricKey(MetricTarget.Guest(ResourceId("https://192.0.2.11:8006", "cluster-a", "VM", 303)), Metric.NetOut, instance = "-"),
            MetricKey(MetricTarget.Storage("pve-01", "local-zfs", scope = "cluster-a"), Metric.DiskUsed),
            MetricKey(MetricTarget.Backup("pbs-main", store = null), Metric.DiskTotal),
            MetricKey(MetricTarget.Backup("pbs-main", store = "store-01"), Metric.DiskUsed, instance = "pool\\a"),
            MetricKey(MetricTarget.Backup("pbs-main", store = ""), Metric.DiskUsed),
        )
        for (key in keys) {
            val encoded = MetricKeyCodec.encode(key)
            assertNotNull(encoded, "Expected encodable key: $key")
            assertEquals(key, MetricKeyCodec.decode(encoded), "Round-trip failed for $key")
        }
        val inside = MetricKey(MetricTarget.Inside(MetricTarget.Node("pve-01")), Metric.Temperature, "pkg0")
        assertNull(MetricKeyCodec.encode(inside))
    }

    @Test fun keyCodecSkipsUnknownMetricAndTargetWithoutFailing() {
        assertNull(MetricKeyCodec.decode("node\tFutureQuantumLoad\t-\tpve-01\t"))
        assertNull(MetricKeyCodec.decode("futureTarget\tCpu\t-\tx\ty"))
        assertNull(MetricKeyCodec.decode("guest\tCpu\t-\thttps://192.0.2.1:8006\tbad scope with spaces\tVM\t100"))
        assertNull(MetricKeyCodec.decode("node\tCpu\tinvalidOpt\tpve-01\t"))
    }

    @Test fun dictionarySkipsUnknownFutureEntriesAndKeepsKnownOnes() = runTest {
        val root = Files.createTempDirectory("archive-dict-unknown")
        try {
            val server = "https://192.0.2.15:8006"
            val dir = root.resolve(serverFolderName(server))
            Files.createDirectories(dir)
            val dictFile = dir.resolve(DICT_FILE_NAME)
            val knownKey = MetricKey(MetricTarget.Node("node-a"), Metric.Cpu)
            val knownText = MetricKeyCodec.encode(knownKey)!!.toByteArray(Charsets.UTF_8)
            val unknownMetricText = "node\tFutureMetric99\t-\tnode-a\t".toByteArray(Charsets.UTF_8)
            val unknownTargetText = "rack\tCpu\t-\track-1\t".toByteArray(Charsets.UTF_8)

            val w = ByteWriter()
            w.writeUVarInt(3)
            w.writeUVarInt(1); w.writeUVarInt(unknownMetricText.size); w.writeBytes(unknownMetricText)
            w.writeUVarInt(2); w.writeUVarInt(knownText.size); w.writeBytes(knownText)
            w.writeUVarInt(5); w.writeUVarInt(unknownTargetText.size); w.writeBytes(unknownTargetText)
            FileChannel.open(dictFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                writeFully(ch, buildDictHeader())
                writeFully(ch, ByteBuffer.wrap(w.framed()))
            }

            val dict = ArchiveDictionary(dictFile)
            assertEquals(2, dict.idOf(knownKey))
            // New keys must not collide with unknown entry id 5.
            val newKey = MetricKey(MetricTarget.Node("node-a"), Metric.Load1)
            val assigned = dict.getOrAssign(newKey)
            assertNotNull(assigned)
            assertTrue(assigned > 5, "Expected new key id > 5, got $assigned")
            dict.close()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun cutAtEveryByteOffsetOfLastBlockAndFlipRandomBytes() = runTest {
        val baseDir = Files.createTempDirectory("archive-trunc-fuzz")
        try {
            val server = "https://192.0.2.21:8006"
            val key = MetricKey(MetricTarget.Node("pve-fuzz"), Metric.Cpu)
            val t0 = 1_760_000_000.0
            var now = t0 + 100.0

            val sourceRoot = baseDir.resolve("source")
            MetricArchives(sourceRoot, clock = { now }).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0, 0.25), MetricPoint(key, t0 + 10.0, 0.35)))
                    archives.flush()
                }
            }
            val segName = ArchiveResolution.Fine10s.segmentFileName((t0 * 1000.0).toLong())
            val segRel = "${serverFolderName(server)}/$segName"
            val block1End = Files.size(sourceRoot.resolve(segRel)).toInt()

            MetricArchives(sourceRoot, clock = { now }).use { archives ->
                archives.open(server).use { a ->
                    a.append(listOf(MetricPoint(key, t0 + 20.0, 0.55), MetricPoint(key, t0 + 30.0, 0.65)))
                    archives.flush()
                }
            }
            val fullBytes = Files.readAllBytes(sourceRoot.resolve(segRel))
            val block2End = fullBytes.size
            assertTrue(block2End > block1End + BLOCK_HEADER_BYTES, "Expected second block bytes after first block")

            // Cut at EVERY byte offset of the last block.
            for (cut in block1End until block2End) {
                val copyRoot = baseDir.resolve("cut-$cut")
                copyTree(sourceRoot, copyRoot)
                Files.write(copyRoot.resolve(segRel), fullBytes.copyOf(cut))

                MetricArchives(copyRoot, clock = { now }).use { archives ->
                    archives.open(server).use { a ->
                        val before = a.read(key, t0 - 10.0, t0 + 100.0)
                        assertNotNull(before, "Block 1 must survive cut at offset $cut")
                        assertEquals(2, before.size, "Expected 2 samples from block 1 at cut $cut")
                        assertEquals(0.25, before.avg[0], 1e-4)
                        assertEquals(0.35, before.avg[1], 1e-4)

                        // Next append truncates corrupt tail and writes block 3 cleanly.
                        a.append(listOf(MetricPoint(key, t0 + 40.0, 0.85)))
                        archives.flush()
                    }
                }
                MetricArchives(copyRoot, clock = { now }).use { archives ->
                    archives.open(server).use { a ->
                        val after = a.read(key, t0 - 10.0, t0 + 100.0)
                        assertNotNull(after, "After recovery append at cut $cut")
                        val finite = after.avg.filter { it.isFinite() }
                        assertEquals(3, finite.size, "Expected block 1 + block 3 after recovery at cut $cut")
                        assertEquals(0.85, finite.last(), 1e-4)
                    }
                }
            }

            // Flip random bytes across every position of the last block.
            val rng = Random(20261224L)
            for (trial in 0 until 40) {
                val copyRoot = baseDir.resolve("flip-$trial")
                copyTree(sourceRoot, copyRoot)
                val mutated = fullBytes.clone()
                val pos = block1End + (trial % (block2End - block1End))
                val mask = 1 shl rng.nextInt(8)
                mutated[pos] = (mutated[pos].toInt() xor mask).toByte()
                Files.write(copyRoot.resolve(segRel), mutated)

                MetricArchives(copyRoot, clock = { now }).use { archives ->
                    archives.open(server).use { a ->
                        val before = a.read(key, t0 - 10.0, t0 + 100.0)
                        assertNotNull(before, "Block 1 must survive flip trial $trial (pos=$pos)")
                        assertEquals(2, before.size)
                        a.append(listOf(MetricPoint(key, t0 + 40.0, 0.90)))
                        archives.flush()
                    }
                }
                MetricArchives(copyRoot, clock = { now }).use { archives ->
                    archives.open(server).use { a ->
                        val after = a.read(key, t0 - 10.0, t0 + 100.0)
                        assertNotNull(after)
                        val finite = after.avg.filter { it.isFinite() }
                        assertEquals(3, finite.size)
                        assertEquals(0.90, finite.last(), 1e-4)
                    }
                }
            }
        } finally {
            baseDir.toFile().deleteRecursively()
        }
    }

    @Test fun newerVersionFilesAreLeftUntouched() = runTest {
        val root = Files.createTempDirectory("archive-newer-ver")
        try {
            val server = "https://192.0.2.30:8006"
            val dir = root.resolve(serverFolderName(server))
            Files.createDirectories(dir)
            val t0 = 1_760_000_000.0
            val segPath = dir.resolve(ArchiveResolution.Fine10s.segmentFileName((t0 * 1000.0).toLong()))
            val newerSegBytes = byteArrayOf(
                'R'.code.toByte(), 'M'.code.toByte(), 'A'.code.toByte(), 'S'.code.toByte(),
                0, 2, ArchiveResolution.Fine10s.code, 0,
                1, 2, 3, 4, 5, 6, 7, 8,
            )
            Files.write(segPath, newerSegBytes)

            val key = MetricKey(MetricTarget.Node("pve-new"), Metric.Cpu)
            MetricArchives(root, clock = { t0 + 60.0 }).use { archives ->
                archives.open(server).use { a ->
                    assertNull(a.read(key, t0 - 10.0, t0 + 100.0))
                    a.append(listOf(MetricPoint(key, t0, 0.5)))
                    archives.flush()
                }
            }
            assertContentEquals(newerSegBytes, Files.readAllBytes(segPath), "Newer-version segment must remain untouched")

            // Newer-version dictionary file must also remain untouched.
            val root2 = Files.createTempDirectory("archive-newer-dict")
            try {
                val dir2 = root2.resolve(serverFolderName(server))
                Files.createDirectories(dir2)
                val dictPath = dir2.resolve(DICT_FILE_NAME)
                val newerDictBytes = byteArrayOf(
                    'R'.code.toByte(), 'M'.code.toByte(), 'A'.code.toByte(), 'K'.code.toByte(),
                    0, 9, 0, 0,
                    9, 8, 7, 6,
                )
                Files.write(dictPath, newerDictBytes)
                MetricArchives(root2, clock = { t0 + 60.0 }).use { archives ->
                    archives.open(server).use { a ->
                        assertNull(a.read(key, t0 - 10.0, t0 + 100.0))
                        a.append(listOf(MetricPoint(key, t0, 0.5)))
                        archives.flush()
                    }
                    assertNotNull(archives.problem.value)
                }
                assertContentEquals(newerDictBytes, Files.readAllBytes(dictPath), "Newer-version dictionary must remain untouched")
            } finally {
                root2.toFile().deleteRecursively()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun hostileHugeLengthsAndCountsDoNotAllocateOrThrow() = runTest {
        val root = Files.createTempDirectory("archive-hostile")
        try {
            val server = "https://192.0.2.40:8006"
            val dir = root.resolve(serverFolderName(server))
            Files.createDirectories(dir)
            val t0 = 1_760_000_000.0

            // Hostile dictionary claiming huge block length (2 GiB - 1).
            val dictFile = dir.resolve(DICT_FILE_NAME)
            val hugeBlockHdr = ByteArray(8)
            putIntBe(hugeBlockHdr, 0, Int.MAX_VALUE)
            putIntBe(hugeBlockHdr, 4, 0x12345678)
            FileChannel.open(dictFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                writeFully(ch, buildDictHeader())
                writeFully(ch, ByteBuffer.wrap(hugeBlockHdr))
            }
            val dict = ArchiveDictionary(dictFile)
            val key = MetricKey(MetricTarget.Node("pve-hostile"), Metric.Cpu)
            assertNull(dict.idOf(key))
            dict.close()

            // Hostile dictionary with valid CRC but claiming 1_000_000_000 entries and 1_000_000_000 text length.
            val hostileDict2 = root.resolve("hostile-dict2.rmk")
            val dw = ByteWriter()
            dw.writeUVarInt(1_000_000_000)
            dw.writeUVarInt(1)
            dw.writeUVarInt(1_000_000_000)
            FileChannel.open(hostileDict2, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                writeFully(ch, buildDictHeader())
                writeFully(ch, ByteBuffer.wrap(dw.framed()))
            }
            val dict2 = ArchiveDictionary(hostileDict2)
            assertNull(dict2.idOf(key))
            dict2.close()

            // Hostile segment claiming Int.MAX_VALUE block length.
            val segFile = dir.resolve(ArchiveResolution.Fine10s.segmentFileName((t0 * 1000.0).toLong()))
            FileChannel.open(segFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                writeFully(ch, buildSegmentHeader(ArchiveResolution.Fine10s))
                writeFully(ch, ByteBuffer.wrap(hugeBlockHdr))
            }
            val idx1 = scanSegmentFile(segFile, ArchiveResolution.Fine10s, t0)
            assertEquals(HEADER_BYTES.toLong(), idx1.validEnd)

            // Hostile segment with valid CRC but claiming huge sample count in tiny payload.
            val sw = ByteWriter()
            sw.writeUVarInt(1)
            sw.writeUVarInt(1_000_000_000)
            sw.writeLongBe((t0 * 1000.0).toLong())
            val segFile2 = dir.resolve("10s-2025-10-10.rma")
            FileChannel.open(segFile2, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                writeFully(ch, buildSegmentHeader(ArchiveResolution.Fine10s))
                writeFully(ch, ByteBuffer.wrap(sw.framed()))
            }
            val idx2 = scanSegmentFile(segFile2, ArchiveResolution.Fine10s, t0)
            assertEquals(HEADER_BYTES.toLong(), idx2.validEnd)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun copyTree(from: java.nio.file.Path, to: java.nio.file.Path) {
        Files.walk(from).use { stream ->
            for (src in stream) {
                val dst = to.resolve(from.relativize(src))
                if (Files.isDirectory(src)) Files.createDirectories(dst)
                else Files.copy(src, dst)
            }
        }
    }
}
