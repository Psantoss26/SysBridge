# R8 de la APK de release. Casi todo se referencia desde el manifiesto (actividades, servicios,
# receptores, mosaicos, widget) y R8 lo conserva solo. Lo que se busca por reflexión:

# Glance crea los ActionCallback del widget por su nombre de clase.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { <init>(); }

# Sin @Serializable en el proyecto: kotlinx.serialization se usa solo con JsonObject (sin reflexión).
-dontwarn kotlinx.serialization.**
