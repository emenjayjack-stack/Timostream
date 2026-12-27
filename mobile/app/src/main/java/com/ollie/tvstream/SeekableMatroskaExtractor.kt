package com.ollie.tvstream

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import kotlin.math.max
import kotlin.math.min

/**
 * Wraps Media3's [MatroskaExtractor] so MKV files missing a Cues index (common in
 * streaming muxes) remain seekable over HTTP Range:
 *  - Exposes an estimated linear [SeekMap] so ExoPlayer enables the scrubber thumb
 *    and 10s rewind/forward buttons.
 *  - On seek, scans forward to the next valid Matroska Cluster ID (0x1F 0x43 0xB6 0x75)
 *    with a recognized child element so [MatroskaExtractor] resyncs cleanly mid-file.
 */
@UnstableApi
class SeekableMatroskaExtractor(
    private val delegate: MatroskaExtractor,
    private val totalBytes: Long
) : Extractor {

    private var usingFallbackSeekMap = false
    private var fallbackDurationUs = C.TIME_UNSET
    private var firstClusterOffset = 4096L
    private var lastReadPos = 0L

    private var needsClusterResync = false
    private var lastSnappedPos = -1L
    private var pendingSeekTimeUs = 0L
    private var scanStartPos = 0L
    private var scanBuf = ByteArray(SCAN_CHUNK_BYTES)

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        val wrapper = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) {
                if (!seekMap.isSeekable && seekMap.durationUs > 0L && totalBytes > 64L * 1024L) {
                    usingFallbackSeekMap = true
                    fallbackDurationUs = seekMap.durationUs
                    // Approximate start of Cluster data so linear interpolation avoids header bytes.
                    firstClusterOffset = lastReadPos.coerceIn(0L, totalBytes / 10L)
                    Log.d(
                        TAG,
                        "MKV unindexed (no Cues) -> enabling Cluster seek fallback: dur=${fallbackDurationUs / 1_000_000L}s total=${formatBytes(totalBytes)} startOffset=$firstClusterOffset"
                    )
                    output.seekMap(ClusterEstimateSeekMap(fallbackDurationUs, firstClusterOffset, totalBytes))
                } else {
                    usingFallbackSeekMap = false
                    output.seekMap(seekMap)
                }
            }
        }
        delegate.init(wrapper)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (needsClusterResync) {
            val foundPos = findNextClusterOffset(input)
            needsClusterResync = false
            if (foundPos >= 0L) {
                Log.d(TAG, "MKV cluster resync: target=${pendingSeekTimeUs / 1_000_000L}s pos=$foundPos (delta=${foundPos - scanStartPos})")
                lastSnappedPos = foundPos
                delegate.seek(foundPos, pendingSeekTimeUs)
                seekPosition.position = foundPos
                return Extractor.RESULT_SEEK
            }
            Log.w(TAG, "MKV cluster resync missed within ${MAX_SCAN_BYTES / (1024 * 1024)}MB from $scanStartPos")
        }
        // Clear guard once we have started reading normally from the snapped Cluster boundary.
        if (lastSnappedPos >= 0L && input.position == lastSnappedPos) {
            lastSnappedPos = -1L
        }
        lastReadPos = input.position
        return delegate.read(input, seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) {
        if (lastSnappedPos >= 0L && position == lastSnappedPos) {
            lastSnappedPos = -1L
            needsClusterResync = false
            delegate.seek(position, timeUs)
            return
        }
        if (usingFallbackSeekMap && timeUs > 0L && position > firstClusterOffset + 64L) {
            pendingSeekTimeUs = timeUs
            scanStartPos = position
            needsClusterResync = true
        } else {
            needsClusterResync = false
        }
        delegate.seek(position, timeUs)
    }

    override fun release() = delegate.release()

    /**
     * Reads forward in chunks starting at [input.position] to find a real Matroska Cluster:
     *   0x1F 0x43 0xB6 0x75  +  valid EBML VINT size  +  known first child element ID.
     * Note: returns the absolute byte offset of 0x1F (does NOT touch delegate state).
     */
    private fun findNextClusterOffset(input: ExtractorInput): Long {
        var scanned = 0
        val overlap = 32
        var carry = 0
        var chunkStartPos = input.position

        while (scanned < MAX_SCAN_BYTES) {
            val toRead = min(SCAN_CHUNK_BYTES - carry, MAX_SCAN_BYTES - scanned)
            if (toRead <= 0) break
            val read = input.read(scanBuf, carry, toRead)
            if (read <= 0) break
            val validLen = carry + read

            val limit = validLen - 16
            var i = 0
            while (i < limit) {
                if (scanBuf[i] == 0x1F.toByte() &&
                    scanBuf[i + 1] == 0x43.toByte() &&
                    scanBuf[i + 2] == 0xB6.toByte() &&
                    scanBuf[i + 3] == 0x75.toByte() &&
                    looksLikeValidClusterHeader(scanBuf, i + 4, validLen)
                ) {
                    return chunkStartPos + i
                }
                i++
            }

            // Retain trailing bytes so a Cluster marker split across chunks is still detected.
            val keep = min(overlap, validLen)
            System.arraycopy(scanBuf, validLen - keep, scanBuf, 0, keep)
            chunkStartPos += (validLen - keep)
            carry = keep
            scanned += read
        }
        return -1L
    }

    private fun looksLikeValidClusterHeader(buf: ByteArray, offset: Int, len: Int): Boolean {
        if (offset >= len) return false
        val first = buf[offset].toInt() and 0xFF
        if (first == 0) return false
        // Determine EBML VINT length (1..8 bytes) for Cluster element size.
        val vintLen = Integer.numberOfLeadingZeros(first) - 23
        if (vintLen !in 1..8) return false
        val childPos = offset + vintLen
        if (childPos >= len) return false
        // First child inside a valid Matroska Cluster is almost always:
        // 0xE7 (Timestamp), 0xA7 (Position), 0xAB (PrevSize), 0xA3 (SimpleBlock), 0xA0 (BlockGroup).
        val childId = buf[childPos].toInt() and 0xFF
        return childId == 0xE7 || childId == 0xA7 || childId == 0xAB || childId == 0xA3 || childId == 0xA0
    }

    private class ClusterEstimateSeekMap(
        private val durationUs: Long,
        private val firstClusterOffset: Long,
        private val totalBytes: Long
    ) : SeekMap {
        override fun isSeekable(): Boolean = true
        override fun getDurationUs(): Long = durationUs
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val clampedTime = timeUs.coerceIn(0L, durationUs)
            if (clampedTime == 0L || durationUs <= 0L) {
                return SeekMap.SeekPoints(SeekPoint(0L, 0L))
            }
            val dataRange = max(1L, totalBytes - firstClusterOffset)
            val estPos = (firstClusterOffset + ((clampedTime.toDouble() / durationUs.toDouble()) * dataRange).toLong())
                .coerceIn(firstClusterOffset, max(firstClusterOffset, totalBytes - 64L * 1024L))
            return SeekMap.SeekPoints(SeekPoint(clampedTime, estPos))
        }
    }

    companion object {
        private const val TAG = "TVStreamer"
        private const val SCAN_CHUNK_BYTES = 64 * 1024
        private const val MAX_SCAN_BYTES = 8 * 1024 * 1024
    }
}
