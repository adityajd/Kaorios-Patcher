SKIPUNZIP=0

ui_print() {
  echo "$1"
}

FRAMEWORK_JAR="$MODPATH/system/framework/framework.jar"
LIBKAORI_64="$MODPATH/system/lib64/libkaoripif.so"
LIBKAORI_32="$MODPATH/system/lib/libkaoripif.so"

ui_print " "
ui_print "KaoriosToolbox Module"
ui_print "────────────────────────────"

if [ ! -f "$FRAMEWORK_JAR" ]; then
  ui_print "❌ ERROR: framework.jar not found in the module!"
  ui_print "➡️  Please verify the module structure."
  abort
fi

FILE_SIZE=$(stat -c %s "$FRAMEWORK_JAR" 2>/dev/null)

if [ -z "$FILE_SIZE" ] || [ "$FILE_SIZE" -eq 0 ]; then
  ui_print "❌ ERROR: framework.jar is a 0 KB template file"
  ui_print " "
  ui_print "➡️  INSTRUCTIONS:"
  ui_print "   1. Extract the module ZIP"
  ui_print "   2. Replace the file at:"
  ui_print "      system/framework/framework.jar"
  ui_print "   3. Repack the ZIP and flash again"
  ui_print " "
  ui_print "⛔ Installation aborted"
  abort
fi

ui_print "✅ framework.jar is valid."

if [ -d "$MODPATH/system/framework" ]; then
  set_perm_recursive "$MODPATH/system/framework" 0 0 0755 0644
  chcon -R u:object_r:system_file:s0 "$MODPATH/system/framework" 2>/dev/null || true
fi
if [ -d "$MODPATH/system/etc/permissions" ]; then
  set_perm_recursive "$MODPATH/system/etc/permissions" 0 0 0755 0644
  chcon -R u:object_r:system_file:s0 "$MODPATH/system/etc/permissions" 2>/dev/null || true
fi
if [ -d "$MODPATH/system/lib64" ]; then
  set_perm_recursive "$MODPATH/system/lib64" 0 0 0755 0644
  chcon -R u:object_r:system_file:s0 "$MODPATH/system/lib64" 2>/dev/null || true
fi
if [ -d "$MODPATH/system/lib" ]; then
  set_perm_recursive "$MODPATH/system/lib" 0 0 0755 0644
  chcon -R u:object_r:system_file:s0 "$MODPATH/system/lib" 2>/dev/null || true
fi
if [ -d "$MODPATH/system/priv-app" ]; then
  set_perm_recursive "$MODPATH/system/priv-app" 0 0 0755 0644
  chcon -R u:object_r:system_file:s0 "$MODPATH/system/priv-app" 2>/dev/null || true
  ui_print "✅ KaoriosToolbox priv-app installed."
fi

if [ -f "$LIBKAORI_64" ] || [ -f "$LIBKAORI_32" ]; then
  ui_print "✅ Native PIF libraries installed."
fi

# Note: do NOT source service.sh during installation; service.sh waits for
# sys.boot_completed=1 and is executed automatically at boot by Magisk/KernelSU.

# Clean up any leftover files from previous deprecated methods
rm -f /data/data/com.google.android.gms/cache/pif.prop /data/data/com.google.android.gms/pif.prop \
    /data/data/com.google.android.gms/cache/pif.json /data/data/com.google.android.gms/pif.json
rm -rf /data/system/package_cache/*
