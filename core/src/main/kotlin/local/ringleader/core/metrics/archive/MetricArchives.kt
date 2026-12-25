package local.ringleader.core.metrics.archive

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.ringleader.core.createOwnerOnlyDirectories
import local.ringleader.core.grantOwnerOnly
import local.ringleader.core.metrics.MetricArchive
import local.ringleader.core.metrics.MetricBand
import local.ringleader.core.metrics.MetricKey
import local.ringleader.core.metrics.MetricPoint
import local.ringleader.core.metrics.MetricTarget

private const val DEFAULT_QUEUE_CAPACITY: Int = 512
private const val TICK_INTERVAL_MS: Long = 30_000L

private const val PROBLEM_WRITE_FAILED =
    "Metric history could not be written to disk, so RingMASTER is keeping recent readings in memory only."
private const val PROBLEM_NEWER_VERSION =
    "Saved metric history was written by a newer RingMASTER and was left untouched."
private const val PROBLEM_DELETE_FAILED =
    "Some saved metric history files could not be removed."

/** One open server handle returned by [MetricArchives.open]. Closing decrements the shared writer reference count. */
interface OpenArchive : MetricArchive, AutoCloseable

/**
 * Local disk archive for metric samples across all servers, owned by one app instance.
 *
 * Each server identity gets its own folder named by the first 32 hex chars of its SHA-256 hash.
 * All file I/O runs on one dedicated background thread. [OpenArchive.append] returns immediately on the caller's thread
 * via a bounded queue; [OpenArchive.read] suspends and executes on the background thread.
 */
