"""Envío de archivos entre el móvil y el PC: nombres seguros."""

import unicodedata

NAME_MAX_BYTES = 200
FALLBACK_NAME = "archivo"
# Controles (Cc), formato (Cf, p. ej. U+202E que falsea extensiones), sustitutos sueltos (Cs) y separadores de línea/párrafo.
QUITAR = {"Cc", "Cf", "Cs", "Zl", "Zp"}
EXT_MAX = 16  # largo máximo (con el punto) de lo que se trata como extensión


def clean_name(name: str) -> str:
    """Deja solo un nombre de archivo sin ruta, sin controles y que cabe en NAME_MAX_BYTES."""
    name = name.rsplit("/", 1)[-1]
    name = "".join(c for c in name if unicodedata.category(c) not in QUITAR)
    name = name.lstrip(". ")
    if len(name.encode()) > NAME_MAX_BYTES:
        root, dot, ext = name.rpartition(".")
        if not dot or not root or len(ext) + 1 > EXT_MAX:
            root, ext = name, ""
        else:
            ext = "." + ext
        # Se recorta la raíz por caracteres, así nunca se parte un carácter UTF-8.
        while root and len((root + ext).encode()) > NAME_MAX_BYTES:
            root = root[:-1]
        name = root + ext
    return name or FALLBACK_NAME
