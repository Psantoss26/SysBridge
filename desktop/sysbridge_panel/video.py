"""Decodificación del vídeo del móvil con GStreamer, hacia un Gdk.Paintable para un Gtk.Picture.

appsrc (H.264 Annex-B tal cual llega) ! h264parse ! decodificador ! videoconvert ! gtk4paintablesink,
sin sincronizar con el reloj: cada fotograma se pinta en cuanto se decodifica (menos retraso).
Se usa VA-API si está (vah264dec + vapostproc) y, si no, avdec_h264 con hilos por slice (los hilos
por fotograma añaden un fotograma de retraso).
"""

import gi

gi.require_version("Gst", "1.0")
from gi.repository import Gst  # noqa: E402

Gst.init(None)

CAPS = "video/x-h264,stream-format=byte-stream,alignment=nal"
DECODERS = (
    ("vah264dec", "vah264dec ! vapostproc ! video/x-raw"),
    ("avdec_h264", "avdec_h264 thread-type=slice"),
)


def decoder_chain() -> str | None:
    for element, chain in DECODERS:
        if Gst.ElementFactory.find(element) is not None and \
                (element != "vah264dec" or Gst.ElementFactory.find("vapostproc") is not None):
            return chain
    return None


def missing_text() -> str | None:
    """Qué falta para ver la pantalla, o None si está todo."""
    if Gst.ElementFactory.find("gtk4paintablesink") is None:
        return "Falta gtk4paintablesink: sudo apt install gstreamer1.0-gtk4"
    if Gst.ElementFactory.find("h264parse") is None:
        return "Falta h264parse: sudo apt install gstreamer1.0-plugins-bad"
    if decoder_chain() is None:
        return "Falta un decodificador H.264: sudo apt install gstreamer1.0-libav"
    return None


def webcam_device() -> str | None:
    """La cámara virtual de v4l2loopback llamada «SysBridge» (instalar.sh --webcam), o None."""
    import glob
    for name_file in sorted(glob.glob("/sys/class/video4linux/video*/name")):
        try:
            with open(name_file, encoding="utf-8") as f:
                if f.read().strip() == "SysBridge":
                    return "/dev/" + name_file.split("/")[-2]
        except OSError:
            continue
    return None


class VideoPipeline:
    """Una tubería por stream. `push()` se puede llamar desde cualquier hilo. Con [webcam] (ruta de
    /dev/videoN), además de verse, la imagen sale por esa cámara virtual para Meet, Zoom, OBS…"""

    def __init__(self, sink_name: str = "gtk4paintablesink", webcam: str | None = None):
        chain = decoder_chain()
        self.decoder = chain.split()[0]
        if webcam:
            out = (f"tee name=t t. ! queue leaky=downstream max-size-buffers=2 ! {sink_name} name=sink sync=false "
                   f"t. ! queue leaky=downstream max-size-buffers=2 ! videoconvert ! video/x-raw,format=YUY2 "
                   f"! v4l2sink device={webcam} sync=false")
        else:
            out = f"{sink_name} name=sink sync=false"
        self.pipeline = Gst.parse_launch(
            f"appsrc name=src is-live=true format=time do-timestamp=true caps={CAPS} "
            f"! h264parse ! {chain} ! videoconvert ! {out}")
        self.src = self.pipeline.get_by_name("src")
        self.sink = self.pipeline.get_by_name("sink")

    @property
    def paintable(self):
        return self.sink.get_property("paintable")

    def start(self) -> None:
        self.pipeline.set_state(Gst.State.PLAYING)

    def push(self, data: bytes) -> None:
        self.src.emit("push-buffer", Gst.Buffer.new_wrapped(data))

    def stop(self) -> None:
        self.src.emit("end-of-stream")
        self.pipeline.set_state(Gst.State.NULL)
