package com.jarvis.voice.glasses

import com.jarvis.voice.shared.hub.HubClient

/**
 * Fotocamera degli occhiali per lo `snapshot` dell'hub (tool `guarda`).
 *
 * TODO(fase 2 DAT, DAT-JARVIS.md 4.1 e 6): HOOK, non implementato. Finché [IMPLEMENTED] è false
 * il controller degli occhiali non collega nessun provider e l'hub riceve `error:"no_video"`;
 * l'offer non dichiara `video: true`. Da decidere con le misure di fase 0 (T4/T5):
 *  - fotogramma dallo stream (session.addCamera(StreamConfiguration), conversione YUV in JPEG:
 *    i420 o nv12 secondo la lab) oppure capturePhoto (Meta sconsiglia foto e lente insieme);
 *  - stream LOW preaperto per tutta la live o aperto a richiesta (8-14 s al primo fotogramma);
 *  - permesso CAMERA in Meta AI (GlassesSdk.cameraPermission) e stato termico SEVERE;
 *  - JPEG sotto HubClient.MAX_SNAPSHOT_BYTES (lato lungo circa 1024 px).
 */
object GlassesCamera {
    const val IMPLEMENTED = false

    /** Foto per l'hub; gira su un thread del HubClient e può bloccare. null = nessuna immagine. */
    @Suppress("UNUSED_PARAMETER")
    fun snapshot(fresh: Boolean): HubClient.Snapshot? = null
}
