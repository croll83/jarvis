package com.jarvis.voice.glasses

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fotogrammi dello stream (I420), dimensioni della foto per l'hub, scelta dell'immagine. */
class CameraFramesTest {

    @Test fun layout_tightForTheMeasuredSizes() {
        // T4/T5: LOW, MEDIUM, HIGH sempre senza margini
        assertEquals(360 to 640, CameraFrames.guessLayout(360, 640, 345_600))
        assertEquals(504 to 896, CameraFrames.guessLayout(504, 896, 677_376))
        assertEquals(720 to 1280, CameraFrames.guessLayout(720, 1280, 1_382_400))
        // con margini: stride allineato a 512
        assertEquals(512 to 896, CameraFrames.guessLayout(504, 896, 512 * 896 * 3 / 2))
        assertNull(CameraFrames.guessLayout(504, 896, 123))
    }

    @Test fun i420ToNv21_interleavesVThenU() {
        // 4x2: Y 8 byte, U 2, V 2
        val y = ByteArray(8) { it.toByte() }
        val u = byteArrayOf(100, 101)
        val v = byteArrayOf(50, 51)
        val nv21 = CameraFrames.i420ToNv21(y + u + v, 4, 2)!!
        assertArrayEquals(y + byteArrayOf(50, 100, 51, 101), nv21)
    }

    @Test fun i420ToNv21_dropsRowPadding() {
        // 2x2 con stride 4 e slice 2: righe Y di 4 byte, crominanza con passo 2
        val src = byteArrayOf(1, 2, 0, 0, 3, 4, 0, 0, /* U */ 9, 0, /* V */ 7, 0)
        val nv21 = CameraFrames.i420ToNv21(src, 2, 2, stride = 4, slice = 2)!!
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 7, 9), nv21)
        assertNull(CameraFrames.i420ToNv21(ByteArray(5), 2, 2, stride = 4, slice = 2))
    }

    @Test fun scaledSize_longSideAt1024_neverUpscales() {
        // capturePhoto: HEIC 1440x1080 (T4)
        assertEquals(1024 to 768, CameraFrames.scaledSize(1440, 1080))
        assertEquals(768 to 1024, CameraFrames.scaledSize(1080, 1440))
        assertEquals(504 to 896, CameraFrames.scaledSize(504, 896))
    }

    @Test fun source_detailPhotoOnlyRightAfterTheCaptureButton() {
        assertEquals(CameraFrames.Source.STREAM, CameraFrames.source(null))
        assertEquals(CameraFrames.Source.DETAIL, CameraFrames.source(0))
        assertEquals(CameraFrames.Source.DETAIL, CameraFrames.source(CameraFrames.DETAIL_TTL_MS - 1))
        assertEquals(CameraFrames.Source.STREAM, CameraFrames.source(CameraFrames.DETAIL_TTL_MS))
    }

    @Test fun unavailableReason_explainsWhyVideoIsOff() {
        assertNull(CameraFrames.unavailableReason(true, Registration.REGISTERED, CameraPermission.GRANTED))
        assertTrue(CameraFrames.unavailableReason(false, Registration.REGISTERED, CameraPermission.GRANTED)!!.contains("impostazioni"))
        assertTrue(CameraFrames.unavailableReason(true, Registration.AVAILABLE, CameraPermission.GRANTED)!!.contains("non registrata"))
        assertTrue(CameraFrames.unavailableReason(true, Registration.REGISTERED, CameraPermission.DENIED)!!.contains("negato"))
        assertTrue(CameraFrames.unavailableReason(true, Registration.REGISTERED, CameraPermission.UNKNOWN)!!.contains("non letto"))
    }

    // ── fotocamera pronta (DESIGN-fase3-4.md 2.1) ───────────────────────────

    @Test fun source_detailThenLatestThenStream() {
        assertEquals(CameraFrames.Source.DETAIL, CameraFrames.source(1_000, 100))
        assertEquals(CameraFrames.Source.LATEST, CameraFrames.source(null, 0))
        assertEquals(CameraFrames.Source.LATEST, CameraFrames.source(CameraFrames.DETAIL_TTL_MS, CameraFrames.LATEST_MAX_AGE_MS))
        assertEquals(CameraFrames.Source.STREAM, CameraFrames.source(null, CameraFrames.LATEST_MAX_AGE_MS + 1))
        assertEquals(CameraFrames.Source.STREAM, CameraFrames.source(null, null))
        assertEquals("latest", CameraFrames.Source.LATEST.wire)
        assertEquals("detail", CameraFrames.Source.DETAIL.wire)
        assertEquals("stream", CameraFrames.Source.STREAM.wire)
    }

    @Test fun budget_isTheMinOfHubAndAppCap() {
        assertEquals(9_000L, CameraFrames.effectiveBudget(null))
        assertEquals(9_000L, CameraFrames.effectiveBudget(0))
        assertEquals(9_000L, CameraFrames.effectiveBudget(20_000))
        assertEquals(4_000L, CameraFrames.effectiveBudget(4_000))
        assertEquals(listOf(2, 7, 15), CameraFrames.HOLD_FPS)
    }

    @Test fun sampleSize_powerOfTwo_rejectsHugeSources() {
        assertEquals(1, CameraFrames.sampleSize(320, 200, 320, 4096))
        assertEquals(1, CameraFrames.sampleSize(500, 300, 320, 4096))
        assertEquals(2, CameraFrames.sampleSize(640, 480, 320, 4096))
        assertEquals(8, CameraFrames.sampleSize(4096, 4096, 320, 4096))
        assertEquals(null, CameraFrames.sampleSize(10_000, 10_000, 320, 4096))
        assertEquals(null, CameraFrames.sampleSize(0, 100, 320, 4096))
        assertEquals(null, CameraFrames.sampleSize(-1, -1, 320, 4096))
    }
}
