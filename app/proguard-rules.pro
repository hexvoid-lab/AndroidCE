# Keep native methods + классы, которые запускаются в root-процессе через app_process
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.smith.ce.NativeBridge { *; }
-keep class com.smith.ce.RootServer { *; }
