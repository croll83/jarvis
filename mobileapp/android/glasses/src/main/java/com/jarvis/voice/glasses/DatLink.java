package com.jarvis.voice.glasses;

import com.meta.wearable.acdc.sdk.api.LeaseState;
import com.meta.wearable.acdc.sdk.api.LinkState;
import com.meta.wearable.acdc.sdk.api.LinkedDevice;
import com.meta.wearable.acdc.sdk.api.Subscription;
import com.meta.wearable.dat.core.Wearables;
import com.meta.wearable.dat.core.internal.device.DeviceManager;
import com.meta.wearable.dat.core.types.DeviceIdentifier;

import kotlin.Unit;

/**
 * Collegamento radio con gli occhiali, dall'interno del DAT 1.1.1 (DESIGN-navigazione.md, sezione 9).
 * API INTERNA del DAT, letta con javap: può sparire o cambiare a ogni versione, per questo ogni
 * chiamata è protetta e chi la usa ([GlassesLinkBoost]) tratta null o false come "non disponibile".
 *
 * Perché Java: il gestore dei dispositivi del DAT si prende con un metodo dal nome alterato
 * ({@code getDeviceManager$fbandroid_java_com_meta_wearable_dat_core_core}), visibile da Java ma
 * non da Kotlin. Le classi restano in release per le regole del DAT ({@code -keep class
 * com.meta.wearable.** { *; }}).
 *
 * Cosa sappiamo dal bytecode: il collegamento ha tre livelli (LOW = BLE, MEDIUM = Bluetooth
 * classico, HIGH = Wi-Fi Direct). La sessione chiede solo LOW, la lente niente, la fotocamera
 * MEDIUM ({@code CapabilityConnectivityManager(1, "StreamImpl.medium")}, che chiama
 * {@code createLinkLease(1, 1, callback)}). Qui si fa la stessa richiesta della fotocamera.
 */
public final class DatLink {

    private DatLink() {
    }

    /** Livello del collegamento con gli occhiali [id] (LOW, MEDIUM, HIGH, ...), null se non si sa. */
    public static String state(String id) {
        try {
            LinkedDevice d = device(id);
            if (d == null) return null;
            LinkState s = d.getState();
            return s == null ? null : s.name();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Chiede il collegamento a livello [target] (0 LOW, 1 MEDIUM, 2 HIGH) finché la richiesta
     * resta aperta. [onState] riceve ACTIVE o TERMINATED. null = non riuscito (API cambiata,
     * occhiali non trovati): chi chiama va avanti senza.
     */
    public static Subscription lease(String id, int target, final LeaseListener onState) {
        try {
            LinkedDevice d = device(id);
            if (d == null) return null;
            return d.createLinkLease(target, 1, (LeaseState s) -> {
                try {
                    if (onState != null) onState.onLease(s == null ? null : s.name());
                } catch (Throwable ignored) {
                    // il callback è nostro: un suo errore non deve risalire nel DAT
                }
                return Unit.INSTANCE;
            });
        } catch (Throwable t) {
            return null;
        }
    }

    /** Chiude una richiesta di [lease]. Mai un errore verso chi chiama. */
    public static void release(Subscription s) {
        if (s == null) return;
        try {
            s.dispose();
        } catch (Throwable ignored) {
            // già chiusa o DAT smontato
        }
    }

    /** Stato della richiesta del collegamento. */
    public interface LeaseListener {
        void onLease(String state);
    }

    private static LinkedDevice device(String id) {
        if (id == null || id.isEmpty()) return null;
        DeviceManager m = Wearables.INSTANCE.getDeviceManager$fbandroid_java_com_meta_wearable_dat_core_core();
        if (m == null) return null;
        return m.getLinkedDevice(new DeviceIdentifier(id));
    }
}
