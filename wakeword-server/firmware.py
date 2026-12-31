"""Immagini firmware AtomS3R per l'aggiornamento via WiFi.

L'immagine arriva nella richiesta di aggiornamento (tools/ota.py) e resta in memoria: il
device la scarica subito dopo da /firmware/<sha256>.bin, su disco non serve niente.
"""
import hashlib
import struct
from collections import OrderedDict
from dataclasses import dataclass
from typing import Optional

PROJECT = "jarvis_atoms3r"
MAX_SIZE = 0x300000            # slot OTA (atoms3r-jarvis/partitions.csv)
_KEEP = 2                      # versioni tenute in memoria
_IMAGE_MAGIC = 0xE9
_DESC_OFFSET = 32              # header immagine (24) + header del primo segmento (8)
_DESC_MAGIC = 0xABCD5432


@dataclass
class Image:
    data: bytes
    version: str
    sha256: str


_images: "OrderedDict[str, Image]" = OrderedDict()


def _cstr(raw: bytes) -> str:
    return raw.split(b"\0", 1)[0].decode("ascii", "replace")


def add(data: bytes) -> Image:
    """Controlla che sia un firmware dell'Atom e lo mette in memoria. ValueError se non lo e'."""
    if len(data) > MAX_SIZE:
        raise ValueError("image larger than the OTA slot")
    if len(data) < _DESC_OFFSET + 256 or data[0] != _IMAGE_MAGIC:
        raise ValueError("not an ESP32 image")
    if struct.unpack_from("<I", data, _DESC_OFFSET)[0] != _DESC_MAGIC:
        raise ValueError("no app descriptor (bootloader or partial file?)")
    version = _cstr(data[_DESC_OFFSET + 16:_DESC_OFFSET + 48])
    project = _cstr(data[_DESC_OFFSET + 48:_DESC_OFFSET + 80])
    if project != PROJECT:
        raise ValueError(f"firmware of another project: {project!r}")

    image = Image(data, version, hashlib.sha256(data).hexdigest())
    _images[image.sha256] = image
    _images.move_to_end(image.sha256)
    while len(_images) > _KEEP:
        _images.popitem(last=False)
    return image


def get(sha256: str) -> Optional[Image]:
    return _images.get(sha256)
