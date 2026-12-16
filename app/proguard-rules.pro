# R8 activé : le gros du poids (icônes Material inutilisées, code mort
# des bibliothèques) part. On garde les noms des classes de l'app et des
# modèles sérialisés pour ne rien casser en réflexion/sérialisation.
-keepattributes *Annotation*
-keep class com.botillon.flowscribe.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep class com.google.crypto.tink.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
