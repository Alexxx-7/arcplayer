package com.aeswox.arcplayer.stream

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import com.aeswox.arcplayer.cloud.MkvSeekIndex
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(UnstableApi::class)
class SequentialMkvExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `cluster seek map locates clusters inside cached prefix`() {
        val built = buildSyntheticMkv(
            timecodeScaleNs = 1_000_000L,
            clusterTimesMs = listOf(0L, 60_000L, 120_000L, 180_000L, 240_000L),
            clusterPayloadBytes = 64 * 1024,
        )
        val file = writeTempMkv(built.bytes + ByteArray(64 * 1024))
        val durationUs = 300_000_000L
        val readableBytes = built.bytes.size.toLong()

        val seekMap = ClusterScanningSeekMap(
            filePath = { file.absolutePath },
            durationUs = durationUs,
            readablePrefixBytes = { readableBytes },
        )

        assertTrue(seekMap.isSeekable)
        assertEquals(durationUs, seekMap.durationUs)

        val seek120 = seekMap.getSeekPoints(120_000_000L).first
        assertEquals(120_000_000L, seek120.timeUs)
        assertEquals(built.clusterOffsets[2], seek120.position)

        val seek180 = seekMap.getSeekPoints(180_000_000L).first
        assertEquals(180_000_000L, seek180.timeUs)
        assertEquals(built.clusterOffsets[3], seek180.position)
    }

    @Test
    fun `cluster seek map never reads past readable prefix into sparse tail`() {
        val built = buildSyntheticMkv(
            timecodeScaleNs = 500_000L,
            clusterTimesMs = listOf(0L, 60_000L, 120_000L, 180_000L, 240_000L),
            clusterPayloadBytes = 64 * 1024,
        )
        // Truncate readable prefix right after the 120s cluster ends; 180s and 240s are treated as uncached.
        val cachedEnd = built.clusterOffsets[3]
        val file = writeTempMkv(built.bytes)
        val durationUs = 300_000_000L

        val seekMap = ClusterScanningSeekMap(
            filePath = { file.absolutePath },
            durationUs = durationUs,
            readablePrefixBytes = { cachedEnd },
        )

        // Seeking to 240s must clamp strictly within [firstClusterOffset, cachedEnd].
        val clampedSeek = seekMap.getSeekPoints(240_000_000L).first
        assertTrue(
            "Expected position ${clampedSeek.position} < cachedEnd $cachedEnd",
            clampedSeek.position < cachedEnd,
        )
        assertTrue(
            "Expected timestamp ${clampedSeek.timeUs} <= 120s",
            clampedSeek.timeUs <= 120_000_000L,
        )
        assertEquals(built.clusterOffsets[2], clampedSeek.position)
    }

    @Test
    fun `cluster seek map skips large attachments past 256 KB to locate first cluster`() {
        val built = buildSyntheticMkv(
            timecodeScaleNs = 1_000_000L,
            clusterTimesMs = listOf(0L, 60_000L, 120_000L),
            clusterPayloadBytes = 64 * 1024,
            attachmentBytes = 512 * 1024,
        )
        val file = writeTempMkv(built.bytes)
        val durationUs = 180_000_000L

        val seekMap = ClusterScanningSeekMap(
            filePath = { file.absolutePath },
            durationUs = durationUs,
            readablePrefixBytes = { built.bytes.size.toLong() },
        )

        val seek0 = seekMap.getSeekPoints(0L).first
        assertEquals(0L, seek0.timeUs)
        assertEquals(built.clusterOffsets[0], seek0.position)

        val seek60 = seekMap.getSeekPoints(60_000_000L).first
        assertEquals(60_000_000L, seek60.timeUs)
        assertEquals(built.clusterOffsets[1], seek60.position)
    }

    @Test
    fun `cue table seek map binary searches exact cluster offsets`() {
        val cues = MkvSeekIndex.ElementBuilder().apply {
            container(0x1C53BB6BL) {
                listOf(0L to 5_000L, 60_000L to 120_000L, 180_000L to 360_000L).forEach { (ms, clusterRel) ->
                    container(0xBBL) {
                        uint(0xB3L, ms)
                        container(0xB7L) {
                            uint(0xF7L, 1L)
                            uint(0xF1L, clusterRel)
                        }
                    }
                }
            }
        }.toByteArray()
        val layout = MkvSeekIndex.Layout(segmentDataStart = 100L, cuesOffset = 0L, timecodeScaleNs = 1_000_000L)
        val table = MkvSeekIndex.readCueTable(cues, layout)!!
        val seekMap = CueTableSeekMap(durationUs = 240_000_000L, cueTable = table)

        assertTrue(seekMap.isSeekable)
        assertEquals(100L + 5_000L, seekMap.getSeekPoints(0L).first.position)
        val mid = seekMap.getSeekPoints(90_000_000L)
        assertEquals(60_000_000L, mid.first.timeUs)
        assertEquals(100L + 120_000L, mid.first.position)
        assertEquals(180_000_000L, mid.second.timeUs)
        assertEquals(100L + 360_000L, seekMap.getSeekPoints(220_000_000L).first.position)
    }

    @Test
    fun `complete source with chained seek head resolves cues and replaces unseekable seek map`() {
        val fileBytes = buildChainedSeekHeadMkv(
            clusterTimesMs = listOf(0L, 30_000L, 60_000L, 90_000L),
            clusterPayloadBytes = 8 * 1024,
        )
        val file = writeTempMkv(fileBytes)
        val resolved = RandomAccessFileSource(file.absolutePath).use { readCuesFromCompleteSource(it) }
        assertTrue(resolved != null && resolved.timesMs.size == 4)

        var emittedSeekMap: SeekMap? = null
        val wrapped = SequentialMkvExtractor(
            delegate = StubExtractor(durationUs = 120_000_000L, seekable = false),
            openSource = { RandomAccessFileSource(file.absolutePath) },
            isWholeFileOnDisk = { true },
            readablePrefixBytes = { Long.MAX_VALUE },
        )
        wrapped.init(StubExtractorOutput { emittedSeekMap = it })
        assertTrue(emittedSeekMap is CueTableSeekMap)
        assertTrue(emittedSeekMap!!.isSeekable)
        assertEquals(resolved!!.clusterBytes[2], emittedSeekMap!!.getSeekPoints(60_000_000L).first.position)

        // Already seekable SeekMaps must be preserved without touching disk.
        var passthroughMap: SeekMap? = null
        val passthroughWrapped = SequentialMkvExtractor(
            delegate = StubExtractor(durationUs = 120_000_000L, seekable = true),
            openSource = { null },
            isWholeFileOnDisk = { true },
            readablePrefixBytes = { Long.MAX_VALUE },
        )
        passthroughWrapped.init(StubExtractorOutput { passthroughMap = it })
        assertTrue(passthroughMap !is CueTableSeekMap && passthroughMap !is ClusterScanningSeekMap)
        assertTrue(passthroughMap!!.isSeekable)
    }

    private class StubExtractorOutput(private val onSeekMap: (SeekMap) -> Unit) : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput = error("unused")
        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) = onSeekMap(seekMap)
    }

    private class StubExtractor(
        private val durationUs: Long,
        private val seekable: Boolean,
    ) : Extractor {
        override fun sniff(input: ExtractorInput): Boolean = true
        override fun init(output: ExtractorOutput) {
            output.seekMap(
                if (seekable) object : SeekMap {
                    override fun isSeekable(): Boolean = true
                    override fun getDurationUs(): Long = durationUs
                    override fun getSeekPoints(timeUs: Long) = SeekMap.SeekPoints(SeekPoint(timeUs, 1234L))
                } else SeekMap.Unseekable(durationUs)
            )
        }
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = Extractor.RESULT_END_OF_INPUT
        override fun seek(position: Long, timeUs: Long) {}
        override fun release() {}
    }

    private fun buildChainedSeekHeadMkv(
        clusterTimesMs: List<Long>,
        clusterPayloadBytes: Int,
    ): ByteArray {
        val ebml = MkvSeekIndex.ElementBuilder().apply {
            container(0x1A45DFA3L) {
                uint(0x4286L, 1L)
                uint(0x42F7L, 1L)
            }
        }.toByteArray()
        val segmentHeader = byteArrayOf(
            0x18, 0x53, 0x80.toByte(), 0x67,
            0x01,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )
        val segmentDataStart = ebml.size.toLong() + segmentHeader.size.toLong()

        fun buildSeekHead(targetId: Long, relOffset: Long): ByteArray =
            MkvSeekIndex.ElementBuilder().apply {
                container(0x114D9B74L) {
                    container(0x4DBBL) {
                        raw(0x53ABL, byteArrayOf(
                            ((targetId shr 24) and 0xFF).toByte(),
                            ((targetId shr 16) and 0xFF).toByte(),
                            ((targetId shr 8) and 0xFF).toByte(),
                            (targetId and 0xFF).toByte(),
                        ))
                        uint(0x53ACL, relOffset, length = 4)
                    }
                }
            }.toByteArray()

        val info = MkvSeekIndex.ElementBuilder().apply {
            container(0x1549A966L) { uint(0x2AD7B1L, 1_000_000L) }
        }.toByteArray()
        val dummyPrimary = buildSeekHead(0x114D9B74L, 0L)
        val firstClusterRel = dummyPrimary.size.toLong() + info.size.toLong()

        val clusterBytesList = mutableListOf<Pair<Pair<Long, Long>, ByteArray>>()
        var relCursor = firstClusterRel
        val dummyBlock = ByteArray(clusterPayloadBytes) { 0x3C }
        clusterTimesMs.forEach { timeMs ->
            val bytes = MkvSeekIndex.ElementBuilder().apply {
                container(0x1F43B675L) {
                    uint(0xE7L, timeMs, length = 4)
                    raw(0xA3L, dummyBlock)
                }
            }.toByteArray()
            clusterBytesList += (timeMs to relCursor) to bytes
            relCursor += bytes.size.toLong()
        }

        val cuesRel = relCursor
        val cues = MkvSeekIndex.ElementBuilder().apply {
            container(0x1C53BB6BL) {
                clusterBytesList.forEach { (pair, _) ->
                    container(0xBBL) {
                        uint(0xB3L, pair.first)
                        container(0xB7L) {
                            uint(0xF7L, 1L)
                            uint(0xF1L, pair.second)
                        }
                    }
                }
            }
        }.toByteArray()
        val secondarySeekHeadRel = cuesRel + cues.size.toLong()
        val primarySeekHead = buildSeekHead(0x114D9B74L, secondarySeekHeadRel)
        val secondarySeekHead = buildSeekHead(0x1C53BB6BL, cuesRel)
        val segmentDataSize = secondarySeekHeadRel + secondarySeekHead.size.toLong()
        val sizedSegmentHeader = byteArrayOf(
            0x18, 0x53, 0x80.toByte(), 0x67,
            0x01,
            ((segmentDataSize shr 48) and 0xFF).toByte(),
            ((segmentDataSize shr 40) and 0xFF).toByte(),
            ((segmentDataSize shr 32) and 0xFF).toByte(),
            ((segmentDataSize shr 24) and 0xFF).toByte(),
            ((segmentDataSize shr 16) and 0xFF).toByte(),
            ((segmentDataSize shr 8) and 0xFF).toByte(),
            (segmentDataSize and 0xFF).toByte(),
        )

        val out = ByteArrayOutputStream()
        out.write(ebml)
        out.write(sizedSegmentHeader)
        assertEquals(segmentDataStart, out.size().toLong())
        out.write(primarySeekHead)
        out.write(info)
        clusterBytesList.forEach { (_, bytes) -> out.write(bytes) }
        out.write(cues)
        out.write(secondarySeekHead)
        return out.toByteArray()
    }

    private fun writeTempMkv(bytes: ByteArray): File =
        tempFolder.newFile("sample.mkv").apply { writeBytes(bytes) }

    private data class SyntheticMkv(
        val bytes: ByteArray,
        val clusterOffsets: List<Long>,
    )

    private fun buildSyntheticMkv(
        timecodeScaleNs: Long,
        clusterTimesMs: List<Long>,
        clusterPayloadBytes: Int,
        attachmentBytes: Int = 0,
    ): SyntheticMkv {
        val out = ByteArrayOutputStream()
        // Minimal EBML header (ID 0x1A45DFA3)
        val ebml = MkvSeekIndex.ElementBuilder().apply {
            container(0x1A45DFA3L) {
                uint(0x4286L, 1L)
                uint(0x42F7L, 1L)
            }
        }.toByteArray()
        out.write(ebml)

        // Segment header (ID 0x18538067 + unknown size 0x01FFFFFFFFFFFFFF)
        out.write(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67))
        out.write(
            byteArrayOf(
                0x01,
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            )
        )

        // Info element with TimecodeScale (0x2AD7B1)
        val info = MkvSeekIndex.ElementBuilder().apply {
            container(0x1549A966L) {
                uint(0x2AD7B1L, timecodeScaleNs)
            }
        }.toByteArray()
        out.write(info)

        if (attachmentBytes > 0) {
            val attachments = MkvSeekIndex.ElementBuilder().apply {
                raw(0x1941A469L, ByteArray(attachmentBytes) { 0x5A })
            }.toByteArray()
            out.write(attachments)
        }

        val clusterOffsets = mutableListOf<Long>()
        val scaleMsDivisor = (timecodeScaleNs / 1_000_000.0).coerceAtLeast(0.001)
        val dummyBlock = ByteArray(clusterPayloadBytes) { 0x2A }
        clusterTimesMs.forEach { timeMs ->
            clusterOffsets += out.size().toLong()
            val rawTicks = (timeMs / scaleMsDivisor).toLong()
            val cluster = MkvSeekIndex.ElementBuilder().apply {
                container(0x1F43B675L) {
                    uint(0xE7L, rawTicks, length = 4)
                    raw(0xA3L, dummyBlock)
                }
            }.toByteArray()
            out.write(cluster)
        }

        return SyntheticMkv(out.toByteArray(), clusterOffsets)
    }
}
