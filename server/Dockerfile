FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONUNBUFFERED=1

RUN apt-get update && apt-get install -y --no-install-recommends \
        bluez ofono dbus pulseaudio pulseaudio-module-bluetooth pulseaudio-utils \
        python3 python3-pip iproute2 ca-certificates tini \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt /app/requirements.txt
RUN pip3 install --no-cache-dir --break-system-packages -r /app/requirements.txt

COPY bluetooth-main.conf /etc/bluetooth/main.conf
COPY dbus-callbridge.conf /etc/dbus-1/system.d/callbridge.conf
COPY pulse-system.pa /etc/pulse/system.pa
COPY pulse-client.conf /etc/pulse/client.conf
COPY entrypoint.sh /entrypoint.sh
COPY callbridge /app/callbridge
COPY bin/ /usr/local/bin/
RUN chmod +x /entrypoint.sh /usr/local/bin/* \
    && (usermod -aG bluetooth,audio pulse || true)

WORKDIR /app
VOLUME ["/data", "/var/lib/bluetooth"]
EXPOSE 8765

ENTRYPOINT ["/usr/bin/tini", "--", "/entrypoint.sh"]
