package com.jarvis.voice.mobile.glasses.nav

/** Allineamento orizzontale del testo rispetto a x. */
enum class NavTextAlign { LEFT, CENTER, RIGHT }

/**
 * Le poche primitive di disegno che servono alla mappa della lente. Il compositore
 * ([NavMapComposer]) disegna solo attraverso questa interfaccia, così la stessa composizione gira
 * sul Canvas di Android ([AndroidNavPainter]) e, nei test JVM, su Graphics2D (generatore delle
 * anteprime PNG). [I] è il tipo delle immagini dei tile (Bitmap su Android).
 *
 * Colori ARGB come `android.graphics.Color`. Testo: [y] è la linea di base, [size] in pixel.
 * Le trasformazioni ([translate], [rotate], [scale], [concat]) valgono fino al [restore] corrispondente;
 * gli spessori delle linee sono nelle unità correnti.
 */
interface NavPainter<I> {
    val width: Int
    val height: Int
    fun clear(color: Int)
    fun save()
    fun restore()

    /**
     * Toglie tutti i [save] ancora aperti (ritagli e trasformazioni compresi). Il compositore lo
     * chiama se un disegno si interrompe a metà con un'eccezione: senza, il ritaglio restava sul
     * Canvas riusato e i fotogrammi dopo si pulivano solo dentro di lui (0.7.3).
     */
    fun restoreAll() {}
    fun translate(dx: Float, dy: Float)
    fun rotate(degrees: Float)
    fun scale(s: Float)
    fun clipRect(left: Float, top: Float, right: Float, bottom: Float)
    fun image(image: I, left: Float, top: Float, size: Float)

    /**
     * Come [image], ma solo la parte dentro il poligono convesso [xs], [ys] ([count] vertici, unità
     * correnti). Vista 3D: i tile vicini che passerebbero dietro la camera si tagliano sul suolo
     * PRIMA della prospettiva, così nessun vertice arriva a w <= 0 (Skia con la matrice prospettica
     * e un vertice dietro la camera disegna strisce o triangoli; review della 0.7.1, punto 14).
     */
    fun imageClipped(image: I, left: Float, top: Float, size: Float, xs: FloatArray, ys: FloatArray, count: Int) =
        image(image, left, top, size)
    /** Linea spezzata con estremi e giunzioni arrotondati. */
    fun polyline(xs: FloatArray, ys: FloatArray, count: Int, width: Float, color: Int)
    fun polygon(xs: FloatArray, ys: FloatArray, count: Int, color: Int)
    /** Cerchio pieno se [strokeWidth] è 0, altrimenti anello. */
    fun circle(cx: Float, cy: Float, r: Float, strokeWidth: Float, color: Int)
    fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int)
    fun text(text: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean, align: NavTextAlign)
    fun textWidth(text: String, size: Float, bold: Boolean): Float

    /**
     * Moltiplica la trasformazione corrente per la matrice 3x3 [m] (per righe, come
     * `android.graphics.Matrix.setValues`), anche con prospettiva: vista 3D ([GroundProjection]).
     * Vale fino al [restore] corrispondente.
     */
    fun concat(m: FloatArray)

    /** Rettangolo con sfumatura verticale da [topColor] a [bottomColor] (ARGB, alfa compreso). */
    fun verticalGradient(left: Float, top: Float, right: Float, bottom: Float, topColor: Int, bottomColor: Int)

    /**
     * Guadagno di luminosità per le immagini disegnate da qui in avanti (1 = com'è): strade più
     * bianche senza una sessione Map Tiles nuova. Il nero resta nero.
     */
    fun imageGain(gain: Float)

    /**
     * Risoluzione delle immagini disegnate da qui in avanti: 1 = piena, 2 = metà (l'immagine
     * rimpicciolita e disegnata della stessa misura, cioè senza il dettaglio più fine). Vista 3D:
     * il suolo lontano si sfoca PRIMA della prospettiva, che altrimenti lo campiona a puntini
     * (strade sottili spezzate, rumore che il JPEG paga caro; sezione 9.8).
     */
    fun imageDetail(divisor: Int)
}
