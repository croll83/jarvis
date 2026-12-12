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
| `glasses/` (modulo `:glasses`, `com.jarvis.voice.glasses`) | unico punto che vede il DAT: `GlassesSdk` (init, registrazione via Meta AI, `handleIntent`, occhiali visti, permesso fotocamera), `GlassesSession` (sessione, lente, comandi Inputs, riaggancio), `GlassesControls` (cosa fanno i comandi degli occhiali), `ConnectRetry` (attesa del collegamento), `LensStatus`/`LensCard`, `LensAutoOff` e `LensPolicy` (spegnimento della lente), `LensFrames` (stato del controller in card), `GlassesRequirements`, `GlassesErrors`, `GlassesCamera` (hook) |
| `mobile/src/main/.../glasses/GlassesBridge.kt` | interfaccia usata dal codice comune (MainActivity, foreground service, home, impostazioni) |
| `mobile/src/standard/` | `GlassesBridgeProvider` con un'implementazione vuota |
| `mobile/src/glasses/` | implementazione vera: `GlassesLink`, `GlassesActivity` (onboarding e impostazioni), tile, azioni della notifica, telecomando (`glasses/remote/`), manifest con i meta-data DAT |

## Come funziona

- **Controller dedicato.** `GlassesLink` crea un secondo `JarvisController` con un device_id suo, come il watch. Default: device_id del telefono con l'ultima cifra esadecimale +2 (il watch usa +1). Si cambia nelle impostazioni degli occhiali.
- **Orchestrator invariato.** Gli occhiali si presentano con `device_type: "AndroidPhone"` (già idoneo all'hub). Il device_id viene registrato al primo `hello`; nel pannello vanno impostati `forced_user_id` (salta il riconoscimento del parlatore, come chiede l'Acceptable Use Policy di Meta) e la casa. Un tipo `MetaGlasses` è un lavoro successivo.
- **Offer all'hub.** `device: "glasses"` (l'hub cambia testi e regole, `kind` resta `orchestrator`) e la VAD meno sensibile del watch (altoparlanti open ear vicini al microfono). Niente `video: true` finché la fotocamera non c'è.
- **Ingressi.** Pulsanti "Parla" e "Live" in home, azioni "Occhiali: parla" e "Occhiali: live" nella notifica, tile "Jarvis occhiali" (live o turno, da impostazioni). "Live" manda `live_start` anche senza il flag `live_on_wake`: se l'orchestrator rifiuta parte il turno classico, dove "avvia sessione live" funziona come oggi. Con una live o un turno in corso ogni ingresso vale come un tap. Un tap sul volto del telefono chiude prima un turno o una live degli occhiali in corso (e viceversa): un solo microfono e una sola modalità audio.
- **Apertura della sessione.** Subito dopo la registrazione (o l'accensione) il link degli occhiali è ancora CONNECTING e `createSession` risponde NO_ELIGIBLE_DEVICE. `GlassesSession` aspetta occhiali idonei (link CONNECTED, non piegati) per al più 8 s, poi ripete `createSession` su NO_ELIGIBLE_DEVICE con attesa 250, 500, 1000, 1500 ms per al più 6 s. Intanto app, impostazioni e onboarding dicono "Aspetto che gli occhiali si colleghino".
- **Lente.** Da sola la lente non si spegne mai finché una sessione display è aperta (fase 0, T2): la spegne Jarvis (`LensAutoOff` decide quando, `LensPolicy` come). È accesa solo quando c'è qualcosa da mostrare: stato del turno (ascolto, penso, parlo), live con l'ultima frase del `transcript` dell'hub ("Tu: ..." per `role` "caller"), errori di un turno, risposta finale. Spenta vuol dire sessione DAT chiusa, così anche il touchpad torna a Meta AI; solo se una capability diversa dalla lente usa la sessione (fotocamera degli occhiali o HFP, oggi entrambi spenti) si toglie il solo Display con `removeDisplay` (stato `LENS_OFF`). Regole, con i default (si cambiano nelle impostazioni degli occhiali, sezione "Spegnimento della lente"):

  | Quando | Cosa succede | Default |
  |:-|:-|:-|
  | turno o live in corso, novità | lente accesa (sessione e lente riaperte al bisogno, circa 190 ms) e card aggiornata, al più una al secondo. Novità: nel turno una card diversa (stato), nella live solo una frase nuova del transcript; il cambio "Ti ascolto"/"Rispondo" aggiorna la card ma non tiene accesa la lente (un VAD che oscilla col rumore la terrebbe accesa sempre) | |
  | turno o live in corso, nessuna novità | sessione chiusa e lente spenta; si riaccende alla novità successiva | 15 s (`lens_quiet_s`, 10/15/30/60) |
  | turno finito con una risposta (o un errore del turno) | la risposta resta sulla lente, poi la sessione si chiude e lente e touchpad tornano a Meta AI | 8 s (`lens_after_turn_s`, 5/8/12/20) |
  | errore a riposo senza un ingresso dell'utente (rete, Tailscale o orchestrator caduti con la WebSocket aperta, che resta 10 minuti dopo il turno) | niente: la lente non si accende da sola; un errore conta solo se chiude un turno o segue un ingresso entro il tempo della risposta finale | |
  | apertura fallita (sessione FAILED) | sessione smontata subito (una lente in partenza non resta accesa); si riprova solo con una card nuova e dopo almeno 3 s; se la lente non riparte sulla sessione già aperta si riapre da zero | |
  | turno finito senza risposta | sessione chiusa subito | |
  | "Chiudi" (lente o app), turno passato al telefono | live o turno chiusi, sessione chiusa, nessuna risposta finale fino al prossimo ingresso | |
  | "Prova la lente" dell'onboarding | card di benvenuto, lente spenta alla conferma, all'uscita dal passo o 20 s dopo l'invio (l'attesa del collegamento non li consuma); apertura fallita o prova finita durante l'apertura: sessione chiusa subito | |

  A riposo non c'è più la card "Pronto": una lente accesa senza motivo consuma batteria. Gestiti anche: lente che parte in STOPPED, sessione in pausa (tocco sul touchpad), riaggancio dopo occhiali piegati o scollegati o dopo una lente fermata da fuori (removeDisplay prima del nuovo addDisplay, finestra di 90 s; se intanto non c'è più niente da mostrare il riaggancio si ferma), errori di versione e termici in italiano.
