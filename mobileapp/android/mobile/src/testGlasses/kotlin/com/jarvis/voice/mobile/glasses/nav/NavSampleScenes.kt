package com.jarvis.voice.mobile.glasses.nav

/**
 * Scene di prova per lo smoke test del compositore (NavMapComposerTest) e per il generatore delle
 * anteprime (`tools/nav-samples`, che compila anche questo file). Niente Android e niente AWT. Percorso
 * approssimato fra luoghi pubblici del centro di Milano (Duomo, Cordusio, via Dante, Castello):
 * nessuna coordinata di Marco.
 */
object NavSampleScenes {

    /** Duomo -> Cordusio -> via Dante -> Largo Cairoli -> Castello, a mano. */
    val ROUTE: List<GeoPoint> = listOf(
        GeoPoint(45.46415, 9.18960),
        GeoPoint(45.46480, 9.18830),
        GeoPoint(45.46545, 9.18700),
        GeoPoint(45.46615, 9.18575),
        GeoPoint(45.46690, 9.18450),
        GeoPoint(45.46765, 9.18325),
        GeoPoint(45.46830, 9.18205),
        GeoPoint(45.46905, 9.18060),
        GeoPoint(45.46980, 9.17960),
    )

    /** Momento fisso per gli ETA delle anteprime (14/12/2026 17:40 ora di Roma). */
    const val NOW_EPOCH_MS = 1_797_266_400_000L
    const val NOW_MS = 1_000_000L

    /** Posizione a [meters] dall'inizio del percorso, con la direzione del tratto. */
    fun along(meters: Double): Pair<GeoPoint, Double> = TileMath.pointAlong(ROUTE, 0, meters)!!

    fun fixAt(meters: Double, speedMps: Float, ageMs: Long = 300, accuracyM: Float = 5f): NavFix {
        val (p, b) = along(meters)
        return NavFix(p, b.toFloat(), speedMps, accuracyM, NOW_MS - ageMs)
    }

    fun route(atMeters: Double): NavRoute {
        val (p, _) = along(atMeters)
        val (i, _) = TileMath.locate(ROUTE, p)
        val traveled = ROUTE.subList(0, i + 1) + p
        val remaining = listOf(p) + ROUTE.subList(i + 1, ROUTE.size)
        return NavRoute(1, remaining, traveled)
    }

    fun guiding(
        atMeters: Double,
        step: NavStep?,
        distanceToStepM: Int?,
        next: NavStep? = null,
        rerouting: Boolean = false,
        mode: NavTravelMode = NavTravelMode.DRIVING,
        remainingM: Int = 2_400,
        remainingS: Int = 540,
    ) = NavState.Guiding(
        destinationLabel = "Castello Sforzesco",
        travelMode = mode,
        step = step,
        distanceToStepM = distanceToStepM,
        timeToStepS = distanceToStepM?.let { it / 8 },
        next = next,
        remainingDistanceM = remainingM,
        remainingTimeS = remainingS,
        etaEpochMs = NOW_EPOCH_MS + remainingS * 1000L,
        rerouting = rerouting,
        route = route(atMeters),
        startedAtMs = NOW_MS - 60_000,
        updatedAtMs = NOW_MS,
    )

    /**
     * Una scena: stato, posizione, modo e stile. Lo stile predefinito delle anteprime è quello
     * della lente dalla 0.7.1 per la 2D (strade x2,2); le scene "lente3d" hanno la vista 3D.
     */
    data class Scene(
        val name: String,
        val state: NavState,
        val fix: NavFix?,
        val mode: NavFrameMode,
        val style: NavMapStyle = NavMapStyle(view3d = false, roadGain = NavMapStyle.DEFAULT_GAIN),
    )

    /** Stile predefinito della lente dalla 0.7.1: 3D, strade x2,2. */
    val LENS_3D = NavMapStyle(view3d = true, roadGain = NavMapStyle.DEFAULT_GAIN)

