# R8 activé : le gros du poids (icônes Material inutilisées, code mort
# des bibliothèques) part. On garde les noms des classes de l'app et des
# modèles sérialisés pour ne rien casser en réflexion/sérialisation.
-keepattributes *Annotation*
-keep class com.botillon.flowscribe.** { *; }
-keep class kotlinx.serialization.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
# Tink (via security-crypto) référence des classes optionnelles absentes
# de l'APK : R8 doit les ignorer, elles ne sont jamais appelées.
-dontwarn com.google.api.client.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.joda.time.**
-dontwarn com.google.crypto.tink.**
