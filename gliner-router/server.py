"""Servizio di scoring GLiNER per il router dell'orchestrator.

Deliberatamente STUPIDO: non conosce la casa, non conosce gli intent, non
decide niente. Riceve le etichette e restituisce i punteggi. Tutta la politica
— quali intent esistono, quali azioni, come si risolve un bersaglio — vive in
`router_model.py` nell'orchestrator, che resta la fonte unica.

Gira come servizio a se' perche' il container dell'orchestrator ha torch CPU e
niente GPU, e su CPU il bersaglio costa 1370ms contro i 34ms in GPU.
"""
import gc, logging, os, time
from concurrent.futures import ThreadPoolExecutor
from functools import lru_cache
from typing import Dict, List, Optional

from fastapi import FastAPI
from pydantic import BaseModel

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
logger = logging.getLogger("gliner-router")

MODELLO = os.getenv("GLINER_MODEL", "fastino/gliner2.5-multi-v1")
DEVICE = os.getenv("GLINER_DEVICE", "cuda")
# La NER richiede un SECONDO modello in VRAM: il Classifier non sa estrarre e
# l'AutoExtractor non sa applicare vincoli, quindi servono entrambi. Misurato:
# il processo passa da 1908 a 2838 MiB, e insieme al router generativo (4572)
# restano ~740 MiB su 8151 — troppo pochi perche' llama-server allochi un
# contesto lungo. Quindi e' SPENTA per default: si accende quando serve e
# quando c'e' VRAM, non per caso alla prima richiesta che chiede `entita`.
NER_ATTIVA = os.getenv("GLINER_NER_ENABLED", "false").strip().lower() in ("true", "1", "yes")

# Tetto alla VRAM del processo, in MiB (0 = nessuno). L'allocatore di PyTorch non
# restituisce quello che ha preso: il 29/12/2026, dopo due mesi acceso, il processo
# teneva 2110 MiB per 550 di pesi. Arrivato al tetto, PyTorch svuota la sua cache e
# riprova prima di arrendersi, quindi un tetto sopra il picco vero non costa errori.
VRAM_MAX_MIB = int(os.getenv("GLINER_VRAM_MAX_MIB", "1200") or "0")

app = FastAPI(title="GLiNER router", version="1")
_clf = None
_CFG_VINCOLI = None
_CFG_LARGO = None


# Una classificazione alla volta, sempre nello stesso thread. Gli endpoint girano in un pool: con
# una decina di richieste insieme ognuna teneva i suoi tensori (e circa 9 MiB per ogni thread usato),
# si passava il tetto e, siccome le eccezioni si portavano dietro la memoria, da li' in poi OGNI
# richiesta falliva (30/12/2026: 421 errori, e l'orchestrator ricadeva su Qwen in silenzio).
_MODELLO_IN_FILA = ThreadPoolExecutor(max_workers=1, thread_name_prefix="gliner")


def _classifica(testo, schema, config):
    return _MODELLO_IN_FILA.submit(_classifica_qui, testo, schema, config).result()


def _classifica_qui(testo, schema, config):
    import torch
    try:
        return _clf.classify(testo, schema, config=config)
    except torch.OutOfMemoryError:
        logger.warning("VRAM finita: libero la memoria e riprovo")
    # fuori dall'except: finche' l'eccezione e' viva i suoi tensori non si liberano
    gc.collect()
    torch.cuda.empty_cache()
    return _clf.classify(testo, schema, config=config)


