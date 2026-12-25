package local.ringleader.core.metrics.archive

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** What is directly in [dir]. A folder that fails halfway is an [IOException] too, not the unchecked one the stream throws. */
internal fun listFolder(dir: Path): List<Path> = try { Files.list(dir).use { it.toList() } } catch (e: UncheckedIOException) { throw e.cause ?: IOException(e) }

private data class DeletableSegment(val info: SegmentFileInfo, val size: Long)

/** Returns total bytes on disk of our own archive files inside our own server folders under [root]. */
internal fun scanArchiveUsage(root: Path): Long {
    if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0L
    var total = 0L
    try {
        listFolder(root).let { dirs ->
            for (dir in dirs) {
                if (!isOwnedServerDir(dir)) continue
                total += scanServerDirUsage(dir)
            }
        }
    } catch (_: IOException) {
        return total
    }
    return total
}

private fun scanServerDirUsage(dir: Path): Long {
    var total = 0L
    try {
        listFolder(dir).let { files ->
            for (file in files) {
                val name = file.fileName?.toString() ?: continue
                if (!isOwnedFileName(name)) continue
                total += safeFileSize(file)
            }
        }
    } catch (_: IOException) {
        return total
    }
    return total
}

/**
 * Enforces per-resolution retention and the global [limitBytes] cap across all server folders under [root].
 *
 * Deletes expired segments first, then the oldest 10 s segments, then 1 min, then 15 min until total size fits, and last the
 * dictionaries of servers that have no segment left. [ahead] is how far the clock of a folder's server is ahead of this one.
 * Never deletes [activeWritePaths], skips folders locked by another process, never follows symbolic links,
 * and never touches files outside our exact naming patterns.
 */
internal fun sweepArchive(
    root: Path,
    nowSec: Double,
    limitBytes: Long,
    activeWritePaths: Set<Path>,
    ownedLockDirs: Set<Path>,
    indexCache: SegmentIndexCache,
    ahead: Map<Path, Double> = emptyMap(),
): Long {
    if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0L
    var totalBytes = 0L
    val candidates = ArrayList<DeletableSegment>()
    val dictionaries = ArrayList<Path>()

    try {
        listFolder(root).let { dirs ->
            for (dir in dirs) {
                if (!isOwnedServerDir(dir)) continue
                val canDeleteInDir = dir in ownedLockDirs || !isLockedByOtherProcess(dir)
                collectServerSweepInfo(dir, canDeleteInDir, activeWritePaths, candidates) { bytes ->
                    totalBytes += bytes
                }
                if (canDeleteInDir) dictionaries.add(dir.resolve(DICT_FILE_NAME))
            }
        }
    } catch (_: IOException) {
        return totalBytes
    }

    // Phase 1: delete segments past their resolution's retention window.
    val remaining = ArrayList<DeletableSegment>(candidates.size)
    for (seg in candidates) {
        val expired = seg.info.endSec <= nowSec + (ahead[seg.info.path.parent] ?: 0.0) - seg.info.resolution.retentionSeconds
        if (expired) {
            if (deleteSegmentFile(seg.info.path, indexCache)) {
                totalBytes = maxOf(0L, totalBytes - seg.size)
            } else {
                remaining.add(seg)
            }
        } else {
            remaining.add(seg)
        }
    }

    // Phase 2: enforce global size cap by deleting oldest 10 s first, then 1 min, then 15 min.
    if (totalBytes > limitBytes && remaining.isNotEmpty()) {
        remaining.sortWith(
            compareBy<DeletableSegment>({ it.info.resolution.ordinal }, { it.info.startSec }, { it.info.path.toString() }),
        )
        for (seg in remaining) {
            if (totalBytes <= limitBytes) break
            if (deleteSegmentFile(seg.info.path, indexCache)) {
                totalBytes = maxOf(0L, totalBytes - seg.size)
            }
        }
    }
    for (file in dictionaries) {
        if (totalBytes <= limitBytes) break
        if (file in activeWritePaths || listServerSegments(file.parent).isNotEmpty()) continue
        val size = safeFileSize(file)
        try {
            if (size > 0L && Files.deleteIfExists(file)) totalBytes = maxOf(0L, totalBytes - size)
        } catch (_: IOException) {
            // Still there, still counted.
        }
    }

    return totalBytes
}

/**
 * Deletes only our own archive files inside our own server folders under [root], leaving foreign files and
 * symbolic links untouched. Removes an empty server folder afterwards, leaving non-empty ones intact.
 * Returns `(remainingOwnedBytes, hadErrors)`.
 */
internal fun deleteAllOwnedFiles(root: Path): Pair<Long, Boolean> {
    if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return 0L to false
    var hadErrors = false
    val serverDirs = ArrayList<Path>()
    try {
        listFolder(root).let { dirs ->
            for (dir in dirs) {
                if (isOwnedServerDir(dir)) serverDirs.add(dir)
            }
        }
    } catch (_: IOException) {
        return scanArchiveUsage(root) to true
    }

    for (dir in serverDirs) {
        try {
            for (file in listFolder(dir)) {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue
                val name = file.fileName?.toString() ?: continue
                if (!isOwnedFileName(name)) continue
                try {
                    Files.deleteIfExists(file)
                } catch (_: IOException) {
                    hadErrors = true
                }
            }
            try {
                Files.deleteIfExists(dir)
            } catch (_: DirectoryNotEmptyException) {
                // A foreign file lives in this folder: leave it and its folder alone.
            } catch (_: IOException) {
                hadErrors = true
            }
        } catch (_: IOException) {
            hadErrors = true
        }
    }
    return scanArchiveUsage(root) to hadErrors
}

private fun isOwnedServerDir(dir: Path): Boolean {
    if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false
    val name = dir.fileName?.toString() ?: return false
    return isServerFolderName(name)
}

private fun collectServerSweepInfo(
    dir: Path,
    canDeleteInDir: Boolean,
    activeWritePaths: Set<Path>,
    candidates: MutableList<DeletableSegment>,
    addBytes: (Long) -> Unit,
) {
    try {
        listFolder(dir).let { files ->
            for (file in files) {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue
                val name = file.fileName?.toString() ?: continue
                if (!isOwnedFileName(name)) continue
                val size = safeFileSize(file)
                addBytes(size)
                val seg = parseSegmentFile(file) ?: continue
                if (canDeleteInDir && file !in activeWritePaths) {
                    candidates.add(DeletableSegment(seg, size))
                }
            }
        }
    } catch (_: IOException) {
        // Ignore unreadable server folder during sweep.
    }
}

private fun deleteSegmentFile(path: Path, indexCache: SegmentIndexCache): Boolean {
    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
    indexCache.invalidate(path)
    return try {
        Files.deleteIfExists(path)
    } catch (_: IOException) {
        false
    }
}

private fun isLockedByOtherProcess(dir: Path): Boolean {
    val lockFile = dir.resolve(LOCK_FILE_NAME)
    if (Files.isSymbolicLink(lockFile) || !Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS)) return false
    return try {
        FileChannel.open(lockFile, StandardOpenOption.WRITE).use { ch ->
            val lock = try {
                ch.tryLock()
            } catch (_: OverlappingFileLockException) {
                return true
            }
            if (lock == null) {
                true
            } else {
                try { lock.release() } catch (_: IOException) { /* best effort */ }
                false
            }
        }
    } catch (_: IOException) {
        true
    }
}
