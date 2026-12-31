package com.jarvis.voice.mobile.glasses.nav

/*
 * Modello della navigazione sulla lente (DESIGN-navigazione.md, 1.2 e 1.3). INTERFACCIA FISSATA:
 * la usano in parallelo il motore (GoogleNavEngine), il disegno (NavMapRenderer, MapTileSource) e
 * la lente (GlassesLink, LensArbiter). Niente tipi del Navigation SDK qui: il disegno e i test JVM
 * non devono dipendere dall'SDK, e la traduzione da NavInfo/StepInfo sta solo nel motore.
 *
 * Regola sulle coordinate (PhoneGeo, LiveGeo, CORREZIONI-14-12.md): MAI nei log. I tipi che le
 * contengono ([GeoPoint], [NavFix], [NavRoute], [NavDestination.Coordinates]) hanno un toString
 * che le nasconde, così un "$state" in un Log.i non le scrive per sbaglio. Nei log solo distanze,
 * età e precisione.
 */

/** Punto geografico in gradi WGS84. toString senza coordinate. */
data class GeoPoint(val lat: Double, val lng: Double) {
    override fun toString(): String = "GeoPoint(***)"
}

/** Modo di viaggio. In Italia il Navigation SDK non ha le due ruote (DESIGN 1.2). */
enum class NavTravelMode { DRIVING, WALKING, CYCLING }

/** Dove andare: coordinate (preferiti) oppure place id di Places API New (l'SDK sceglie ingresso e lato). */
sealed interface NavDestination {
    /** Nome da mostrare e da dire ("casa", "Duomo di Milano"). Mai coordinate. */
    val label: String

    /** Preferito a coordinate: `Waypoint.builder().setLatLng(...)`. */
    data class Coordinates(val point: GeoPoint, override val label: String) : NavDestination {
        override fun toString(): String = "Coordinates(***)"
    }

    /** Risultato di Places: `Waypoint.builder().setPlaceIdString(placeId)`. */
    data class Place(val placeId: String, override val label: String) : NavDestination {
        override fun toString(): String = "Place(***)"
    }
}

/**
 * Navigazione simulata per le prove a tavolino (P1): il motore mette la posizione in [origin], chiede
 * il percorso verso [destination] e lo percorre col simulatore dell'SDK
 * (`simulateLocationsAlongExistingRoute`) a [speedMultiplier] volte la velocità normale.
 */
data class NavSimulation(
    val destination: NavDestination,
    val travelMode: NavTravelMode,
    val origin: GeoPoint,
    val speedMultiplier: Float = 1f,
) {
    override fun toString(): String =
        "NavSimulation(destination=$destination, travelMode=$travelMode, speedMultiplier=$speedMultiplier)"
}

/**
 * I 66 valori di `com.google.android.libraries.mapsplatform.turnbyturn.model.Maneuver` del
 * Navigation SDK 7.9.1, con lo stesso numero ([sdk]): letti con javap dall'AAR, non dalla doc.
 * Il motore traduce con [fromSdk]; ManeuverGlyphs disegna da qui.
 */
