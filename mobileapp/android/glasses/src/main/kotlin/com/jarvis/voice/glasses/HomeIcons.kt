package com.jarvis.voice.glasses

/**
 * Icone del menu Casa: dal nome mdi di Home Assistant (senza "mdi:") al nome di un `IconName` del
 * DAT, l'unica cosa che i suoi pulsanti accettano. Le mdi vere vorrebbero una bitmap per riga, che
 * rallenta ogni swipe. Dove l'SDK non ha il disegno giusto si prende il più vicino.
 *
 * La tabella ha i nomi di base: di "floor-lamp-dual-outline" si provano anche "floor-lamp-dual",
 * "floor-lamp" e "floor", quindi le varianti (outline, off, numeri) non vanno elencate. Un nome
 * sconosciuto prende il ripiego per tipo di chi chiama.
 */
object HomeIcons {

    /** Icona per [mdi], o [fallback] se il nome è vuoto o sconosciuto. */
    fun of(mdi: String, fallback: String): String {
        var name = mdi
        while (name.isNotEmpty()) {
            BY_MDI[name]?.let { return it }
            name = name.substringBeforeLast('-', "")
        }
        return fallback
    }

    /** `IconName` del DAT e nomi mdi che ci finiscono. */
    val TABLE: Map<String, List<String>> = linkedMapOf(
        // luci e lampade
        "LIGHT_BULB" to "lightbulb lamp lamps ceiling-light chandelier coach-lamp desk-lamp floor-lamp globe-light light-flood-down light-flood-up light-recessed " +
            "light-switch dome-light outdoor-lamp post-lamp spotlight spotlight-beam string-lights track-light vanity-light wall-sconce led-strip " +
            "led-strip-variant led-on candle candelabra torch lava-lamp television-ambient-light",
        // alberi, giardino
        "TREE" to "tree pine-tree palm-tree forest flower flower-tulip leaf grass sprout cactus clover fence nature balcony greenhouse shovel " +
            "robot-mower mower-bag bird snowman gift barn",
        // fuoco, stufe, caldo
        "CAMPFIRE" to "fire campfire fireplace radiator heating-coil heat-wave heat-pump grill gas-burner hvac water-boiler",
        // letto
        "BED_SIDE" to "bed bunk-bed",
        // bagno, acqua, piscina, umidità
        "DROPPER" to "water shower shower-head bathtub toilet faucet fountain pool swim hot-tub waves watering-can sprinkler pipe pump cup-water " +
            "air-humidifier storage-tank propane-tank diving fish bottle-tonic-plus hand-wash",
        // cucina e cibo
        "FORK_KNIFE" to "silverware food pot pot-steam stove fridge microwave toaster toaster-oven countertop chef-hat table-chair " +
            "table-furniture dishwasher bowl",
        "PIZZA_SLICE" to "pizza",
        "COFFEE_CUP" to "coffee coffee-maker kettle tea sofa sofa-single seat",
        "COCKTAIL_GLASS" to "glass-cocktail glass-wine glass-mug bottle-wine beer liquor",
        // sole e luna
        "CIRCLE_8_RAYS_LARGE" to "weather-sunny weather-sunset white-balance-sunny sun-wireless brightness-5 brightness-6 brightness-7 beach umbrella-beach sunglasses bus-stop-covered",
        "CLOUD_CRESCENT_MOON" to "weather-night moon-full moon-new moon-waning-crescent moon-waxing-crescent sleep power-sleep",
        // casa, stanze, piani
        "HOUSE" to "home warehouse office-building door",
        "NINE_SQUARES_GRID" to "floor-plan view-grid view-dashboard apps dots-grid",
        // uscita e rientro
        "ARROW_RIGHT" to "home-export exit-run exit-to-app logout run walk location-exit arrow-right arrow-right-bold",
        "ARROW_U_LEFT" to "home-import location-enter login keyboard-return",
        // fine della cena, tutto a posto
        "CHECKMARK_CIRCLE" to "silverware-clean check check-circle check-all broom",
        // auto e box
        "CAR_FRONT_VIEW" to "car garage parking ev-station steering",
        "BIKE_SHARE" to "bike bicycle moped motorbike scooter",
        // scale
        "THREE_HORIZONTAL_LINES_STACKED_DESCENDING" to "stairs stairs-up stairs-down ladder escalator elevator",
        // vestiti
        "SHOPPING_BAG" to "hanger wardrobe tshirt-crew shoe-sneaker shoe-formal shopping bag-personal bag-suitcase dresser",
        // lavanderia, pulizia
        "TWO_ARROWS_CLOCKWISE" to "washing-machine tumble-dryer robot-vacuum robot-vacuum-variant iron refresh sync autorenew",
        "CONTAINER_WITH_LID" to "basket vacuum trash-can delete recycle archive package treasure-chest cupboard",
        // ufficio, studio
        "PENCIL_SQUARE" to "desk briefcase chair-rolling pencil notebook clipboard-text",
        "CODE" to "laptop monitor desktop-classic desktop-tower server server-network printer",
        "GRADUATION_CAP" to "bookshelf book book-open school library",
        // specchi, quadri, finestre
        "FOUR_CORNER_FRAME" to "mirror mirror-rectangle crop-square square image-frame window-closed window-open window-maximize wall projector-screen",
        "MOUNTAIN_SQUARE" to "image picture-in-picture-bottom-right panorama",
        "THREE_HORIZONTAL_LINES" to "blinds blinds-horizontal roller-shade window-shutter curtains awning",
        // temperatura, aria
        "CLOUD_DOT_FOUR_RAYS" to "thermometer thermostat home-thermometer weather-partly-cloudy sun-thermometer coolant-temperature",
        "CLOUD_HOOK_SWIRL" to "fan ceiling-fan air-conditioner air-filter air-purifier weather-windy snowflake hvac-off tailwind",
        "CLOUD" to "weather-cloudy weather-fog cloud weather",
        "CLOUD_FIVE_DASHES" to "weather-rainy weather-pouring weather-snowy",
        "CLOUD_LIGHTNING" to "weather-lightning flash lightning-bolt power-plug power-socket transmission-tower solar-power meter-electric",
        // allarme, lucchetti, varchi
        "BELL" to "bell alarm-light alarm-bell doorbell bullhorn smoke-detector",
        "PADLOCK_CLOSED" to "lock shield shield-home shield-lock security gate boom-gate key safe",
        "PADLOCK_OPEN" to "lock-open",
        // persone, bambini
        "PERSON" to "account human human-male human-female face-man face-woman",
        "THREE_PEOPLE_OVERLAPPING" to "account-group account-multiple human-male-female human-male-female-child family-tree party-popper",
        "SMILEY_CIRCLE" to "baby baby-carriage baby-face baby-bottle human-child human-baby-changing-table teddy-bear toy-brick emoticon cradle",
        // musica, tv, telecamera
        "MUSIC_NOTE" to "music radio playlist-music piano guitar-acoustic",
        "SPEAKER_WITH_TWO_ARCS" to "speaker volume-high volume-medium soundbar cast-audio",
        "TRIANGLE_RIGHT_CIRCLE" to "television play movie theater gamepad controller projector",
        "VIDEO_CAMERA" to "camera cctv video webcam",
        // altro
        "HEART" to "heart dumbbell weight-lifter yoga spa medical-bag paw dog cat",
        "MAGIC_WAND" to "auto-fix creation magic-staff",
        "PALETTE" to "palette brush format-paint",
        "SLIDERS_HORIZONTAL" to "tune tune-variant tune-vertical gauge speedometer",
        "GEAR" to "cog tools wrench hammer hammer-wrench toolbox",
        "STAR" to "star",
        "CLOCK" to "clock timer alarm history",
        "CALENDAR" to "calendar",
        "ENVELOPE_OPEN" to "mailbox email",
        "PHONE" to "cellphone tablet",
        "PHONE_HANDSET_ARROW_UP_RIGHT" to "phone deskphone",
        "FOUR_ARCS_UP_FILLED" to "wifi router router-wireless access-point",
        "GLOBE_WESTERN_HEMISPHERE" to "map-marker earth map road",
        "AIRPLANE" to "airplane",
        "EYE" to "eye",
        "I_CIRCLE" to "information",
        "EXCLAMATION_TRIANGLE" to "alert",
    ).mapValues { (_, names) -> names.split(' ') }

    private val BY_MDI: Map<String, String> = TABLE.entries.flatMap { (icon, names) -> names.map { it to icon } }.toMap()
}
