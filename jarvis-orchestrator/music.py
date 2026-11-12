"""Mappa stanza → player musicale e resolver, condivisi tra il fast-path del
router (main.py) e i tool per l'AI agent (tools_api.py).

Soundbar salotto = player MASS nativo (media_player.soundbar_salotto_2 dal 12/11/2026:
MA lo ha ricreato e il _5 non esiste piu'); le altre stanze sono Echo esposti in HA
dal provider alexa di Music Assistant; "ovunque" è il gruppo che suona in tutta
la casa.
"""

MUSIC_PLAYERS = {
    "wagmi": {
        "salotto": "media_player.soundbar_salotto_2",
        "soggiorno": "media_player.soundbar_salotto_2",
        "zona giorno": "media_player.soundbar_salotto_2",
        "ufficio": "media_player.echo_ufficio_2",
        "cameretta": "media_player.echo_cameretta_2",
        "camera": "media_player.echo_camera_2",
        "depandance": "media_player.echo_depandance_2",
        "ovunque": "media_player.ovunque_2",
        "tutta la casa": "media_player.ovunque_2",
        "casa": "media_player.ovunque_2",
        None: "media_player.soundbar_salotto_2",
    },
    # Albani: music_assistant.play_media vuole un player di Music Assistant. Fino al
    # 12/11/2026 qui c'erano entita' alexa_media e samsungtv_smart, che MA rifiuta.
    # Soggiorno = player MA della Bose (Chromecast/AirPlay scelti da MA); cucina = AirPlay
    # della TV. Gli Echo (camera, cameretta, box) suonano solo quando la skill Alexa di
    # Albani (CT 200) sara' aggiornata: oggi il provider alexa di MA non completa il load.
    "albani20": {
        "soggiorno": "media_player.soundbar_lettore_multimediale_2",
        "salotto": "media_player.soundbar_lettore_multimediale_2",
        "zona giorno": "media_player.soundbar_lettore_multimediale_2",
        "cameretta": "media_player.echo_dot_giorgio",
        "camera": "media_player.radiosveglia",
        "box": "media_player.echo_dot_garage",
        "garage": "media_player.echo_dot_garage",
        "cucina": "media_player.airplay_tv_cucina",
        "ovunque": "media_player.tutta_casa",
        "tutta la casa": "media_player.tutta_casa",
        "casa": "media_player.tutta_casa",
        None: "media_player.soundbar_lettore_multimediale_2",
    },
}


def resolve_music_player(location: str, room_text: str | None) -> tuple[str | None, str]:
    """Room text → (player entity_id, label). Longest-key match wins so
    'cameretta' non viene catturata da 'camera'."""
    players = MUSIC_PLAYERS.get(location, {})
    if not players:
        return None, ""
    rt = (room_text or "").strip().lower()
    if rt:
        for key in sorted((k for k in players if k), key=len, reverse=True):
            if key in rt or rt in key:
                return players[key], key
    return players.get(None), "salotto"
