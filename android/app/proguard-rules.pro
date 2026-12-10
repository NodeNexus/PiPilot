# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions
-keepclassmembers @kotlinx.serialization.Serializable class ** { *** Companion; *** serializer(...); }
-keep,includedescriptorclasses class ai.pipilot.**$$serializer { *; }
# Retrofit interfaces
-keep,allowobfuscation interface ai.pipilot.data.remote.** { *; }
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
