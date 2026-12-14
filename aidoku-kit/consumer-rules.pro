# Keep JNI bridge classes and host ABI callbacks invoked from native WAMR code
-keep class com.aidokukit.runtime.WamrEngine { *; }
-keep class com.aidokukit.abi.AidokuHostBridge { *; }
-keep class com.aidokukit.model.** { *; }
