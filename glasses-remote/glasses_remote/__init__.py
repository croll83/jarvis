"""glasses-remote: telecomando di Jarvis per la Web App del Meta Ray-Ban Display.

Due porte in un solo processo:
- pubblica (dietro il tunnel Cloudflare): pagina statica, abbinamento, comandi firmati;
- privata (solo tailnet): WebSocket persistente del telefono.

Vedi README.md e TELECOMANDO.md.
"""

__version__ = "0.1.0"
