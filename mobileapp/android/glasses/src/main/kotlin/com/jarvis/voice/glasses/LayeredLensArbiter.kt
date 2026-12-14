package com.jarvis.voice.glasses

/**
 * [LensArbiter] a livelli (DESIGN-navigazione.md, 1.5; compito 8 di N0).
 *
 * SEGNAPOSTO della base: l'ordine di oggi (avviso, conferma, contenuto, stato) e, se c'è la
 * navigazione e nient'altro, il fotogramma pieno. Niente finestra di manovra né NAV_STRIP: li fa
 * l'agente della lente.
 */
class LayeredLensArbiter : LensArbiter {

    override fun decide(input: LensArbiterInput): LensArbiterDecision {
        input.alert?.let { return LensArbiterDecision(it, LensLayer.ALERT, maneuverWindow = false) }
        input.confirm?.let { return LensArbiterDecision(it, LensLayer.CONFIRM, maneuverWindow = false) }
        input.content?.let { return LensArbiterDecision(it, LensLayer.CONTENT, maneuverWindow = false) }
        input.live?.let { return LensArbiterDecision(it, LensLayer.LIVE, maneuverWindow = false) }
        input.nav?.full?.let { return LensArbiterDecision(it, LensLayer.NAV, maneuverWindow = false) }
        return LensArbiterDecision(null, LensLayer.NONE, maneuverWindow = false)
    }

    override fun reset() = Unit
}
