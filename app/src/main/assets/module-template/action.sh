#!/system/bin/sh
if [ -z "$MODDIR" ]; then
    MODDIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
fi
SERVICE="$MODDIR/service.sh"

if [ -f "$SERVICE" ]; then
    . "$SERVICE"
else
    echo "[!] service.sh not found: $SERVICE"
fi

rm -f /data/data/com.google.android.gms/cache/pif.prop /data/data/com.google.android.gms/pif.prop \
    /data/data/com.google.android.gms/cache/pif.json /data/data/com.google.android.gms/pif.json

echo "Clean PIF done"
