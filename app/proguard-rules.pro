# sherpa-onnx JNI instantiates configuration and result classes by their JVM names.
-keep class com.k2fsa.sherpa.onnx.** { *; }
# Preserve diagnostic positions and runtime annotations used by the Claude SDK.
-keepattributes SourceFile,LineNumberTable,Signature,*Annotation*,InnerClasses,EnclosingMethod
-keep class com.anthropic.models.** { *; }
-keep class com.anthropic.core.** { *; }
-keepclassmembers class * {
    @com.fasterxml.jackson.annotation.* <fields>;
    @com.fasterxml.jackson.annotation.* <methods>;
}
# victools' JVM-only generic type inspection requires these two JDK APIs absent
# on Android. AnthropicSession supplies Tool.InputSchema directly, never via
# class reflection. Do not suppress other missing-class diagnostics.
-dontwarn java.lang.reflect.AnnotatedType
-dontwarn java.lang.reflect.AnnotatedParameterizedType
