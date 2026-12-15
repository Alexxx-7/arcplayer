package com.aeswox.arcplayer

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExoFallbackPolicyTest {

    @Test
    fun hasOnlyUnsupportedVideoTracks_returnsTrueOnlyWhenAllVideoTracksUnsupported() {
        assertTrue(
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(
                listOf(C.FORMAT_UNSUPPORTED_SUBTYPE)
            )
        )
        assertTrue(
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(
                listOf(C.FORMAT_UNSUPPORTED_TYPE)
            )
        )
        assertTrue(
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(
                listOf(C.FORMAT_EXCEEDS_CAPABILITIES)
            )
        )
    }

    @Test
    fun hasOnlyUnsupportedVideoTracks_returnsFalseForEmptyHandledOrMixed() {
        assertFalse(ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(emptyList()))
        assertFalse(
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(
                listOf(C.FORMAT_HANDLED)
            )
        )
        assertFalse(
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(
                listOf(C.FORMAT_UNSUPPORTED_SUBTYPE, C.FORMAT_HANDLED)
            )
        )
        assertFalse(
            ExoFallbackPolicy.hasOnlyUnsupportedVideoTracks(
                listOf(C.FORMAT_UNSUPPORTED_DRM)
            )
        )
    }

    @Test
    fun isStrictUnsupportedError_returnsTrueOnlyForDecoderAndWholeFileUnsupportedContainer() {
        assertTrue(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = false
            )
        )
        assertTrue(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true
            )
        )
        assertTrue(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true
            )
        )
        assertTrue(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true
            )
        )
    }

    @Test
    fun isStrictUnsupportedError_returnsFalseAfterFirstFrameOrOnSparseOrIoErrors() {
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = false
            )
        )
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                hasPaintedFirstFrame = true,
                isWholeFileOnDisk = true
            )
        )
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true
            )
        )
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = false
            )
        )
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true
            )
        )
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true
            )
        )
        assertTrue(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                hasPaintedFirstFrame = false,
                isWholeFileOnDisk = true,
                isDav1dDecoderError = true
            )
        )
        assertFalse(
            ExoFallbackPolicy.isStrictUnsupportedError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                hasPaintedFirstFrame = true,
                isWholeFileOnDisk = true,
                isDav1dDecoderError = true
            )
        )
    }

    @Test
    fun shouldPreferInProcessDav1d_returnsTrueForSoftwareOnlyAv1WhenDav1dAvailable() {
        assertTrue(
            ExoAv1RoutingPolicy.shouldPreferInProcessDav1d(
                dav1dAvailable = true,
                av1DecoderHardwareFlags = listOf(false, false)
            )
        )
        assertTrue(
            ExoAv1RoutingPolicy.shouldPreferInProcessDav1d(
                dav1dAvailable = true,
                av1DecoderHardwareFlags = emptyList()
            )
        )
    }

    @Test
    fun shouldPreferInProcessDav1d_returnsFalseWhenHardwareAv1ExistsOrDav1dUnavailable() {
        assertFalse(
            ExoAv1RoutingPolicy.shouldPreferInProcessDav1d(
                dav1dAvailable = true,
                av1DecoderHardwareFlags = listOf(true)
            )
        )
        assertFalse(
            ExoAv1RoutingPolicy.shouldPreferInProcessDav1d(
                dav1dAvailable = true,
                av1DecoderHardwareFlags = listOf(false, true)
            )
        )
        assertFalse(
            ExoAv1RoutingPolicy.shouldPreferInProcessDav1d(
                dav1dAvailable = false,
                av1DecoderHardwareFlags = listOf(false)
            )
        )
    }
}
