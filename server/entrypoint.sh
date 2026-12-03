#!/bin/bash
# Starts the private D-Bus, BlueZ, oFono and PulseAudio, then the CallBridge service.
set -e

mkdir -p /run/dbus /run/pulse /data /var/lib/bluetooth
rm -f /run/dbus/pid /run/dbus/system_bus_socket
chown pulse:pulse /run/pulse || true

echo "[callbridge] starting dbus"
dbus-daemon --system --fork

if ! ls /sys/class/bluetooth/ 2>/dev/null | grep -q hci; then
  echo "[callbridge] WARNING: no Bluetooth adapter found (/sys/class/bluetooth is empty)."
  echo "[callbridge] Plug in a USB Bluetooth dongle and restart the container."
fi

echo "[callbridge] starting bluetoothd (HFP only, no A2DP so the iPhone never sends music here)"
/usr/libexec/bluetooth/bluetoothd --noplugin=sap,a2dp,avrcp,network,input,hog,midi &
sleep 2

echo "[callbridge] starting ofonod"
/usr/sbin/ofonod -n --noplugin=dun_gw_bluez5,hfp_ag_bluez5 &
sleep 1

echo "[callbridge] starting pulseaudio"
pulseaudio --system --disallow-exit --disallow-module-loading=false \
  --exit-idle-time=-1 --log-target=stderr --log-level=notice &
sleep 2

bluetoothctl power on >/dev/null 2>&1 || true

echo "[callbridge] starting bridge"
exec python3 -m callbridge