@app.on_event("startup")
def carica():
    global _clf, _CFG_VINCOLI, _CFG_LARGO
    from gliner2.classification import Classifier, ClassificationConfig
    t0 = time.time()
    # fp16, passando dalla CPU: il file e' in fp32 (1,1 GiB), e caricarlo dritto in GPU
    # per poi dimezzarlo lasciava la meta' in piu' nella cache dell'allocatore.
    if DEVICE.startswith("cuda") and VRAM_MAX_MIB:
        import torch
        tot = torch.cuda.get_device_properties(0).total_memory
        torch.cuda.set_per_process_memory_fraction(min(1.0, VRAM_MAX_MIB * 2**20 / tot))
    _clf = Classifier.from_pretrained(MODELLO, map_location="cpu", dtype="float16")
    _clf.to(device=DEVICE)
    # decodifica esatta per l'intento: lo spazio e' 6x2x2, si esplora tutto
    _CFG_VINCOLI = ClassificationConfig(decoder="exact", beam_size=32,
                                        on_infeasible="relax", include_confidence=True)
    # il bersaglio ha 100-150 etichette: serve alzare i tetti sui candidati,
    # altrimenti max_candidates_per_task=64 ne taglia via un terzo
    _CFG_LARGO = ClassificationConfig(decoder="beam", beam_size=16,
                                      max_candidates_per_task=256,
                                      candidate_threshold=0.02, include_confidence=True)
    logger.info(f"modello {MODELLO} su {DEVICE} in {time.time()-t0:.1f}s")


class Ancore(BaseModel):
    """Le etichette a cui si agganciano i vincoli, passate per nome: il
    servizio non sa cosa sia HOME_CONTROL, glielo si dice."""
    home: str
    simple: str
    agent: str
    comando: str
    domanda: str
    casa: str
    fuori: str


class Richiesta(BaseModel):
    text: str
    intent_labels: List[str]
    natura_labels: List[str]
    argomento_labels: List[str]
    ancore: Ancore
    bersaglio_labels: Optional[List[str]] = None
    azione_labels: Optional[Dict[str, str]] = None
    # Domande in piu', ognuna a scelta singola: {nome: {etichetta: descrizione}}.
    # Generiche di proposito — il servizio non sa cosa siano `api_call` o
    # `measure`, sa solo che sono insiemi chiusi da soppesare.
    extra: Optional[Dict[str, Dict[str, str]]] = None


# Le etichette finiscono tali e quali nel prompt, e gliner2 rifiuta quelle che
# contengono i suoi marcatori, parentesi tonde comprese. Un'etichetta e' il nome di
# un'entita' di Home Assistant, che chiunque puo' chiamare come vuole: dal 20 al
# 29/12/2026 "Pergotenda programma orario (16:30-01:30, ...)" ha fatto rispondere 500 a
# TUTTI i comandi. Qui si ripuliscono all'ingresso e si restituisce il nome originale.
_VIETATI = ("[DESCRIPTION]", "[EXAMPLE]", "[OUTPUT]", "[P]", "[L]", "[C]", "[E]", "[R]")


def _pulita(s: str) -> str:
    for v in _VIETATI:
        s = s.replace(v, " ")
    return " ".join(s.replace(" (", " - ").replace("(", " ").replace(")", " ").split())


def _sicure(etichette) -> Dict[str, str]:
    """{etichetta offerta al modello: etichetta originale}, nello stesso ordine.
    Due nomi che ripuliti coincidono restano distinti; uno che resta vuoto si salta."""
    out: Dict[str, str] = {}
    for e in etichette:
        p = base = _pulita(e)
        n = 2
        while p in out:
            p, n = f"{base} {n}", n + 1
        if base:
            out[p] = e
    return out


def _descritte(etichette: Dict[str, str]) -> tuple:
    """(coppie per lo schema, mappa di ritorno) per etichette con descrizione."""
    m = _sicure(etichette)
    return tuple((p, _pulita(etichette[e] or "")) for p, e in m.items()), m


@lru_cache(maxsize=32)
def _schema_intento(intent: tuple, nat: tuple, arg: tuple, anc: tuple):
    from gliner2.classification import ClassificationSchema
    from gliner2.classification import constraints as C
    home, simple, agent, comando, domanda, casa, fuori = anc
    return (ClassificationSchema()
            .single("intent", list(intent))
            .single("natura", list(nat))
            .single("argomento", list(arg))
            .constrain(
                # HOME_CONTROL se e solo se e' un comando E riguarda la casa:
                # bidirezionale, quindi vieta anche il contrario
                C.iff(("intent", home), C.all_of(("natura", comando), ("argomento", casa))),
                C.implies(("intent", simple), ("natura", domanda)),
                C.implies(("intent", agent), ("argomento", fuori)),
            ))


