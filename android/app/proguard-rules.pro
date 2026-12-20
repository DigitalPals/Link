# Linphone SDK: JNI calls into these classes by name.
-keep class org.linphone.** { *; }
-dontwarn org.linphone.**

# kotlinx.serialization: keep generated serializers of the API models.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class nl.digitalpals.link.** {
    *** Companion;
}
-keepclasseswithmembers class nl.digitalpals.link.** {
    kotlinx.serialization.KSerializer serializer(...);
}