- **Comandi degli occhiali (capability Inputs, Beta).** Interruttore "Usa i comandi degli occhiali" nelle impostazioni degli occhiali, acceso di default (`GlassesPrefs.glassesControls`). Inputs è Beta: funziona nei canali development e beta, quindi in Developer Mode, e un'app che la usa non può andare in Production (a Marco non serve). Doc: https://wearables.developer.meta.com/docs/develop/dat/inputs e il riferimento Android `com.meta.wearable.dat.inputs` (https://wearables.developer.meta.com/docs/reference/android/dat/1.1/com_meta_wearable_dat_inputs_inputs).
  - **Aggancio.** `session.addInputs(InputsConfiguration(sources = CAPTOUCH, NEURAL_BAND, CAPTURE_BUTTON; consumeBack = true))` su ogni sessione avviata, prima della lente (come l'esempio ufficiale BirdSpotter 1.1.1); nessun permesso da chiedere. L'attivazione è asincrona (ACTIVE entro 10 s, altrimenti ACTIVATION_TIMEOUT). Si raccolgono `state`, `errors` ed `events` e si toglie con `removeInputs()` prima di `stop()`. Non si chiedono il trascinamento della Neural Band (ignorato) né il tasto azione (non validato su tutti gli occhiali): chiedere una sorgente la toglie al sistema. Se i comandi tornano INACTIVE senza errore con la sessione avviata (BirdSpotter: dopo una foto tacciono) si riagganciano, al più 2 volte per sessione; se intanto il DAT li sta già riavviando da solo (dopo un riaggancio della sessione) non si tocca niente. Dopo un errore (ACTIVATION_TIMEOUT, CONNECTION_CLOSED...), a occhiali tolti o finiti i tentativi si tolgono dalla sessione (`removeInputs`, esito nel log), così la prossima apertura della lente li riaggancia anche sulla stessa sessione.
  - **Senza Inputs.** `addInputs` fallito, eccezione, errore (PERMISSION_DENIED, ACTIVATION_FAILED...) o timeout: lo si registra nel log e nello stato delle impostazioni, e la sessione va avanti come prima. Restano il tasto "Chiudi" della card e i comandi del telefono.
  - **Sessione durante la live.** Con i comandi attivi (interruttore acceso e Inputs ACTIVE) la sessione resta aperta per tutta la live: dopo il silenzio si toglie solo la lente (`releaseDisplay`, come per fotocamera e HFP) e restano i comandi, così il tasto di cattura e il tap singolo restano a Jarvis invece di tornare a Meta. A live finita la sessione si chiude come sempre. Nel turno classico, a riposo o senza Inputs la lente si spegne chiudendo la sessione, come nella 0.5.0.
  - **Mappatura** (`GlassesControls.decide`, testata in JVM; i comandi esistono solo mentre la sessione è aperta: lente accesa, oppure live in corso):

    | Evento | Live in corso | Turno classico in corso | A riposo (risposta sulla lente) |
    |:-|:-|:-|:-|
    | `Capture` (tasto della fotocamera, pressione breve o lunga) | avviso "Fotocamera non ancora collegata" per 4 s nel meta della card (riaccende la lente se il silenzio l'aveva spenta) | niente | apre una live normale; se l'orchestrator la rifiuta resta il turno classico |
    | `Capture` doppia pressione | niente | niente | niente |
    | `Select` (doppio tocco sul touchpad, pinch della Neural Band) | chiude la live, come "Chiudi" | come il tap sul volto: "ho finito di parlare" in ascolto, smette di parlare in risposta | chiude la risposta e la sessione |
    | `Nav` su e giù | pagina precedente o successiva della card lunga (con i comandi attivi il testo oltre 160 caratteri si legge a pagine, "2/3" nel meta; senza, la card resta tagliata con i puntini come nella 0.5.0); il tempo della lente riparte | come in live | come in live |
    | `Nav` destra e sinistra, `Back` | nasconde la card fino alla frase o allo stato successivo | come in live | chiude la risposta e la sessione |
    | `Drag`, `Button` (tasto azione) | ignorati | ignorati | ignorati |

    Select e tasto "Chiudi" per lo stesso gesto: se arrivano entrambi entro 800 ms se ne esegue uno (`SelectDedupe`); un Select che non fa niente (in collegamento) non conta. Due pressioni del tasto di cattura entro 3 s valgono una.

    **Perché il tasto di cattura non "guarda" ancora.** L'hub dichiara a Gemini lo strumento `guarda` solo se il canale ha il video (`session.py`, `channel.video_allowed`), e `video_allowed` è vero solo se l'offer del device contiene `video` (`service.py`); `HubLiveStart.offerJson` non lo manda, perché la fotocamera degli occhiali non c'è (`GlassesCamera`, hook). Nella live degli occhiali quindi `guarda` non esiste proprio: Gemini non può usarlo e non risponde nemmeno `no_video`. Il messaggio `announce` dell'hub non è una scorciatoia: l'hub lo incornicia come "annuncio da dare adesso, dillo a Marco" (`NOTE_ANNOUNCE`) e Gemini lo leggerebbe ad alta voce. Quando arriverà la fotocamera (fase 2) servono `video` nell'offer e un messaggio `look` dedicato nell'hub, che chiami `_take_frame` con una nota di sistema sua; allora il tasto di cattura in live manderà `look` e a riposo aprirà una live che guarda subito.
  - **Interazioni riservate dagli occhiali** (doc inputs, "Interactions reserved by the device"): con una sessione aperta e la lente senza contenuti interattivi, il tap singolo con un dito mette in pausa o riprende la sessione e il tap prolungato la chiude; l'app non li riceve. La card di Jarvis ha il tasto "Chiudi", quindi è contenuto interattivo, e in quel caso la mappatura cambia e i doc non dicono come: lo misura T8 della lab (`ai-glasses/DAT-FASE0.md`). L'app gestisce entrambi i casi:
    - **pausa** (stato PAUSED): in home "In pausa: microfono della live spento"; nella live il microfono verso l'hub diventa silenzio della stessa durata (`JarvisController.liveMicMuted`, la VAD chiude la frase e la sessione resta viva) finché un altro tap non riprende; la sessione in pausa non si chiude per lo spegnimento della lente finché la live o il turno sono in corso (`LensPolicy.whenOff`, `holdPaused`). Con la card visibile c'è sempre il tasto "Chiudi" (contenuto interattivo), quindi la pausa garantita dai doc vale a lente spenta durante la live (vedi "Sessione durante la live"). Il silenzio ha un limite: dopo `silence_nudge_s` (45 s) Gemini parla a chi ha messo in pausa, e dopo 120 s di silenzio l'hub chiude la live. Va bene perché è limitato nel tempo; con la fotocamera conviene usare il messaggio `{"type":"video","call_id","on","paused"}` che l'hub ha già per "occhiali in pausa da un tap" (`service.py`, solo per i device con video);
    - **chiusura dagli occhiali** (sessione STOPPED mentre serviva): se 1,5 s dopo gli occhiali risultano ancora collegati, aperti e indossati (oppure collegati e aperti, "indossati" sconosciuto e errore SESSION_ENDED_BY_DEVICE), l'ha chiusa chi li indossa (tocco prolungato, "Hey Meta", un'altra app): live o turno si chiudono puliti e non c'è riaggancio. Occhiali piegati, scollegati, tolti o stato sconosciuto: riaggancio come nella 0.5.0. La regola è stretta di proposito: non è misurato se la piega dà lo stesso errore del tocco prolungato (lo misura T8 della lab, fasi D ed E).

  Con l'interruttore spento, o con Inputs negata o non disponibile, tutto torna come nella 0.5.0: card tagliata senza pagine, sessione chiusa dopo il silenzio anche in live, una sessione chiusa dagli occhiali si riaggancia (a interruttore spento anche la pausa non tocca il microfono).
- **Telecomando degli occhiali (Web App).** Progetto in `ai-glasses/TELECOMANDO.md` (fuori dal repo); qui il ricevitore sul telefono, il servizio `glasses-remote` e la Web App sono a parte.
  - **Canale.** `RemoteLink` tiene una WebSocket persistente verso `glasses-remote` dentro Tailscale (default `ws://100.88.84.81:5012/phone`, `Authorization: Bearer` con il token del telefono, `PHONE_TOKEN` del servizio). Parte e si ferma con il foreground service (`RemoteControl`, da `DatGlassesBridge.onServiceCreate`), manda `hello` e lo stato (`mic`, `glasses`, `audio`, `mode`, `remote_on`) a ogni cambio, al più uno al secondo. Caduta di una connessione rimasta su almeno 30 s: nuovo tentativo subito; altrimenti dopo 1, 2, 4... fino a 30 s, e subito quando cambia la rete predefinita; token rifiutato (401/403): ogni 5 minuti. I timer (coroutine, ping di OkHttp) si fermano mentre la CPU dorme, quindi i primi 5 tentativi tengono un wakelock breve (`jarvis:remote-link`, attesa + 10 s). Keepalive: lo decide il servizio (ping ogni 60 s, telefono assente senza pong in 30 s), il pacchetto in arrivo sveglia il telefono e OkHttp risponde da solo; il ping di OkHttp ogni 90 s serve solo a scoprire un servizio sparito. Senza token non si collega.
  - **Comandi.** Lista chiusa `ask`, `live`, `stop` (`RemoteCommand.kt`): scaduti (`exp`, ora del servizio + 4 s, passato o oltre 15 s nel futuro) e sconosciuti rifiutati con un ack, id già visti (ultimi 64) scartati. Il servizio aspetta l'ack 5 s, poi manda `cancel`: un comando ancora in coda non parte, uno appena avviato si chiude (la lente ha già detto "il telefono non risponde"). `RemoteDispatcher` prende un wakelock di 15 s e sul thread principale controlla, in ordine: scadenza e annullamento di nuovo, interruttore "Telecomando attivo" (`disabled`), turno o live già in corso (`busy`), microfono armato (`mic_not_armed`), occhiali scollegati per il DAT (`glasses_disconnected`, solo se registrati e nessun link CONNECTED o CONNECTING); poi `GlassesLink.start(TURN|LIVE)`, come la notifica. `stop` (`GlassesLink.closeFromLens`) è sempre permesso.
  - **Abbinamento.** "Abbina telecomando" nelle impostazioni degli occhiali apre la finestra di 5 minuti sul servizio; la richiesta arriva come notifica ad alta importanza e si approva in `PairApproveActivity`: il telefono non mostra il codice, Marco scrive quello della lente (`PairCode`, due codici sbagliati negano la richiesta), IP e browser della richiesta in evidenza, poi `BiometricPrompt` di piattaforma con impronta forte o credenziale del dispositivo. Così una richiesta altrui che occupa l'unico posto in sospeso non si approva per distrazione. Lista degli occhiali abbinati e revoca nella stessa sezione. Gli avvisi del servizio (firme sbagliate, tentativi di abbinamento, IP bloccati) arrivano in una sola notifica di riepilogo, canale a importanza bassa, senza suono. Le preferenze degli occhiali (`jarvis_glasses`, con il token del telefono) sono escluse dal backup e dal trasferimento su un altro telefono (`res/xml` del flavor).
  - **Microfono armato.** Da Android 14 il tipo `microphone` del foreground service si ottiene solo con l'app visibile, anche con le esenzioni. Nella build `glasses` il service è `microphone|connectedDevice` (solo nel manifest di questo flavor) e `startForeground` prova in ordine `microphone|connectedDevice`, `microphone`, `connectedDevice` (`GlassesBridge.fgsTypeAttempts`). Un riavvio da background (START_STICKY, `RemoteBootReceiver` dopo l'accensione o un aggiornamento) parte quindi solo `connectedDevice`: il service resta vivo, il telecomando collegato, ma il microfono è "disarmato", i comandi rispondono `mic_not_armed` e una notifica chiede di aprire l'app. Alla prima apertura dell'app (o delle impostazioni degli occhiali) il service rifà `startForeground` con il microfono (`JarvisForegroundService.rearm`). Se nessun tipo viene accettato il service si ferma e mostra la stessa notifica "tocca per riattivare il microfono". Attenzione: se era stato avviato con `startForegroundService`, Android segnala comunque il mancato `startForeground` ("did not then call startForeground") e chiude il processo; per questo `RemoteBootReceiver` avvia il service solo con BLUETOOTH_CONNECT concesso, l'unico caso noto in cui `connectedDevice` viene rifiutato. La build `standard` resta com'era: solo `microphone`, un rifiuto resta un errore.
  - **Da fare (seconda tappa, dopo le prove P3 e T6).** `WakeActivity` per riarmare il microfono senza toccare il telefono con "Mostra sopra altre app" (lo stato del permesso è già nelle impostazioni). Il microfono resta quello del telefono finché T3 non abilita l'HFP degli occhiali: con il telefono in tasca il telecomando serve davvero solo dopo.
