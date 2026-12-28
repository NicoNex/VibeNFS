# Open source: shrink and optimize, but keep names so crash logs read as-is.
-dontobfuscate

# Constructed only from nfs_jni.c. Any signature: a stale one here strips the constructor silently
# and libvibenfs.so then refuses to load, in release builds only.
-keep class dev.vibenfs.nfs.NfsEntry { <init>(...); }
-keep class dev.vibenfs.nfs.StaleHandleException { <init>(...); }
-keep class dev.vibenfs.nfs.ConnectionLostException { <init>(...); }

# Glance instantiates widget actions by reflection from the class name in the click intent.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { <init>(); }