@lru_cache(maxsize=16)
def _schema_uno(nome: str, etichette: tuple):
    from gliner2.classification import ClassificationSchema
    return ClassificationSchema().single(nome, list(etichette))


@lru_cache(maxsize=16)
def _schema_descritto(nome: str, coppie: tuple):
    from gliner2.classification import ClassificationSchema
    return ClassificationSchema().single(nome, dict(coppie))


@app.post("/route")
def route(r: Richiesta):
    out, t0 = {}, time.perf_counter()
    anc = (r.ancore.home, r.ancore.simple, r.ancore.agent, r.ancore.comando,
           r.ancore.domanda, r.ancore.casa, r.ancore.fuori)
    ri = _classifica(r.text, _schema_intento(tuple(r.intent_labels), tuple(r.natura_labels),
                                              tuple(r.argomento_labels), anc),
                       config=_CFG_VINCOLI).to_dict()
    out["intent"] = {"value": ri["intent"]["value"], "confidence": ri["intent"]["confidence"]}
    out["natura"] = {"value": ri["natura"]["value"], "confidence": ri["natura"]["confidence"]}
    t_int = (time.perf_counter() - t0) * 1000

    t = time.perf_counter()
    if r.bersaglio_labels:
        m = _sicure(r.bersaglio_labels)
        res = _classifica(r.text, _schema_uno("bersaglio", tuple(m)), config=_CFG_LARGO)
        d = res.to_dict()["bersaglio"]
        # le probabilita' servono all'orchestrator per ripescare un candidato
        # quando il bersaglio scelto non sta nella stanza nominata nel testo
        out["bersaglio"] = {"value": m.get(d["value"], d["value"]), "confidence": d["confidence"],
                            "probabilities": {m.get(k, k): v for k, v in
                                              res.probabilities("bersaglio").items()}}
    t_ber = (time.perf_counter() - t) * 1000

    t = time.perf_counter()
    if r.azione_labels:
        # ATTENZIONE: NON ordinare. L'ordine delle etichette nel prompt cambia
        # il risultato (encoder singolo: finiscono nello stesso prompt del
        # testo). Con `sorted()` come chiave di cache l'azione e' scesa da 86,8%
        # a 81,9% sul banco — l'ordine arriva dal chiamante ed e' quello
        # misurato, va conservato.
        coppie, m = _descritte(r.azione_labels)
        d = _classifica(r.text, _schema_descritto("action", coppie),
                          config=_CFG_LARGO).to_dict()["action"]
        out["azione"] = {"value": m.get(d["value"], d["value"]), "confidence": d["confidence"]}
    t_az = (time.perf_counter() - t) * 1000

    t = time.perf_counter()
    for nome, etichette in (r.extra or {}).items():
        if not etichette:
            continue
        # NON ordinare le etichette: l'ordine nel prompt cambia il risultato
        coppie, m = _descritte(etichette)
        d = _classifica(r.text, _schema_descritto(nome, coppie),
                          config=_CFG_LARGO).to_dict()[nome]
        out[nome] = {"value": m.get(d["value"], d["value"]), "confidence": d["confidence"]}
    t_ex = (time.perf_counter() - t) * 1000

    out["ms"] = {"intento": round(t_int), "bersaglio": round(t_ber), "azione": round(t_az),
                 "extra": round(t_ex), "totale": round((time.perf_counter() - t0) * 1000)}
    return out


