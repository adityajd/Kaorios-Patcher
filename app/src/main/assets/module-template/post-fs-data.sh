#!/system/bin/sh
resetprop=$(find /data/adb -name "resetprop" 2>/dev/null | head -n 1)
if [ -z "$resetprop" ]; then
    resetprop=resetprop
fi

PROPERTIES="
ro.boot.verifiedbootstate=green
ro.boot.veritymode=enforcing
ro.boot.veritymode.managed=yes
ro.boot.flash.locked=1
ro.boot.vbmeta.device_state=locked
vendor.boot.vbmeta.device_state=locked
vendor.boot.verifiedbootstate=green
ro.secureboot.lockstate=locked
ro.boot.selinux=enforcing
sys.oem_unlock_allowed=0
ro.debuggable=0
ro.force.debuggable=0
ro.secure=1
ro.boot.warranty_bit=0
ro.vendor.boot.warranty_bit=0
ro.vendor.warranty_bit=0
ro.warranty_bit=0
ro.boot.realmebootstate=green
ro.boot.realme.lockstate=1
"

for item in $PROPERTIES; do
    key="${item%%=*}"
    val="${item#*=}"
    $resetprop -n "$key" "$val"
done