enum class NavManeuver(val sdk: Int) {
    UNKNOWN(0),
    DEPART(1),
    DESTINATION(2),
    DESTINATION_LEFT(3),
    DESTINATION_RIGHT(4),
    STRAIGHT(5),
    TURN_LEFT(6),
    TURN_RIGHT(7),
    TURN_KEEP_LEFT(8),
    TURN_KEEP_RIGHT(9),
    TURN_SLIGHT_LEFT(10),
    TURN_SLIGHT_RIGHT(11),
    TURN_SHARP_LEFT(12),
    TURN_SHARP_RIGHT(13),
    TURN_U_TURN_CLOCKWISE(14),
    TURN_U_TURN_COUNTERCLOCKWISE(15),
    MERGE_UNSPECIFIED(16),
    MERGE_LEFT(17),
    MERGE_RIGHT(18),
    FORK_LEFT(19),
    FORK_RIGHT(20),
    ON_RAMP_UNSPECIFIED(21),
    ON_RAMP_LEFT(22),
    ON_RAMP_RIGHT(23),
    ON_RAMP_KEEP_LEFT(24),
    ON_RAMP_KEEP_RIGHT(25),
    ON_RAMP_SLIGHT_LEFT(26),
    ON_RAMP_SLIGHT_RIGHT(27),
    ON_RAMP_SHARP_LEFT(28),
    ON_RAMP_SHARP_RIGHT(29),
    ON_RAMP_U_TURN_CLOCKWISE(30),
    ON_RAMP_U_TURN_COUNTERCLOCKWISE(31),
    OFF_RAMP_UNSPECIFIED(32),
    OFF_RAMP_LEFT(33),
    OFF_RAMP_RIGHT(34),
    OFF_RAMP_KEEP_LEFT(35),
    OFF_RAMP_KEEP_RIGHT(36),
    OFF_RAMP_SLIGHT_LEFT(37),
    OFF_RAMP_SLIGHT_RIGHT(38),
    OFF_RAMP_SHARP_LEFT(39),
    OFF_RAMP_SHARP_RIGHT(40),
    OFF_RAMP_U_TURN_CLOCKWISE(41),
    OFF_RAMP_U_TURN_COUNTERCLOCKWISE(42),
    ROUNDABOUT_CLOCKWISE(43),
    ROUNDABOUT_COUNTERCLOCKWISE(44),
    ROUNDABOUT_STRAIGHT_CLOCKWISE(45),
    ROUNDABOUT_STRAIGHT_COUNTERCLOCKWISE(46),
    ROUNDABOUT_LEFT_CLOCKWISE(47),
    ROUNDABOUT_LEFT_COUNTERCLOCKWISE(48),
    ROUNDABOUT_RIGHT_CLOCKWISE(49),
    ROUNDABOUT_RIGHT_COUNTERCLOCKWISE(50),
    ROUNDABOUT_SLIGHT_LEFT_CLOCKWISE(51),
    ROUNDABOUT_SLIGHT_LEFT_COUNTERCLOCKWISE(52),
    ROUNDABOUT_SLIGHT_RIGHT_CLOCKWISE(53),
    ROUNDABOUT_SLIGHT_RIGHT_COUNTERCLOCKWISE(54),
    ROUNDABOUT_SHARP_LEFT_CLOCKWISE(55),
    ROUNDABOUT_SHARP_LEFT_COUNTERCLOCKWISE(56),
    ROUNDABOUT_SHARP_RIGHT_CLOCKWISE(57),
    ROUNDABOUT_SHARP_RIGHT_COUNTERCLOCKWISE(58),
    ROUNDABOUT_U_TURN_CLOCKWISE(59),
    ROUNDABOUT_U_TURN_COUNTERCLOCKWISE(60),
    ROUNDABOUT_EXIT_CLOCKWISE(61),
    ROUNDABOUT_EXIT_COUNTERCLOCKWISE(62),
    FERRY_BOAT(63),
    FERRY_TRAIN(64),
    NAME_CHANGE(65),
    ;

    /** Rotonda (43-62): il numero d'uscita è in [NavStep.roundaboutExit]. */
    val isRoundabout: Boolean get() = sdk in 43..62

    /** Verso orario (rotonde e inversioni): in Italia le rotonde sono antiorarie. */
    val isClockwise: Boolean get() = name.endsWith("_CLOCKWISE")

    companion object {
        private val BY_SDK = entries.associateBy { it.sdk }

        /** Valore dell'SDK; sconosciuto (versioni future) = [UNKNOWN]. */
        fun fromSdk(value: Int): NavManeuver = BY_SDK[value] ?: UNKNOWN
    }
}

/** `LaneDirection.LaneShape` del Navigation SDK 7.9.1, stesso numero ([sdk]). */
enum class NavLaneShape(val sdk: Int) {
    UNKNOWN(0),
    STRAIGHT(1),
    SLIGHT_LEFT(2),
    SLIGHT_RIGHT(3),
    NORMAL_LEFT(4),
    NORMAL_RIGHT(5),
    SHARP_LEFT(6),
    SHARP_RIGHT(7),
    U_TURN_LEFT(8),
    U_TURN_RIGHT(9),
    ;

