# Anteprime della mappa sulla lente

Disegna sul PC, senza telefono, i fotogrammi che la navigazione manda agli occhiali: lo stesso
`NavMapComposer` del flavor `glasses` (file puri in `mobile/src/glasses/.../nav/`), su Graphics2D
invece che sul Canvas di Android. Serve a guardare a occhio frecce, bande e mappa prima delle prove
sugli occhiali. I caratteri sono quelli del PC, la disposizione è quella della lente.

Da `mobileapp/android/`:

```
./gradlew -p tools/nav-samples run --args="--out /percorso/cartella"
```

Con i tile veri di Map Tiles (chiave `maps_api_key` da `local.properties`, poche decine di tile per
giro; serve lo SHA-1 del certificato registrato nella chiave, che Google controlla nell'intestazione
`X-Android-Cert`):

```
./gradlew -p tools/nav-samples run --args="--out /percorso/cartella --real-tiles --cert <SHA-1>"
```

Esce un PNG per scena (pieno 600x600 e striscia 600x150; dalla 0.7.1 anche la lente vera 600x520
in 3D, scene 17-24, con la 2D per confronto; dal 15/12 la mappa piccola dei tratti dritti, scene
25-32, nei primi 300 px della 600x520 col nero sotto come sulla lente, con la 26 piena per il
confronto), `frecce-66-manovre.png` con tutte le frecce e le
corsie, e `pesi.txt` con il peso stimato di ogni fotogramma come lo manda il DAT (JPEG qualità 85 in
Base64, encoder Java: quello di Android dà numeri vicini ma non uguali) e quello del fotogramma
ridotto a 0,8 (modalità ridotta col collegamento lento). La vista 3D sul PC la fa il pittore AWT
(Graphics2D non ha la prospettiva: forme proiettate a mano e tile campionati pixel per pixel;
i poligoni si tagliano poco davanti alla camera, a w = 0,05: più vicino l'Area di AWT sbagliava e
lasciava buchi nei tile che attraversano il taglio, la giuntura della scena 31 del 15/12).

Con `--2d` tutte le scene si disegnano in 2D, per confrontare i pesi con la 3D sulla stessa
scena (sezione 9.8 di DESIGN-navigazione.md: dalla vista 3D alleggerita la 3D pesa quanto la 2D o
meno).

Il percorso delle scene è approssimato a mano fra luoghi pubblici del centro di Milano
(`NavSampleScenes.kt`, nei test del flavor); nessuna coordinata personale.
