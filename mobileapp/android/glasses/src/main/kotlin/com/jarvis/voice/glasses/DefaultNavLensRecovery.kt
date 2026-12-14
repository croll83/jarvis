package com.jarvis.voice.glasses

/**
 * [NavLensRecovery] con la regola comune della sezione 2 di DESIGN-navigazione.md (compito 8 di N0).
 *
 * SEGNAPOSTO della base: non chiede mai di riaprire. Lo riempie l'agente della lente.
 */
class DefaultNavLensRecovery : NavLensRecovery {

    override fun onLensLost(nowMs: Long, cause: LensLossCause) = Unit

    override fun onLensShown(nowMs: Long) = Unit

    override fun onResumeRequested(nowMs: Long) = Unit

    override fun onHideRequested(nowMs: Long) = Unit

    override fun next(input: NavRecoveryInput): NavRecoveryAction = NavRecoveryAction.None

    override fun reset() = Unit
}
