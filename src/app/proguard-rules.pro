# Правила R8 для релизной сборки.
#
# Общий файл optimize.txt уже умеет выкидывать лишнее; здесь только то, что
# ломается при minify в нашем стеке (OkHttp, kotlinx.serialization, Markwon).

# --- OkHttp -------------------------------------------------------------
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.apache.http.**
-dontwarn android.net.NetworkCapabilities
-dontwarn android.net.NetworkDetails

# --- kotlinx.serialization ---------------------------------------------
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations, AnnotationDefault
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
# Модели ACP сериализуются рефлексией только в тестах, в рантайме сериализаторы
# сгенерированы плагином, но на всякий случай держим @Serializable-классы целыми.
-keep,includedescriptorclasses class app.goose.acp.**$$serializer { *; }
-keepclassmembers class app.goose.acp.** {
    *** Companion;
    *** INSTANCE;
}

# --- Markwon / commonmark ----------------------------------------------
-dontwarn io.noties.markwon.**
-keep class org.commonmark.** { *; }

# --- View Binding -------------------------------------------------------
-keep class app.goose.mobile.databinding.** { *; }

# Стектрейсы читаемые (иначе в bug-репортах с телефона не разобрать)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