class MetricArchives(
    val root: Path,
    private val clock: () -> Double = { System.currentTimeMillis() / 1000.0 },
    limitBytes: Long = DEFAULT_ARCHIVE_LIMIT_BYTES,
    enabled: Boolean = true,
    private val flushIntervalSeconds: Double = 300.0,
    private val sweepIntervalSeconds: Double = 3600.0,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ringmaster-metric-archive").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val queue = Channel<PendingBatch>(capacity = maxOf(1, queueCapacity))
    private val openLock = Any()
    private val activeSlots = HashMap<String, ServerSlot>()
    private val liveSlotsOnBg = LinkedHashSet<ServerSlot>()
    private val indexCache = SegmentIndexCache()
    private val scratchWriter = ByteWriter(4096)

    private val enabledFlag = AtomicBoolean(enabled)
    private val limitBytesRef = AtomicLong(maxOf(0L, limitBytes))
    private val closedFlag = AtomicBoolean(false)
    private val droppedBatchesCount = AtomicLong(0L)
    private val droppedPointsCount = AtomicLong(0L)

    private val _usage = MutableStateFlow(0L)
    val usage: StateFlow<Long> = _usage.asStateFlow()

    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** Number of appended batches dropped because the background queue was full. */
    val droppedBatches: Long get() = droppedBatchesCount.get()

    /** Number of appended points dropped because the background queue was full. */
    val droppedPoints: Long get() = droppedPointsCount.get()

    private var lastFlushTime: Double = Double.NaN
    private var lastSweepTime: Double = Double.NaN

    init {
        scope.launch {
            startupSweep()
            for (batch in queue) {
                processBatch(batch)
                maybePeriodicWork()
            }
        }
        scope.launch {
            while (isActive) {
                delay(TICK_INTERVAL_MS)
                drainQueue()
                maybePeriodicWork()
            }
        }
    }

    /**
     * Opens the archive for [server] (its origin identity).
     * Opening the same server twice in this process shares one writer until every handle is closed.
     */
    fun open(server: String): OpenArchive {
        val folder = serverFolderName(server)
        val slot = synchronized(openLock) {
            if (closedFlag.get()) return ClosedHandle
            val existing = activeSlots[folder]
            if (existing != null) {
                existing.refCount++
                existing
            } else {
                val created = ServerSlot(folder, root.resolve(folder))
                activeSlots[folder] = created
                scope.launch { registerSlot(created) }
                created
            }
        }
        return Handle(this, slot)
    }

    fun setEnabled(enabled: Boolean) {
        val prev = enabledFlag.getAndSet(enabled)
        if (prev == enabled || closedFlag.get()) return
        scope.launch {
            drainQueue()
            if (!enabled) {
                for (slot in liveSlotsOnBg) {
                    flushSlot(slot, closing = true)
                    slot.closeWriteHandles()
                }
                _usage.value = scanArchiveUsage(root)
            } else {
                for (slot in liveSlotsOnBg) {
                    slot.writeDisabled = false
                    slot.writeInitialized = false
                }
            }
        }
    }

    fun setLimit(limitBytes: Long) {
        limitBytesRef.set(maxOf(0L, limitBytes))
        if (closedFlag.get()) return
        scope.launch {
            drainQueue()
            runSweep()
        }
    }

    /** Writes all queued samples to disk on the background thread, except those of a 10 s, 1 min or 15 min slot still under way. */
    suspend fun flush() {
        if (closedFlag.get()) return
        withContext(dispatcher) {
            drainQueue()
            flushAllSlots()
            maybePeriodicWork()
            _usage.value = scanArchiveUsage(root)
        }
    }

    /** Closes writers, deletes only our own archive files, and lets active writers start fresh. */
    suspend fun deleteAll() {
        if (closedFlag.get()) return
        withContext(dispatcher) {
            discardQueue()
            for (slot in liveSlotsOnBg) slot.resetAll()
            indexCache.clear()
            val (remaining, hadErrors) = deleteAllOwnedFiles(root)
            _usage.value = remaining
            _problem.value = if (hadErrors) PROBLEM_DELETE_FAILED else null
            if (enabledFlag.get()) {
                for (slot in liveSlotsOnBg.toList()) ensureWriteReady(slot)
            }
        }
    }

    /**
     * Stops writing and closes every open file handle and lock so the OS (especially Windows) can delete
     * [root] during "Clear everything".
     */
    suspend fun prepareForWipe() {
        enabledFlag.set(false)
        if (closedFlag.get()) return
        withContext(dispatcher) {
            discardQueue()
            for (slot in liveSlotsOnBg) slot.resetAll()
            indexCache.clear()
            _usage.value = 0L
        }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        synchronized(openLock) { activeSlots.clear() }
        queue.close()
        val future = executor.submit {
            drainQueue()
            for (slot in liveSlotsOnBg) {
                flushSlot(slot, closing = true)
                slot.closeAll()
            }
            liveSlotsOnBg.clear()
            indexCache.clear()
        }
        try {
            future.get(10L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: TimeoutException) {
            // Shutdown took too long; cancel scope below.
        } catch (_: ExecutionException) {
            // Never throw into the app on close.
        }
        scope.cancel()
        executor.shutdown()
    }

    private fun enqueue(slot: ServerSlot, points: List<MetricPoint>) {
        if (points.isEmpty() || !enabledFlag.get() || closedFlag.get()) return
        // The clock difference as it was when these points were stamped.
        val sent = queue.trySend(PendingBatch(slot, points, slot.ahead))
        if (!sent.isSuccess) {
            droppedBatchesCount.incrementAndGet()
            droppedPointsCount.addAndGet(points.size.toLong())
        }
    }

    private fun releaseHandle(slot: ServerSlot) {
        val last = synchronized(openLock) {
            slot.refCount--
            if (slot.refCount <= 0) {
                if (activeSlots[slot.folder] === slot) activeSlots.remove(slot.folder)
                slot.released = true
                true
            } else {
                false
            }
        }
        if (last && !closedFlag.get()) {
            scope.launch { closeSlot(slot) }
        }
    }

    private suspend fun readFromSlot(slot: ServerSlot, key: MetricKey, from: Double, to: Double): MetricBand? {
        if (closedFlag.get() || key.target is MetricTarget.Inside) return null
        return try {
            withContext(dispatcher) {
                drainQueue()
                maybePeriodicWork()
                if (!slot.closedOnBg) {
                    if (slot.readOnly || !enabledFlag.get()) slot.dictionary.reloadIfGrown()
                    val keyId = slot.dictionary.idOf(key) ?: return@withContext null
                    readArchivedBand(slot.dir, keyId, from, to, clock(), slot.buffers[keyId], indexCache)
                } else {
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    // ---- Background-thread operations (only ever called on [dispatcher]) ----

    private fun startupSweep() {
        val now = clock()
        lastFlushTime = now
        lastSweepTime = now
        runSweep()
    }

    private fun registerSlot(slot: ServerSlot) {
        if (slot.closedOnBg) return
        liveSlotsOnBg.add(slot)
        if (enabledFlag.get()) ensureWriteReady(slot)
    }

    private fun closeSlot(slot: ServerSlot) {
        drainQueue()
        finishSlot(slot)
        refreshUsage()
    }

    /** Writes what [slot] still holds and lets go of its files and its lock. Doing it again does nothing. */
    private fun finishSlot(slot: ServerSlot) {
        if (slot.closedOnBg) return
        flushSlot(slot, closing = true)
        slot.closeAll()
        slot.closedOnBg = true
        liveSlotsOnBg.remove(slot)
    }

    /** Measures the archive again. The limit holds after every write, not only at the hourly sweep. */
    private fun refreshUsage() {
        _usage.value = scanArchiveUsage(root)
        if (_usage.value > limitBytesRef.get()) runSweep()
    }

    private fun drainQueue() {
        while (true) {
            val batch = queue.tryReceive().getOrNull() ?: break
            processBatch(batch)
        }
    }

    private fun discardQueue() {
        while (true) {
            if (queue.tryReceive().getOrNull() == null) break
        }
    }

    private fun processBatch(batch: PendingBatch) {
        val slot = batch.slot
        if (slot.closedOnBg || !enabledFlag.get() || slot.writeDisabled) return
        ensureWriteReady(slot)
        if (slot.readOnly || slot.writeDisabled) return
        // Samples carry the server's time, so they are judged by the server's clock.
        val now = clock() + batch.ahead
        val maxTime = now + MAX_FUTURE_SECONDS
        for (point in batch.points) {
            if (point.key.target is MetricTarget.Inside) continue
            val t = point.time
            val v = point.value
            if (!t.isFinite() || !v.isFinite() || t < 0.0 || t > maxTime) continue
            if (!v.toFloat().isFinite()) continue
            val keyId = slot.dictionary.getOrAssign(point.key) ?: continue
            val timeMs = (t * 1000.0).roundToLong()
            if (timeMs < 0L) continue
            val state = slot.buffers.getOrPut(keyId) { KeyWriteState() }
            if (state.ingest(timeMs, v, now)) {
                flushKeyPending(slot, keyId, state, now)
                if (slot.writeDisabled) return
            }
        }
    }

    private fun ensureWriteReady(slot: ServerSlot) {
        if (slot.writeInitialized || slot.writeDisabled || !enabledFlag.get()) return
        slot.writeInitialized = true
        liveSlotsOnBg.add(slot)
        // A server opened again right after it was closed: the one before may still hold the lock. Everything for it came
        // earlier in the queue, so it can be finished now.
        liveSlotsOnBg.filter { it !== slot && it.folder == slot.folder && it.released }.forEach(::finishSlot)
        try {
            if (Files.isSymbolicLink(root) || Files.isSymbolicLink(slot.dir)) {
                disableWriting(slot, PROBLEM_WRITE_FAILED)
                return
            }
            createOwnerOnlyDirectories(root)
            createOwnerOnlyDirectories(slot.dir)
            val lockFile = slot.dir.resolve(LOCK_FILE_NAME)
            if (Files.isSymbolicLink(lockFile)) {
                disableWriting(slot, PROBLEM_WRITE_FAILED)
                return
            }
            val existed = Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)
            val ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            if (!existed) grantOwnerOnly(lockFile)
            val lock = try {
                ch.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                try { ch.close() } catch (_: IOException) { /* best effort */ }
                slot.readOnly = true
                return
            }
            slot.lockChannel = ch
            slot.fileLock = lock
            slot.readOnly = false
            // Load dictionary now so newer-version dictionaries are detected before any write.
            slot.dictionary.idOf(DUMMY_PROBE_KEY)
            if (slot.dictionary.untouchable) {
                val msg = if (slot.dictionary.newerVersion) PROBLEM_NEWER_VERSION else PROBLEM_WRITE_FAILED
                disableWriting(slot, msg)
                return
            }
            // Clear a stale write problem once a fresh open succeeds.
            if (_problem.value == PROBLEM_WRITE_FAILED) _problem.value = null
        } catch (_: IOException) {
            disableWriting(slot, PROBLEM_WRITE_FAILED)
        } catch (_: SecurityException) {
            disableWriting(slot, PROBLEM_WRITE_FAILED)
        }
    }

    private fun maybePeriodicWork() {
        val now = clock()
        if (lastFlushTime.isNaN()) lastFlushTime = now
        if (lastSweepTime.isNaN()) lastSweepTime = now

        val sinceFlush = now - lastFlushTime
        if (sinceFlush >= flushIntervalSeconds || sinceFlush < 0.0) {
            flushAllSlots()
            lastFlushTime = now
        }
        val sinceSweep = now - lastSweepTime
        if (sinceSweep >= sweepIntervalSeconds || sinceSweep < 0.0) {
            runSweep()
            indexCache.evictIdle(now)
            lastSweepTime = now
        }
    }

    private fun flushAllSlots() {
        var wrote = 0L
        for (slot in liveSlotsOnBg) wrote += flushSlot(slot, closing = false)
        if (wrote > 0L) refreshUsage()
    }

    private fun flushSlot(slot: ServerSlot, closing: Boolean): Long {
        if (slot.readOnly || slot.writeDisabled || !slot.writeInitialized) return 0L
        val now = clock()
        val serverMs = ((now + slot.ahead) * 1000.0).roundToLong()
        var wrote = 0L
        for ((keyId, state) in slot.buffers) {
            state.stageDirtyActive(serverMs, closing)
            wrote += flushKeyPending(slot, keyId, state, now)
            if (slot.writeDisabled) break
        }
        return wrote
    }

    private fun flushKeyPending(slot: ServerSlot, keyId: Int, state: KeyWriteState, now: Double): Long {
        if (slot.readOnly || slot.writeDisabled) return 0L
        var totalWritten = 0L
        val hasAny = state.pending10s.totalSamples > 0 || state.pending1m.totalSamples > 0 || state.pending15m.totalSamples > 0
        if (!hasAny) return 0L
        try {
            // Write newly assigned dictionary entries BEFORE any segment block referencing them.
            if (slot.dictionary.hasPending()) {
                totalWritten += slot.dictionary.flushPending()
            }
            totalWritten += flushPendingBuffer(slot, keyId, state.pending10s, now)
            totalWritten += flushPendingBuffer(slot, keyId, state.pending1m, now)
            totalWritten += flushPendingBuffer(slot, keyId, state.pending15m, now)
        } catch (e: UntouchableSegmentException) {
            if (e.newerVersion) _problem.value = PROBLEM_NEWER_VERSION
            state.pending10s.clear()
            state.pending1m.clear()
            state.pending15m.clear()
        } catch (_: IOException) {
            disableWriting(slot, PROBLEM_WRITE_FAILED)
        } catch (_: SecurityException) {
            disableWriting(slot, PROBLEM_WRITE_FAILED)
        }
        if (totalWritten > 0L) _usage.value += totalWritten
        return totalWritten
    }

    private fun flushPendingBuffer(slot: ServerSlot, keyId: Int, pending: PendingKeyBuffer, now: Double): Long {
        if (pending.totalSamples == 0) return 0L
        var wrote = 0L
        for ((segKey, samples) in pending.bySegment) {
            if (samples.size == 0) continue
            val writer = slot.segmentWriter(pending.resolution, segKey, indexCache)
            if (writer.untouchable) continue
            try {
                wrote += writer.appendSamples(keyId, samples, now, scratchWriter)
            } catch (e: UntouchableSegmentException) {
                if (e.newerVersion) _problem.value = PROBLEM_NEWER_VERSION
                // Leave the untouchable file alone and continue flushing other segments.
            }
        }
        pending.clear()
        return wrote
    }

    private fun disableWriting(slot: ServerSlot, message: String) {
        slot.writeDisabled = true
        slot.closeWriteHandles()
        for (state in slot.buffers.values) state.clearAll()
        slot.buffers.clear()
        _problem.value = message
    }

    /**
     * Removes what is past its time and then, while the archive is over its limit, the oldest and finest files first. The files
     * being written count too: when nothing else is left to remove they are closed and removed, finest first, and writing goes
     * on in new ones.
     */
    private fun runSweep() {
        val limit = limitBytesRef.get()
        var remaining = sweepOnce(limit)
        for (resolution in ArchiveResolution.entries) {
            if (remaining <= limit) break
            if (liveSlotsOnBg.count { it.closeWriters(resolution) } > 0) remaining = sweepOnce(limit)
        }
        if (remaining > limit) {
            // Only dictionaries are left. Nothing on disk refers to them any more, so their numbers can be given out again.
            val bare = liveSlotsOnBg.filter { it.fileLock != null && !it.writeDisabled && listServerSegments(it.dir).isEmpty() }
            for (slot in bare) slot.forgetKeys()
            if (bare.isNotEmpty()) remaining = scanArchiveUsage(root)
        }
        _usage.value = remaining
    }

    private fun sweepOnce(limit: Long): Long {
        val now = clock()
        val activePaths = HashSet<Path>()
        val ownedDirs = HashSet<Path>()
        val ahead = HashMap<Path, Double>()
        for (slot in liveSlotsOnBg) {
            slot.closeStaleWriters(maxOf(0L, ((now + slot.ahead) * 1000.0).roundToLong()))
            ahead[slot.dir] = slot.ahead
            if (slot.fileLock != null) ownedDirs.add(slot.dir)
            slot.collectActiveWritePaths(activePaths)
        }
        return sweepArchive(root, now, limit, activePaths, ownedDirs, indexCache, ahead)
    }

    private class PendingBatch(val slot: ServerSlot, val points: List<MetricPoint>, val ahead: Double)

    private class ServerSlot(val folder: String, val dir: Path) {
        var refCount: Int = 1
        var writeInitialized: Boolean = false
        var readOnly: Boolean = false
        var writeDisabled: Boolean = false
        var closedOnBg: Boolean = false
        /** Every handle is closed: nothing new comes for it. */
        @Volatile var released: Boolean = false
        /** Seconds the server's clock is ahead of this computer's. */
        @Volatile var ahead: Double = 0.0

        var lockChannel: FileChannel? = null
        var fileLock: FileLock? = null
        val dictionary = ArchiveDictionary(dir.resolve(DICT_FILE_NAME))
        val buffers = HashMap<Int, KeyWriteState>()
        private val writers = HashMap<Pair<ArchiveResolution, Long>, SegmentWriter>()

        fun segmentWriter(resolution: ArchiveResolution, segKey: Long, indexCache: SegmentIndexCache): SegmentWriter {
            val mapKey = resolution to segKey
            writers[mapKey]?.let { return it }
            // Keep at most two open segment writers per resolution (current + previous day/month for late samples).
            val sameRes = writers.keys.filter { it.first == resolution }.sortedBy { it.second }
            if (sameRes.size >= 2) {
                writers.remove(sameRes.first())?.close()
            }
            val path = dir.resolve(resolution.segmentFileNameForKey(segKey))
            return SegmentWriter(path, resolution, indexCache).also { writers[mapKey] = it }
        }

        fun collectActiveWritePaths(out: MutableSet<Path>) {
            for (writer in writers.values) out.add(writer.path)
            out.add(dir.resolve(DICT_FILE_NAME))
        }

        /** False when none was open. */
        fun closeWriters(resolution: ArchiveResolution): Boolean {
            val open = writers.keys.filter { it.first == resolution }
            for (key in open) writers.remove(key)?.close()
            return open.isNotEmpty()
        }

        /** Starts the dictionary again. What is still buffered goes with it, because it is filed under the old numbers. */
        fun forgetKeys() {
            dictionary.reset()
            buffers.clear()
            try { Files.deleteIfExists(dir.resolve(DICT_FILE_NAME)) } catch (_: IOException) { /* Read back as it is. */ }
        }

        fun closeStaleWriters(nowMs: Long) {
            val it = writers.entries.iterator()
            while (it.hasNext()) {
                val (key, writer) = it.next()
                val currentSegKey = key.first.segmentKey(nowMs)
                if (key.second != currentSegKey) {
                    writer.close()
                    it.remove()
                }
            }
        }

        fun closeWriteHandles() {
            for (writer in writers.values) writer.close()
            writers.clear()
            dictionary.close()
            fileLock?.let { lock ->
                try { lock.release() } catch (_: IOException) { /* best effort */ }
            }
            fileLock = null
            lockChannel?.let { ch ->
                try { ch.close() } catch (_: IOException) { /* best effort */ }
            }
            lockChannel = null
        }

        fun closeAll() {
            closeWriteHandles()
            buffers.clear()
        }

        fun resetAll() {
            closeAll()
            dictionary.reset()
            writeInitialized = false
            readOnly = false
            writeDisabled = false
        }
    }

    private class Handle(private val owner: MetricArchives, private val slot: ServerSlot) : OpenArchive {
        private val closed = AtomicBoolean(false)

        override fun append(points: List<MetricPoint>) {
            if (closed.get()) return
            owner.enqueue(slot, points)
        }

        override fun serverAhead(seconds: Double) {
            if (seconds.isFinite()) slot.ahead = seconds
        }

        override suspend fun read(key: MetricKey, from: Double, to: Double): MetricBand? {
            if (closed.get()) return null
            return owner.readFromSlot(slot, key, from, to)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) owner.releaseHandle(slot)
        }
    }

    private object ClosedHandle : OpenArchive {
        override fun append(points: List<MetricPoint>) = Unit
        override suspend fun read(key: MetricKey, from: Double, to: Double): MetricBand? = null
        override fun close() = Unit
    }

    private companion object {
        private val DUMMY_PROBE_KEY = MetricKey(MetricTarget.Node(""), local.ringleader.core.metrics.Metric.Cpu)
    }
}
