# R8 only shrinks and optimizes the bundled libraries. Nothing is renamed: the project is open source,
# crash logs stay readable, and class names looked up in SystemUI by string
# ("kotlin.Lazy", "kotlinx.coroutines.flow.StateFlow") can never be rewritten to a renamed copy.
-dontobfuscate

-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions
-keepattributes SourceFile,LineNumberTable

# Entry point named in assets/xposed_init; LSPosed creates it by reflection.
-keep class io.github.hyperpill.hook.MainHook { *; }

# Everything else in the module: hook callbacks, the config receiver, custom views, and the
# reflection helpers (SystemUiReflectionCache, FodSensorLocator, HyperGlassMaterial, ClockScrubInvoker).
-keep class io.github.hyperpill.** { *; }