class Generica(BaseModel):
    """Classificazione generica: task arbitrari, nessun vincolo cablato.

    `/route` esiste per il router di Jarvis e ha i suoi vincoli dentro
    (`intent ⇔ natura ∧ argomento`): un consumer che passa etichette proprie se
    li ritroverebbe applicati alla propria semantica, e otterrebbe sempre la
    prima etichetta. Questo endpoint non assume niente.
    """
    text: str
    # {nome_task: {etichetta: descrizione}} — la descrizione puo' essere vuota
    tasks: Dict[str, Dict[str, str]]
    # vincoli opzionali, espressi in forma dichiarativa:
    #   {"tipo": "implies"|"iff"|"excludes", "a": [task, etichetta], "b": [task, etichetta]}
    vincoli: Optional[List[dict]] = None
    entita: Optional[Dict[str, str]] = None     # {tipo: descrizione} per la NER
    probabilita: bool = False


@app.post("/classify")
def classify(r: Generica):
    """Classificazione zero-shot su task arbitrari. Vedi [[gliner-service]]."""
    from gliner2.classification import ClassificationSchema
    from gliner2.classification import constraints as C

    schema = ClassificationSchema()
    mappe = {nome: _sicure(etichette) for nome, etichette in r.tasks.items()}
    for nome, originali in r.tasks.items():
        etichette = {p: _pulita(originali[e] or "") for p, e in mappe[nome].items()}
        # NON ordinare le etichette: l'ordine nel prompt cambia il risultato.
        # Una descrizione VUOTA non e' una descrizione: `_clean` la rifiuta e il
        # consumer si prende un 500 per aver fatto la cosa piu' naturale del
        # mondo, cioe' passare etichette nude. Se nessuna e' valorizzata si
        # passa la lista; se lo sono solo alcune, si tengono solo quelle.
        piene = {k: v for k, v in etichette.items() if (v or "").strip()}
        schema = schema.single(nome, piene if len(piene) == len(etichette)
                               else list(etichette))
    _OPS = {"implies": C.implies, "iff": C.iff, "excludes": C.excludes}
    if r.vincoli:
        espressioni = []
        for v in r.vincoli:
            op = _OPS.get(v.get("tipo"))
            if not op:
                continue
            espressioni.append(op((v["a"][0], _pulita(v["a"][1])), (v["b"][0], _pulita(v["b"][1]))))
        if espressioni:
            schema = schema.constrain(*espressioni)

    t0 = time.perf_counter()
    res = _classifica(r.text, schema, config=_CFG_LARGO)
    d = res.to_dict()
    out = {}
    for nome in r.tasks:
        m = mappe[nome]
        voce = {"value": m.get(d[nome]["value"], d[nome]["value"]), "confidence": d[nome]["confidence"]}
        if r.probabilita:
            voce["probabilities"] = {m.get(k, k): v for k, v in res.probabilities(nome).items()}
        out[nome] = voce
    if r.entita:
        if not NER_ATTIVA:
            out["entita"] = None
            out["avviso"] = ("NER spenta: serve un secondo modello in VRAM (+930 MiB). "
                             "Accendere con GLINER_NER_ENABLED=true nella unit, "
                             "dopo aver verificato che ci sia spazio sulla GPU.")
        else:
            out["entita"] = _estrattore().extract_entities(
                r.text, dict(r.entita), include_confidence=True)["entities"]
    out["ms"] = round((time.perf_counter() - t0) * 1000)
    return out


_ext = None

def _estrattore():
    """L'estrattore si carica solo se qualcuno chiede entita': e' un secondo
    modello in VRAM e la maggior parte dei consumer non ne ha bisogno."""
    global _ext
    if _ext is None:
        from gliner2 import AutoExtractor
        logger.info("carico l'estrattore per la NER")
        _ext = AutoExtractor.from_pretrained(MODELLO, map_location=DEVICE, quantize=True)
    return _ext


@app.get("/health")
def health():
    out = {"ok": _clf is not None, "model": MODELLO, "device": DEVICE, "ner": NER_ATTIVA}
    if DEVICE.startswith("cuda") and _clf is not None:
        import torch
        out["vram_mib"] = {"usati": torch.cuda.memory_allocated() >> 20,
                           "riservati": torch.cuda.memory_reserved() >> 20,
                           "picco": torch.cuda.max_memory_allocated() >> 20, "tetto": VRAM_MAX_MIB}
    return out
