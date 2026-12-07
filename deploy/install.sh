#!/bin/sh
# Install or upgrade whiterose on a Raspberry Pi (or any systemd Linux).
#
#   sudo ./install.sh whiterose.jar
#
# Run from the directory holding this script, whiterose.service,
# whiterose.env.example and device-names.example.txt. Idempotent: an upgrade
# replaces the jar and the unit, and never touches /etc/whiterose/whiterose.env,
# /etc/whiterose/device-names.txt or the database.
set -eu

JAR=${1:-whiterose.jar}
HERE=$(cd "$(dirname "$0")" && pwd)
ENV_FILE=/etc/whiterose/whiterose.env

if [ "$(id -u)" -ne 0 ]; then
  echo "Run as root: sudo $0 $*" >&2
  exit 1
fi
if [ ! -f "$JAR" ]; then
  echo "No jar at $JAR. Build it with 'make uberjar' and copy target/whiterose.jar here." >&2
  exit 1
fi

# Java 17 or newer.
if ! command -v java >/dev/null 2>&1; then
  echo "Java is missing. Install it with: sudo apt install openjdk-17-jre-headless" >&2
  exit 1
fi
JAVA_MAJOR=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p' | cut -d. -f1)
if [ "${JAVA_MAJOR:-0}" -lt 17 ]; then
  echo "Java $JAVA_MAJOR found; whiterose needs 17 or newer." >&2
  exit 1
fi

# Service user: no login shell, no home.
if ! id whiterose >/dev/null 2>&1; then
  useradd --system --no-create-home --shell /usr/sbin/nologin whiterose
fi

install -d -m 0755 /opt/whiterose
install -m 0644 "$JAR" /opt/whiterose/whiterose.jar

# Settings: created once from the example, readable by the service only.
install -d -m 0750 -o root -g whiterose /etc/whiterose
if [ ! -f "$ENV_FILE" ]; then
  install -m 0640 -o root -g whiterose "$HERE/whiterose.env.example" "$ENV_FILE"
  CREATED_ENV=1
fi

# Device names: created once, edited by hand, re-read on every ingest run.
if [ ! -f /etc/whiterose/device-names.txt ]; then
  install -m 0640 -o root -g whiterose "$HERE/device-names.example.txt" /etc/whiterose/device-names.txt
fi

install -m 0644 "$HERE/whiterose.service" /etc/systemd/system/whiterose.service
systemctl daemon-reload

if [ "${CREATED_ENV:-0}" = 1 ]; then
  echo "Created $ENV_FILE. Edit it (Pi-hole URL, passwords), then run:"
  echo "  sudo systemctl enable --now whiterose"
else
  systemctl enable whiterose >/dev/null
  systemctl restart whiterose
  echo "whiterose restarted. Logs: journalctl -u whiterose -f"
fi
