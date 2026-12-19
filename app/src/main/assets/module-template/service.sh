#!/system/bin/sh

until [ "$(getprop sys.boot_completed)" = "1" ]; do
    sleep 1
done

find_resetprop() {
    if command -v resetprop >/dev/null 2>&1; then
        command -v resetprop
        return 0
    fi
    for p in /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop /data/adb/ap/bin/resetprop; do
        if [ -x "$p" ]; then
            echo "$p"
            return 0
        fi
    done
    return 1
}

RESETPROP=$(find_resetprop)
if [ -z "$RESETPROP" ]; then
    echo "[!] Not found resetprop"
    return 0 2>/dev/null || exit 0
fi

PROPERTIES="
ro.boot.verifiedbootstate=green
ro.boot.veritymode=enforcing
vendor.boot.vbmeta.device_state=locked
ro.crypto.state=encrypted
ro.secureboot.lockstate=locked
ro.boot.flash.locked=1
ro.boot.vbmeta.device_state=locked
ro.boot.selinux=enforcing
sys.oem_unlock_allowed=0
ro.boot.veritymode.managed=yes
ro.debuggable=0
ro.force.debuggable=0
ro.secure=1
vendor.boot.verifiedbootstate=green
"

OEM_PROPERTIES="
ro.boot.warranty_bit=0
ro.vendor.boot.warranty_bit=0
ro.vendor.warranty_bit=0
ro.warranty_bit=0
ro.boot.realmebootstate=green
ro.boot.realme.lockstate=1
"

echo "=== SET PROPERTIES ==="
for item in $PROPERTIES; do
    key="${item%%=*}"
    val="${item#*=}"
    "$RESETPROP" -n "$key" "$val"
done

for item in $OEM_PROPERTIES; do
    key="${item%%=*}"
    val="${item#*=}"
    if [ -n "$(getprop "$key")" ]; then
        "$RESETPROP" -n "$key" "$val"
    fi
done

echo "Done!"
echo ""

echo "=== GETPROP ==="
for item in $PROPERTIES $OEM_PROPERTIES; do
    key="${item%%=*}"
    current_val=$(getprop "$key")
    if [ -z "$current_val" ]; then
        echo "[-] $key : (empty)"
    else
        echo "[+] $key : $current_val"
    fi
done
