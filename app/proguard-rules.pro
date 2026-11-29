# Keep native methods
-keepclassmembers class * {
    native <methods>;
}

# Keep classes that are used as a parameter type of methods that are also marked as keep
# to preserve changing those methods' signature.
-keep class helium314.keyboard.latin.dictionary.Dictionary
-keep class helium314.keyboard.latin.NgramContext
-keep class helium314.keyboard.latin.makedict.ProbabilityInfo

# after upgrading to gradle 8, stack traces contain "unknown source"
-keepattributes SourceFile,LineNumberTable
-dontobfuscate

# run by the Mousarchy server through app_process
-keep class helium314.keyboard.latin.MousarchyLayout { public static void main(java.lang.String[]); }

# sherpa-onnx (ParakeetDictation): its native code reads the fields of the configurations and creates the results
-keep class com.k2fsa.sherpa.onnx.** { *; }
