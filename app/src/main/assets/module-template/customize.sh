SKIPUNZIP=0

if ! command -v ui_print >/dev/null 2>&1; then
  ui_print() {
    echo "$1"
  }
fi

fail_install() {
  if [ -n "$1" ]; then
    ui_print "$1"
  fi
  if command -v abort >/dev/null 2>&1; then
    abort
  fi
  exit 1
}

FRAMEWORK_DIR="$MODPATH/system/framework"
LIBKAORI_64="$MODPATH/system/lib64/libkaoripif.so"
LIBKAORI_32="$MODPATH/system/lib/libkaoripif.so"

ui_print " "
ui_print "KaoriosToolbox Module"
ui_print "────────────────────────────"

if [ ! -d "$FRAMEWORK_DIR" ]; then
  ui_print "❌ ERROR: system/framework directory not found in the module!"
  ui_print "➡️  Please verify the module structure."
  fail_install
fi

JAR_COUNT=0
for JAR_FILE in "$FRAMEWORK_DIR"/*.jar; do
  [ -f "$JAR_FILE" ] || continue
  JAR_NAME=$(basename "$JAR_FILE")
  FILE_SIZE=$(stat -c %s "$JAR_FILE" 2>/dev/null || wc -c < "$JAR_FILE" 2>/dev/null)
  if [ -z "$FILE_SIZE" ] || [ "$FILE_SIZE" -eq 0 ]; then
    ui_print "❌ ERROR: $JAR_NAME is a 0 KB template file"
    ui_print " "
    ui_print "➡️  INSTRUCTIONS:"
    ui_print "   1. Extract the module ZIP"
    ui_print "   2. Replace the file at:"
    ui_print "      system/framework/$JAR_NAME"
    ui_print "   3. Repack the ZIP and flash again"
    ui_print " "
    fail_install "⛔ Installation aborted"
  fi
  ui_print "✅ $JAR_NAME is valid (${FILE_SIZE} bytes)."
  JAR_COUNT=$((JAR_COUNT + 1))
done

if [ "$JAR_COUNT" -eq 0 ]; then
  ui_print "❌ ERROR: No framework JAR found in system/framework!"
  ui_print "➡️  Please verify the module structure."
  fail_install
fi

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
rm -rf /data/dalvik-cache/arm64/system@framework@* /data/dalvik-cache/arm64/system_ext@framework@*
rm -rf /data/dalvik-cache/arm/system@framework@* /data/dalvik-cache/arm/system_ext@framework@*
rm -rf /data/misc/apexdata/com.android.art/dalvik-cache/arm64/system@framework@* /data/misc/apexdata/com.android.art/dalvik-cache/arm64/system_ext@framework@*
rm -rf /data/misc/apexdata/com.android.art/dalvik-cache/arm/system@framework@* /data/misc/apexdata/com.android.art/dalvik-cache/arm/system_ext@framework@*