- **Onboarding.** Al primo avvio, riapribile dalle impostazioni: prerequisiti (Meta AI V300, occhiali abbinati, firmware 130, Developer Center con verifica e account di test, Developer Mode, componente DAT, Bluetooth "Chiamate", Tailscale, una sola app registrata), permessi Android e fotocamera in Meta AI, registrazione con Meta, prova della lente con conferma, riepilogo con gli ingressi. Il passo corrente sta nelle preferenze, così il wizard si riapre dov'era anche se Android chiude Jarvis mentre si è in Meta AI.

## Hook da tarare dopo la fase 0

Sono spenti o vuoti di default e marcati `TODO(fase 0 DAT)` o `TODO(fase 2 DAT)` nel codice. Vedi `ai-glasses/DAT-FASE0.md`.

| Hook | Dove | Default |
|:-|:-|:-|
| Voce e microfono della live sull'HFP degli occhiali | `LiveAudioRouting.Route.BLUETOOTH_SCO`, `GlassesPrefs.hfpRoute` | spento: `Route.PHONE_SPEAKER`, vivavoce del telefono forzato anche se Android ha scelto lo SCO degli occhiali (da verificare in fase 0, T3) |
| Fotocamera per lo `snapshot` dell'hub (`guarda`) e tasto di cattura che guarda | `GlassesCamera`, `JarvisController.snapshotProvider`, `GlassesControls` | non implementata: l'offer non dichiara `video`, quindi l'hub non dà `guarda` a Gemini; servono `video` nell'offer e un messaggio `look` dell'hub |
| Avvio a telefono bloccato (activity sopra la schermata di blocco) | `GlassesTileService` | il tile apre l'app se il service non c'è |

