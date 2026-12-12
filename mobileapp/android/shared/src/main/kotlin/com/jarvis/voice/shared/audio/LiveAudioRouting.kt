package com.jarvis.voice.shared.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * MODE_IN_COMMUNICATION per la durata di una sessione live (ingaggia l'AEC di piattaforma),
 * con ripristino del modo precedente all'uscita. Richiede MODIFY_AUDIO_SETTINGS.
 *
 * In MODE_IN_COMMUNICATION Android manda la voce alla capsula auricolare: se è quella la
 * destinazione, forziamo lo speaker integrato (vivavoce). Cuffie/BT restano come sono.
 *
 * [route] = [Route.BLUETOOTH_SCO]: preferenza per il Bluetooth HFP (occhiali Meta), vedi sotto.
 * [route] = [Route.PHONE_SPEAKER]: sempre il vivavoce del telefono (occhiali con HFP spento).
 * Default [Route.DEFAULT]: comportamento di sempre.
 */
class LiveAudioRouting(context: Context, private val route: Route = Route.DEFAULT) {

    /** Destinazione preferita della voce in sessione live. */
    enum class Route {
        /** Come sempre: vivavoce se Android sceglierebbe la capsula, il resto invariato. */
        DEFAULT,

        /**
         * Dispositivo Bluetooth SCO (HFP, es. occhiali Meta) come communication device, se c'è;
         * altrimenti come [DEFAULT].
         *
         * TODO(fase 0 DAT, DAT-FASE0.md T3/T5): HOOK NON TARATO, spento di default. Da decidere
         * con gli occhiali veri:
         *  - se la sessione DAT del Display sopravvive a setCommunicationDevice (#210, firmware
         *    130); altrimenti ripiego BluetoothHeadset.startVoiceRecognition() (route VOICE_REC
         *    della lab);
         *  - attesa che la rotta si stabilizzi prima di aprire lo stream video;
         *  - playback fissato su SCO (AudioTrack.setPreferredDevice + USAGE_VOICE_COMMUNICATION),
         *    senza il quale l'audio può non uscire dagli occhiali.
         * Mai startBluetoothSco(): la rinegoziazione SCO fa chiudere la sessione agli occhiali.
         */
        BLUETOOTH_SCO,

        /**
         * Sempre lo speaker integrato, anche se Android ha già scelto un dispositivo SCO (con il
         * profilo "Chiamate" attivo, gli occhiali Meta lo diventano da soli in MODE_IN_COMMUNICATION).
         * È la rotta degli occhiali con l'hook HFP spento: voce e microfono restano sul telefono.
         * TODO(fase 0 DAT, DAT-FASE0.md T3): verificare con gli occhiali veri che basti a tenere
         * l'audio sul telefono e che non disturbi la sessione della lente.
         */
        PHONE_SPEAKER,
    }

    private val tag = "LiveAudioRouting"
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var prevMode: Int? = null
    private var prevSpeakerphone: Boolean? = null
    private var commDeviceSet = false

    fun enter() {
        if (prevMode != null) return
        prevMode = am.mode
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            .onFailure { Log.w(tag, "setMode: ${it.message}") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (route == Route.BLUETOOTH_SCO && enterSco()) return
            val cur = am.communicationDevice
            if (cur == null || cur.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                (route == Route.PHONE_SPEAKER && cur.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            ) {
                am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { commDeviceSet = runCatching { am.setCommunicationDevice(it) }.getOrDefault(false) }
            }
        } else {
            @Suppress("DEPRECATION")
            if (route == Route.PHONE_SPEAKER || (!am.isWiredHeadsetOn && !am.isBluetoothScoOn)) {
                prevSpeakerphone = am.isSpeakerphoneOn
                am.isSpeakerphoneOn = true
            }
        }
    }

    /** [Route.BLUETOOTH_SCO]: true = communication device impostato sul primo SCO disponibile. */
    private fun enterSco(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val sco = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        if (sco == null) {
            Log.w(tag, "nessun dispositivo SCO disponibile: rotta di default")
            return false
        }
        commDeviceSet = runCatching { am.setCommunicationDevice(sco) }.getOrDefault(false)
        Log.i(tag, "communication device SCO ${sco.productName}: $commDeviceSet")
        return commDeviceSet
    }

    fun exit() {
        val mode = prevMode ?: return
        if (commDeviceSet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.clearCommunicationDevice() }
        }
        commDeviceSet = false
        @Suppress("DEPRECATION")
        prevSpeakerphone?.let { am.isSpeakerphoneOn = it }
        prevSpeakerphone = null
        runCatching { am.mode = mode }
        prevMode = null
    }
}
