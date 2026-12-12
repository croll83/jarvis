# Occhiali Meta Ray-Ban Display (build "glasses")

Jarvis sugli occhiali Meta tramite il Wearables Device Access Toolkit (DAT) 1.1.1, in Developer Mode.
La parte occhiali è **opzionale a livello di build**: la stessa base di codice produce due APK per il telefono.

| Flavor | Per chi | Cosa contiene |
|:-|:-|:-|
| `standard` | qualsiasi telefono Android | l'app di sempre: nessun modulo `:glasses`, nessuna dipendenza DAT, manifest identico a prima dei flavor |
| `glasses` | il telefono di chi ha gli occhiali | la standard più gli occhiali, **sempre attivi** (nessun interruttore: è una build dedicata) |

Le due build hanno lo **stesso `applicationId`** (`com.jarvis.voice`) e la stessa firma: sono la stessa app, si installa l'una al posto dell'altra e restano dati, impostazioni, `device_id` del telefono e relay del watch (Wear OS accoppia telefono e orologio per `applicationId` e certificato). Non possono stare installate insieme sullo stesso telefono, ed è voluto. Un `applicationId` diverso avrebbe senso solo per tenerle affiancate: costerebbe un secondo device_id del telefono e un'app watch che non si accoppia più.

## Build

```bash
./gradlew :mobile:assembleStandardDebug   # mobile/build/outputs/apk/standard/debug/mobile-standard-debug.apk
./gradlew :mobile:assembleGlassesDebug    # mobile/build/outputs/apk/glasses/debug/mobile-glasses-debug.apk
./gradlew :mobile:assembleStandardRelease :mobile:assembleGlassesRelease :wear:assembleRelease
```

- Kotlin 2.2.21 per tutto il progetto: gli artefatti DAT hanno metadati Kotlin 2.2 e un compilatore 2.0 non li legge.
- Il flavor `glasses` ha `minSdk` 29 (minimo del DAT) e `versionName` con il suffisso `-glasses`; `versionCode` uguale.
- `APPLICATION_ID` e `CLIENT_TOKEN` del DAT valgono `"0"` (Developer Mode). Valori veri, se un giorno servono (canale Beta, avvio a voce), solo in `local.properties` (`mwdat_application_id`, `mwdat_client_token`), mai nel repo: è pubblico.
- Telemetria DAT spenta (`com.meta.wearable.mwdat.ANALYTICS_OPT_OUT`).
- Rive e fbjni (dal DAT) portano due `libc++_shared.so` dello stesso NDK r27: `pickFirst` solo per le varianti `glasses`.

CI (`.github/workflows/mobile-release.yml`): pubblica come prima `jarvis-mobile-v<ver>.apk` (ora dal flavor `standard`) e `jarvis-wear-v<ver>.apk`, poi builda il flavor `glasses` e allega `jarvis-mobile-glasses-v<ver>.apk`. Un errore della build glasses non blocca le altre.

## Struttura

| Dove | Cosa |
|:-|:-|
| `glasses/` (modulo `:glasses`, `com.jarvis.voice.glasses`) | unico punto che vede il DAT: `GlassesSdk` (init, registrazione via Meta AI, `handleIntent`, occhiali visti, permesso fotocamera), `GlassesSession` (sessione e lente, riaggancio), `LensStatus`/`LensCard`, `LensWake`, `GlassesRequirements`, `GlassesErrors`, `GlassesCamera` (hook) |
| `mobile/src/main/.../glasses/GlassesBridge.kt` | interfaccia usata dal codice comune (MainActivity, foreground service, home, impostazioni) |
| `mobile/src/standard/` | `GlassesBridgeProvider` con un'implementazione vuota |
| `mobile/src/glasses/` | implementazione vera: `GlassesLink`, `GlassesActivity` (onboarding e impostazioni), tile, azioni della notifica, manifest con i meta-data DAT |

## Come funziona