    fun all(): List<Scene> {
        val turnRight = NavStep(NavManeuver.TURN_RIGHT, "Via Dante", "Via Dante", stepNumber = 3)
        val thenLeft = NavStep(NavManeuver.TURN_LEFT, "Via Giovanni Lanza", "Via Lanza", distanceFromPrevM = 90, stepNumber = 4)
        val lanes = listOf(
            NavLane(listOf(NavLaneDirection(NavLaneShape.NORMAL_LEFT, false))),
            NavLane(listOf(NavLaneDirection(NavLaneShape.STRAIGHT, true), NavLaneDirection(NavLaneShape.SLIGHT_LEFT, false))),
            NavLane(listOf(NavLaneDirection(NavLaneShape.STRAIGHT, true))),
            NavLane(listOf(NavLaneDirection(NavLaneShape.NORMAL_RIGHT, false))),
        )
        val roundabout = NavStep(
            NavManeuver.ROUNDABOUT_LEFT_COUNTERCLOCKWISE, "Piazzale Luigi Cadorna", "Piazzale Cadorna",
            roundaboutExit = 3, lanes = lanes, stepNumber = 5,
        )
        val offRamp = NavStep(NavManeuver.OFF_RAMP_RIGHT, "A4 Torino-Trieste", "A4", exitNumber = "12", stepNumber = 7)
        val slightLeft = NavStep(NavManeuver.TURN_SLIGHT_LEFT, "Via Mercanti", "Via Mercanti", stepNumber = 2)
        val farRight = NavStep(NavManeuver.TURN_RIGHT, "Corso Magenta", "Corso Magenta", stepNumber = 6)
        return listOf(
            Scene("01-full-svolta-destra-poi-sinistra", guiding(320.0, turnRight, 150, thenLeft), fixAt(320.0, 8f), NavFrameMode.FULL),
            Scene("02-full-rotonda-uscita-3-corsie", guiding(420.0, roundabout, 260), fixAt(420.0, 9f), NavFrameMode.FULL),
            Scene("03-full-manovra-vicina-freccia-sul-percorso", guiding(500.0, turnRight, 60), fixAt(500.0, 6f), NavFrameMode.FULL),
            Scene("04-full-veloce-uscita-rampa", guiding(250.0, offRamp, 1_800, remainingM = 23_400, remainingS = 1_260), fixAt(250.0, 31f), NavFrameMode.FULL),
            Scene("05-full-ricalcolo", guiding(300.0, null, null, rerouting = true), fixAt(300.0, 7f), NavFrameMode.FULL),
            Scene("06-full-gps-debole", guiding(300.0, turnRight, 340), fixAt(300.0, 7f, ageMs = 9_000), NavFrameMode.FULL),
            Scene("07-full-a-piedi", guiding(150.0, slightLeft, 40, mode = NavTravelMode.WALKING, remainingM = 900, remainingS = 720), fixAt(150.0, 1.3f), NavFrameMode.FULL),
            Scene("08-strip-svolta-destra-poi-sinistra", guiding(320.0, turnRight, 150, thenLeft), fixAt(320.0, 8f), NavFrameMode.STRIP),
            Scene("09-strip-rotonda", guiding(420.0, roundabout, 260), fixAt(420.0, 9f), NavFrameMode.STRIP),
            Scene("10-strip-ricalcolo", guiding(300.0, null, null, rerouting = true), fixAt(300.0, 7f), NavFrameMode.STRIP),
            Scene("11-full-calcolo", NavState.Routing("Castello Sforzesco", NavTravelMode.DRIVING), null, NavFrameMode.FULL),
            Scene("12-full-arrivato", NavState.Arrived("Castello Sforzesco", NOW_MS), null, NavFrameMode.FULL),
            Scene("13-full-errore", NavState.Error(NavError.MISSING_KEY, "Chiave mancante: navigazione non disponibile in questa build"), null, NavFrameMode.FULL),
            Scene("14-strip-calcolo", NavState.Routing("Castello Sforzesco", NavTravelMode.DRIVING), null, NavFrameMode.STRIP),
            Scene("15-strip-arrivato", NavState.Arrived("Castello Sforzesco", NOW_MS), null, NavFrameMode.STRIP),
            Scene("16-strip-errore", NavState.Error(NavError.NETWORK, "Rete assente: riprovo fra poco"), null, NavFrameMode.STRIP),
            // Dalla 0.7.1: la lente vera (mappa col tasto, 600x520) in 3D
            Scene("17-lente3d-svolta-destra-poi-sinistra", guiding(320.0, turnRight, 150, thenLeft), fixAt(320.0, 8f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("18-lente3d-rotonda-uscita-3-corsie", guiding(420.0, roundabout, 260), fixAt(420.0, 9f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("19-lente3d-manovra-vicina", guiding(500.0, turnRight, 60), fixAt(500.0, 6f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("20-lente3d-veloce-uscita-rampa", guiding(250.0, offRamp, 1_800, remainingM = 23_400, remainingS = 1_260), fixAt(250.0, 31f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("21-lente3d-a-piedi", guiding(150.0, slightLeft, 40, mode = NavTravelMode.WALKING, remainingM = 900, remainingS = 720), fixAt(150.0, 1.3f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("22-lente3d-ora", guiding(548.0, turnRight, 12), fixAt(548.0, 5f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("23-lente2d-svolta-destra-poi-sinistra", guiding(320.0, turnRight, 150, thenLeft), fixAt(320.0, 8f), NavFrameMode.FULL_BUTTON),
            Scene("24-lente3d-arrivato", NavState.Arrived("Castello Sforzesco", NOW_MS), null, NavFrameMode.FULL_BUTTON, LENS_3D),
            // Dal 15/12: mappa piccola dei tratti dritti (nei primi 300 px della 600x520, nero sotto), a coppie con la piena per i pesi
            Scene("25-banda3d-tratto-dritto", guiding(250.0, farRight, 1_200), fixAt(250.0, 12f), NavFrameMode.BAND_BUTTON, LENS_3D),
            Scene("26-lente3d-tratto-dritto", guiding(250.0, farRight, 1_200), fixAt(250.0, 12f), NavFrameMode.FULL_BUTTON, LENS_3D),
            Scene("27-banda3d-svolta-destra-poi-sinistra", guiding(320.0, turnRight, 150, thenLeft), fixAt(320.0, 8f), NavFrameMode.BAND_BUTTON, LENS_3D),
            Scene("28-banda3d-veloce-uscita-rampa", guiding(250.0, offRamp, 1_800, remainingM = 23_400, remainingS = 1_260), fixAt(250.0, 31f), NavFrameMode.BAND_BUTTON, LENS_3D),
            Scene("29-banda3d-a-piedi", guiding(150.0, slightLeft, 400, mode = NavTravelMode.WALKING, remainingM = 900, remainingS = 720), fixAt(150.0, 1.3f), NavFrameMode.BAND_BUTTON, LENS_3D),
            Scene("30-banda3d-rotonda-con-corsie", guiding(420.0, roundabout, 900), fixAt(420.0, 9f), NavFrameMode.BAND_BUTTON, LENS_3D),
            Scene("31-banda3d-gps-debole", guiding(300.0, turnRight, 900), fixAt(300.0, 7f, ageMs = 9_000), NavFrameMode.BAND_BUTTON, LENS_3D),
            Scene("32-banda2d-tratto-dritto", guiding(250.0, farRight, 1_200), fixAt(250.0, 12f), NavFrameMode.BAND_BUTTON),
        )
    }
}
