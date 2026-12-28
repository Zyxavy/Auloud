# The separate PDF1 test APK calls app classes directly. Preserve those entry
# points only for the isolated performance package, never for distribution.
-keep,allowoptimization class app.auloud.player.** { *; }
-keep,allowoptimization interface app.auloud.player.** { *; }
# The test APK also calls these dependency APIs that R8 cannot see from the app.
-keep,allowoptimization class androidx.tracing.** { *; }
-keep,allowoptimization class androidx.room.** { *; }
-keep,allowoptimization class kotlin.** { *; }
-keep,allowoptimization class kotlinx.coroutines.** { *; }
-keep,allowoptimization class com.tom_roush.pdfbox.** { *; }
