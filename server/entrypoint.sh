#!/bin/bash
# Starts the private D-Bus, BlueZ, obexd (texts), oFono and PulseAudio, then the Tandem service.
set -e

mkdir -p /run/dbus /run/pulse /data /var/lib/bluetooth
rm -f /run/dbus/pid /run/dbus/system_bus_socket
chown pulse:pulse /run/pulse || true

echo "[tandem] starting dbus"
dbus-daemon --system --fork

if ! ls /sys/class/bluetooth/ 2>/dev/null | grep -q hci; then
  echo "[tandem] WARNING: no Bluetooth adapter found (/sys/class/bluetooth is empty)."
  echo "[tandem] Plug in a USB Bluetooth dongle and restart the container."
fi

# obexd (Bluetooth texts) uses a D-Bus "session" bus.
export DBUS_SESSION_BUS_ADDRESS=unix:path=/run/dbus/session_bus_socket
rm -f /run/dbus/session_bus_socket
dbus-daemon --session --address="$DBUS_SESSION_BUS_ADDRESS" --fork --nopidfile

echo "[tandem] starting bluetoothd (calls, texts and notifications; no A2DP so the iPhone never sends music here)"
/usr/libexec/bluetooth/bluetoothd --noplugin=sap,a2dp,avrcp,network,input,hog,midi &
sleep 2

echo "[tandem] starting obexd (texts)"
mkdir -p /tmp/obex && /usr/libexec/bluetooth/obexd -n -r /tmp/obex &
sleep 1

echo "[tandem] starting ofonod"
/usr/sbin/ofonod -n --noplugin=dun_gw_bluez5,hfp_ag_bluez5 &
sleep 1

echo "[tandem] starting pulseaudio"
pulseaudio --system --disallow-exit --disallow-module-loading=false \
  --exit-idle-time=-1 --log-target=stderr --log-level=notice &
sleep 2

bluetoothctl power on >/dev/null 2>&1 || true

echo "[tandem] starting bridge"
exec python3 -m tandem
