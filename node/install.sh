#!/usr/bin/env sh
set -eu

# WhineChat headless Linux node installer.
# Always inspect this script and verify SHA256SUMS.txt before running as root.
# Usage:
#   sudo sh node/install.sh --binary ./whinechat-node --config node/config.example.toml [--sha256sums SHA256SUMS.txt]

BINARY=""
CONFIG="node/config.example.toml"
SUMS=""
SIG=""
PUBKEY=""
UNIT="node/systemd/whinechat-node.service"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --binary) BINARY="$2"; shift 2 ;;
    --config) CONFIG="$2"; shift 2 ;;
    --sha256sums) SUMS="$2"; shift 2 ;;
    --sig) SIG="$2"; shift 2 ;;
    --pubkey) PUBKEY="$2"; shift 2 ;;
    --unit) UNIT="$2"; shift 2 ;;
    *) echo "Unknown flag: $1" >&2; exit 1 ;;
  esac
done

if [ -z "$BINARY" ] || [ ! -f "$BINARY" ]; then
  echo "Provide --binary <path-to-whinechat-node>" >&2
  exit 1
fi

if [ -n "$SUMS" ] && [ -f "$SUMS" ]; then
  sha256sum -c "$SUMS" --ignore-missing
fi

if [ -n "$SIG" ] && [ -n "$PUBKEY" ] && [ -f "$SIG" ] && [ -f "$PUBKEY" ]; then
  openssl pkeyutl -verify -pubin -inkey "$PUBKEY" -rawin -in "${SUMS:-$BINARY}" -sigfile "$SIG"
fi

if ! id -u whinechat >/dev/null 2>&1; then
  useradd --system --no-create-home --shell /usr/sbin/nologin whinechat
fi

install -d -o whinechat -g whinechat -m 0700 /var/lib/whinechat
install -d -o root -g whinechat -m 0750 /etc/whinechat
install -m 0755 "$BINARY" /usr/local/bin/whinechat-node

if [ ! -f /etc/whinechat/config.toml ] && [ -f "$CONFIG" ]; then
  install -o root -g whinechat -m 0640 "$CONFIG" /etc/whinechat/config.toml
fi

if [ -f "$UNIT" ]; then
  install -m 0644 "$UNIT" /etc/systemd/system/whinechat-node.service
  systemctl daemon-reload
  systemctl enable --now whinechat-node.service
fi

echo "Installed WhineChat node. Check status with: whinechat-node status"
echo "Pair with Android app using: sudo -u whinechat whinechat-node pair"
