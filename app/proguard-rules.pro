# Keep Room database entities, DAOs, and generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }

# Keep AccessibilityService, TileService, BroadcastReceivers, Application, and Activities
-keep public class * extends android.app.Application
-keep public class * extends android.app.Activity
-keep public class * extends android.accessibilityservice.AccessibilityService
-keep public class * extends android.service.quicksettings.TileService
-keep public class * extends android.content.BroadcastReceiver

# Keep application domain, service, and utility classes intact for deterministic runtime behavior
-keep class io.github.ahmadzmvd.catchapp.data.** { *; }
-keep class io.github.ahmadzmvd.catchapp.domain.** { *; }
-keep class io.github.ahmadzmvd.catchapp.service.** { *; }
-keep class io.github.ahmadzmvd.catchapp.notification.** { *; }
-keep class io.github.ahmadzmvd.catchapp.util.** { *; }
-keep class io.github.ahmadzmvd.catchapp.security.** { *; }
-keep class io.github.ahmadzmvd.catchapp.telegram.** { *; }
-keep class io.github.ahmadzmvd.catchapp.music.** { *; }

# Keep Kotlin Coroutines & StateFlow internals
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.flow.**

-keep class io.github.ahmadzmvd.catchapp.work.CatchWorkerFactory { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
