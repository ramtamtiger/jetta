# Protobuf-style keep rules are not needed here; the app ships no serialization
# frameworks. Keep the accessibility service and the foreground service, which are
# instantiated by the system through their manifest entries.
-keep class dev.carbridge.jetabridge.core.mirror.MirrorTouchService { *; }
-keep class dev.carbridge.jetabridge.LinkService { *; }

# Room generated implementations.
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**