    companion object {
        private val BY_SDK = entries.associateBy { it.sdk }
        fun fromSdk(value: Int): NavLaneShape = BY_SDK[value] ?: UNKNOWN
    }
}

/** Una direzione possibile di una corsia; [recommended] = corsia da prendere per la manovra. */
data class NavLaneDirection(val shape: NavLaneShape, val recommended: Boolean)

/** Una corsia, con le sue direzioni (da sinistra a destra come sulla strada). */
data class NavLane(val directions: List<NavLaneDirection>)

/** `DrivingSide` del Navigation SDK (0 NONE, 1 LEFT, 2 RIGHT). */
enum class NavDrivingSide(val sdk: Int) {
    NONE(0), LEFT(1), RIGHT(2);

    companion object {
        fun fromSdk(value: Int): NavDrivingSide = entries.firstOrNull { it.sdk == value } ?: NONE
    }
}

/**
 * Un passo del percorso (da `StepInfo`). Testi già in italiano (lingua del telefono). Le bitmap
 * dell'SDK (`getManeuverBitmap`, `getLanesBitmap`) NON passano di qui: le frecce le disegna
 * ManeuverGlyphs.
 */
data class NavStep(
    val maneuver: NavManeuver,
    /** `getFullRoadName()`, vuoto se manca. */
    val roadName: String = "",
    /** `getSimpleRoadName()`, per la banda in alto; vuoto se manca. */
    val simpleRoadName: String = "",
    /** `getFullInstructionText()`, per la panoramica e i messaggi a voce. */
    val instruction: String = "",
    /** Uscita della rotonda da prendere (`getRoundaboutTurnNumber()`), null fuori dalle rotonde. */
    val roundaboutExit: Int? = null,
    /** Numero dell'uscita autostradale (`getExitNumber()`), vuoto se manca. */
    val exitNumber: String = "",
    /** Corsie (`getLanes()`), vuote se l'SDK non le dà. */
    val lanes: List<NavLane> = emptyList(),
    /** Distanza dal passo precedente (`getDistanceFromPrevStepMeters()`). */
    val distanceFromPrevM: Int? = null,
    /** Lato di guida (rotonde e immissioni). */
    val drivingSide: NavDrivingSide = NavDrivingSide.RIGHT,
    /** `getStepNumber()`: identifica il passo, cambia a ogni manovra superata. */
    val stepNumber: Int? = null,
)

/**
 * Geometria del percorso per il disegno: [remaining] = da qui all'arrivo (`getRouteSegments`,
 * `getCurrentRouteSegment`), [traveled] = già percorso (`getTraveledRoute`), per la parte spenta.
 * [version] cresce a ogni `RouteChangedListener` e `TrafficUpdatedListener`: il disegno ricalcola
 * le sue proiezioni solo quando cambia. toString senza coordinate.
 */
data class NavRoute(
    val version: Int,
    val remaining: List<GeoPoint>,
    val traveled: List<GeoPoint> = emptyList(),
) {
    override fun toString(): String =
        "NavRoute(version=$version, remaining=${remaining.size} punti, traveled=${traveled.size} punti)"
}

/**
 * Posizione per il disegno: `RoadSnappedLocationProvider` durante la guida (agganciata alla strada,
 * con direzione). [atMs] = `SystemClock.elapsedRealtime()` del fix, per l'età ("GPS debole").
 * toString senza coordinate: si possono loggare solo età, precisione, velocità.
 */
