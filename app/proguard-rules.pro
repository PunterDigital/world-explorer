# Keep osmdroid classes — accessed via reflection in some configurations.
# They may be optimised, or the rule below would leave their log lines in.
-keep,allowoptimization class org.osmdroid.** { *; }
-dontwarn org.osmdroid.**

# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# osmdroid logs the map tiles it loads, which is the area on screen, so release
# builds log nothing through these (#7631). Our own update problems go through
# Log.println (UpdateLog.kt). scripts/check-apk-logs.mjs checks the APK in CI.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}