L'HFP si prova dalle impostazioni degli occhiali, sezione "Sperimentale", senza ricompilare. L'hook "lente sempre accesa" (keep-alive) della 0.5.0 non c'è più: la fase 0 ha mostrato che il problema è l'opposto (vedi sotto).

## Misure della fase 0 (12/12/2026)

Prima sessione con gli occhiali veri, dalla Jarvis DAT Lab: Fold7 con Android 17 (API 37), Meta AI 302.0.0.22.166, DAT 1.1.1, Meta Ray-Ban Display con firmware `BQ2A.260715.002-BP2A.250705.008/72025890067000080`, batteria al 100%. Dettagli in `ai-glasses/DAT-FASE0.md`, sezione "Risultati, prima sessione".

| Cosa | Misura | Conseguenza nell'app |
|:-|:-|:-|
| Registrazione (T1), con il passaggio da Meta AI | 3,5 s | nessuna |
| Link dopo la registrazione | DISCONNECTED, poi CONNECTING; CONNECTED dopo circa 0,46 s; firmware, batteria, cerniera e indossati dopo circa 0,5 s | attesa del link CONNECTED prima di `createSession` |
| `createSession` con il link ancora CONNECTING | NO_ELIGIBLE_DEVICE | nuovo tentativo con attesa breve |
| Sessione: da `createSession` a STARTED | 134 ms (STARTING dopo 7 ms) | nessuna |
| Lente: da `addDisplay` a STARTED | 52 ms | spegnerla e riaccenderla al bisogno costa poco |
| `sendContent` | 96 ms la prima card, poi 55-82 ms (67 ms dopo 41 s di inattività) | al più una card al secondo, come prima |
| Lente senza attività (T2) | mai oscurata né spenta dopo 20, 25, 30, 35 s (i doc dicevano 20 s per l'oscuramento e 25 s per lo sleep); una card nuova dopo 41 s si vede subito | `LensAutoOff`: la spegne Jarvis |
| Card ogni 15 s per 2 minuti (T2b) | lente sempre accesa, 8 invii su 8 riusciti | il keep-alive non serve: hook tolto |
| Batteria degli occhiali | 100% al collegamento (13:19:27), 99% alle 13:20:22 (lente accesa da 12 s), 98% alle 13:22:16 (lente accesa da 2 minuti); risoluzione 1%, solo indicativa | |
| Permesso CAMERA degli occhiali | Denied | si chiede in T4 |

Tempi dell'app che ne derivano: attesa del link CONNECTED al più 8 s; tentativi di `createSession` su NO_ELIGIBLE_DEVICE con pause 250, 500, 1000, 1500, 1500 ms per al più 6 s; riapertura della lente spenta circa 190 ms (134 + 52 ms); risposta finale 8 s; live o turno senza novità 15 s; prova della lente 20 s.

Da verificare alla prossima sessione:
- cosa succede alla lente se il processo dell'app muore con una sessione aperta (nel codice non c'è un percorso che la spenga);
- che `removeDisplay` con la sessione aperta spenga davvero la lente e che `addDisplay` sulla stessa sessione la riaccenda con tempi simili ai 52 ms (serve solo con fotocamera o HFP attivi);
- cosa fa il DAT con una sessione rimasta senza capability;
- T3 (HFP con la lente aperta), T4-T7.
