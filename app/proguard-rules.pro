# kotlinx.serialization: сохраняем сериализаторы классов API
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class com.stayconnect.app.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.stayconnect.app.**$$serializer { *; }
# Tink подтягивает необязательные зависимости, которых нет в приложении
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn com.google.api.client.**
-dontwarn org.joda.time.**