data class NavFix(
    val point: GeoPoint,
    /** Direzione di marcia in gradi da nord (0-360), null se l'SDK non la dà. */
    val bearingDeg: Float? = null,
    /** Velocità in m/s, null se ignota. */
    val speedMps: Float? = null,
    /** Precisione orizzontale in metri, null se ignota. */
    val accuracyM: Float? = null,
    val atMs: Long,
    /** Agganciata alla strada (RoadSnappedLocationProvider) o grezza. */
    val snapped: Boolean = true,
) {
    override fun toString(): String =
        "NavFix(bearing=$bearingDeg, speed=$speedMps, accuracy=$accuracyM, atMs=$atMs, snapped=$snapped)"
}

/** Perché la navigazione non parte o si è fermata. */
enum class NavError {
    /** `maps_api_key` vuota nella build: la schermata dice "chiave mancante". */
    MISSING_KEY,
    /** Termini Google non accettati (`showTermsAndConditionsDialog` sul telefono). */
    TERMS_NOT_ACCEPTED,
    /** Errore di rete, anche `NETWORK_ERROR` al controllo dei termini (7.9.1): si riprova. */
    NETWORK,
    /** Chiave rifiutata (`NOT_AUTHORIZED`): restrizioni della chiave o certificato diverso. */
    NOT_AUTHORIZED,
    /** Permesso di posizione mancante. */
    LOCATION_PERMISSION,
    /** Percorso non trovato (`RouteStatus` diverso da OK). */
    NO_ROUTE,
    /** Nessun fix di posizione per partire. */
    NO_LOCATION,
    /** Altro errore dell'SDK. */
    SDK,
}

/**
 * Stato della navigazione, esposto da [NavEngine.state]. Tempi in `SystemClock.elapsedRealtime()`
 * salvo [Guiding.etaEpochMs].
 */
sealed interface NavState {

    /** Nessuna navigazione. */
    data object Idle : NavState

    /** Destinazione chiesta, percorso in calcolo. */
    data class Routing(
        val destinationLabel: String,
        val travelMode: NavTravelMode,
        val simulated: Boolean = false,
    ) : NavState

    /**
     * Guida in corso (`NavState.ENROUTE` o `REROUTING` del flusso turn-by-turn, circa 1 Hz).
     * [step] è null quando l'SDK non dà il passo corrente (fuori da ENROUTE).
     */
    data class Guiding(
        val destinationLabel: String,
        val travelMode: NavTravelMode,
        val simulated: Boolean = false,
        /** Manovra corrente: freccia, via, uscita della rotonda, corsie. */
        val step: NavStep?,
        /** `NavInfo.getDistanceToCurrentStepMeters()`: alla finestra di manovra e alla banda. */
        val distanceToStepM: Int?,
        /** `NavInfo.getTimeToCurrentStepSeconds()`: finestra di manovra a tempo (a piedi). */
        val timeToStepS: Int?,
        /** Manovra successiva (`getRemainingSteps()[0]`), per "poi a destra" sotto la banda. */
        val next: NavStep? = null,
        /** `getDistanceToFinalDestinationMeters()`. */
        val remainingDistanceM: Int?,
        /** `getTimeToFinalDestinationSeconds()`. */
        val remainingTimeS: Int?,
        /** Ora d'arrivo stimata in epoch ms (System.currentTimeMillis + remainingTimeS), per la banda. */
        val etaEpochMs: Long?,
        /** Ricalcolo in corso (`REROUTING`). */
        val rerouting: Boolean = false,
        /** Geometria per il disegno; null finché l'SDK non l'ha data. */
        val route: NavRoute? = null,
        /** Avvio della guida (FM dei primi 10 s). */
        val startedAtMs: Long,
        /** Ultimo ricalcolo concluso (FM dei 10 s dopo), null se mai. */
        val reroutedAtMs: Long? = null,
        /** Quando è arrivato l'ultimo NavInfo (buchi di M5). */
        val updatedAtMs: Long,
    ) : NavState

    /** Arrivati (`ArrivalListener`): card "Sei arrivato" per 8 s, poi il motore torna [Idle]. */
    data class Arrived(val destinationLabel: String, val atMs: Long) : NavState

    /** Non parte o si è fermata per un errore. [message] in italiano, da mostrare così. */
    data class Error(val error: NavError, val message: String) : NavState
}
