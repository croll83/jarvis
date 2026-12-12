"""glasses-remote: telecomando di Jarvis per la Web App del Meta Ray-Ban Display.

Due porte in un solo processo:
- pubblica (dietro il tunnel Cloudflare): pagina statica, abbinamento, comandi firmati;
- privata (solo tailnet): richieste HTTP del telefono (registrazione FCM, ack, abbinamento).

Il telefono si sveglia con Firebase Cloud Messaging (HTTP v1).

Vedi README.md e TELECOMANDO.md.
"""

__version__ = "0.2.0"
