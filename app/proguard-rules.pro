# Keep coroutine and Compose runtime classes intact
-dontwarn java.lang.invoke.StringConcatFactory

# Keep Shizuku UserService and AIDL interfaces intact for binder instantiation
-keep class org.wonderful.kernelmanager.root.ShizukuShellService { *; }
-keep class org.wonderful.kernelmanager.root.IShizukuShellService** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