- **Controller dedicato.** `GlassesLink` crea un secondo `JarvisController` con un device_id suo, come il watch. Default: device_id del telefono con l'ultima cifra esadecimale +2 (il watch usa +1). Si cambia nelle impostazioni degli occhiali.
- **Orchestrator invariato.** Gli occhiali si presentano con `device_type: "AndroidPhone"` (già idoneo all'hub). Il device_id viene registrato al primo `hello`; nel pannello vanno impostati `forced_user_id` (salta il riconoscimento del parlatore, come chiede l'Acceptable Use Policy di Meta) e la casa. Un tipo `MetaGlasses` è un lavoro successivo.
- **Offer all'hub.** `device: "glasses"` (l'hub cambia testi e regole, `kind` resta `orchestrator`) e la VAD meno sensibile del watch (altoparlanti open ear vicini al microfono). Niente `video: true` finché la fotocamera non c'è.
- **Ingressi.** Pulsanti "Parla" e "Live" in home, azioni "Occhiali: parla" e "Occhiali: live" nella notifica, tile "Jarvis occhiali" (live o turno, da impostazioni). "Live" manda `live_start` anche senza il flag `live_on_wake`: se l'orchestrator rifiuta parte il turno classico, dove "avvia sessione live" funziona come oggi. Con una live o un turno in corso ogni ingresso vale come un tap. Un tap sul volto del telefono chiude prima un turno o una live degli occhiali in corso (e viceversa): un solo microfono e una sola modalità audio.
- **Lente.** La sessione DAT si apre a ogni ingresso e si chiude dopo 15 s a riposo, così lente e touchpad tornano a Meta AI. La card a tutto schermo segue lo stato del controller (pronto, ascolto, penso, parlo, live con l'ultima frase del `transcript` dell'hub, "Tu: ..." per `role` "caller"), al più una al secondo, sempre con il tasto "Chiudi" (chiude live o turno e sessione). Gestiti: lente che parte in STOPPED, sessione in pausa (tocco sul touchpad), riaggancio dopo occhiali piegati o scollegati o dopo una lente fermata da fuori (removeDisplay prima del nuovo addDisplay, finestra di 90 s), errori di versione e termici in italiano.
- **Onboarding.** Al primo avvio, riapribile dalle impostazioni: prerequisiti (Meta AI V300, occhiali abbinati, firmware 130, Developer Center con verifica e account di test, Developer Mode, componente DAT, Bluetooth "Chiamate", Tailscale, una sola app registrata), permessi Android e fotocamera in Meta AI, registrazione con Meta, prova della lente con conferma, riepilogo con gli ingressi. Il passo corrente sta nelle preferenze, così il wizard si riapre dov'era anche se Android chiude Jarvis mentre si è in Meta AI.

## Hook da tarare dopo la fase 0

Sono spenti o vuoti di default e marcati `TODO(fase 0 DAT)` o `TODO(fase 2 DAT)` nel codice. Vedi `ai-glasses/DAT-FASE0.md`.

| Hook | Dove | Default |
|:-|:-|:-|
| Voce e microfono della live sull'HFP degli occhiali | `LiveAudioRouting.Route.BLUETOOTH_SCO`, `GlassesPrefs.hfpRoute` | spento: `Route.PHONE_SPEAKER`, vivavoce del telefono forzato anche se Android ha scelto lo SCO degli occhiali (da verificare in fase 0, T3) |
| Lente sempre accesa (reinvio della card ogni N s) | `LensWake`, `GlassesPrefs.lensWake` | nessun keep-alive |
| Fotocamera per lo `snapshot` dell'hub (`guarda`) | `GlassesCamera`, `JarvisController.snapshotProvider` | non implementata: l'hub riceve `frame{error:"no_video"}` |
| Avvio a telefono bloccato (activity sopra la schermata di blocco) | `GlassesTileService` | il tile apre l'app se il service non c'è |

HFP e lente si provano dalle impostazioni degli occhiali, sezione "Sperimentale", senza ricompilare.
