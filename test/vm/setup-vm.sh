#!/usr/bin/env bash
set -euo pipefail

cd ~/mc/folia
cat > eula.txt <<'EOF'
eula=true
EOF

cat > server.properties <<'EOF'
server-port=25566
server-ip=127.0.0.1
online-mode=false
level-type=minecraft\:flat
spawn-monsters=false
spawn-animals=false
generate-structures=false
view-distance=3
simulation-distance=3
max-players=150
white-list=false
enforce-whitelist=false
difficulty=peaceful
motd=ConnHold Folia 26.3 TestVM
EOF

mkdir -p config
cat > config/paper-global.yml <<'EOF'
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: 'connhold-vm'
EOF

cd ~/mc/velocity
printf 'connhold-vm' > forwarding.secret
cat > velocity.toml <<'EOF'
config-version = "2.7"
bind = "0.0.0.0:25565"
motd = "ConnHold TestVM (Folia 26.3 + VC 4.4.0)"
show-max-players = 150
online-mode = false
force-key-authentication = false
prevent-client-proxy-connections = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
announce-forge = false
kick-existing-players = false
ping-passthrough = "DISABLED"
enable-player-address-logging = true

[servers]
lobby = "127.0.0.1:25566"
try = ["lobby"]

[forced-hosts]

[advanced]
compression-threshold = 256
compression-level = -1
login-ratelimit = 0
connection-timeout = 5000
read-timeout = 30000
haproxy-protocol = false
tcp-fast-open = false
bungee-plugin-message-channel = true
show-ping-requests = false
failover-on-unexpected-server-disconnect = true
announce-proxy-commands = true
log-command-executions = false
log-player-connections = true
accepts-transfers = false

[query]
enabled = false
port = 25565
map = "Velocity"
show-plugins = false
EOF

cat > ~/mc/fault.sh <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
DEV="${DEV:-ens160}"
CMD="${1:-status}"

clear_all() {
  pkill -f "CONNHOLD_AUTOCLEAR=1" 2>/dev/null || true
  pkill -f "connhold-autoclear" 2>/dev/null || true
  sudo tc qdisc del dev "$DEV" root 2>/dev/null || true
  sudo iptables -D INPUT -j CONNHOLD_IN 2>/dev/null || true
  sudo iptables -D OUTPUT -j CONNHOLD_OUT 2>/dev/null || true
  sudo iptables -F CONNHOLD_IN 2>/dev/null || true
  sudo iptables -F CONNHOLD_OUT 2>/dev/null || true
  sudo iptables -X CONNHOLD_IN 2>/dev/null || true
  sudo iptables -X CONNHOLD_OUT 2>/dev/null || true
}

auto_clear() {
  local sec="$1"
  if [ "$sec" -gt 120 ]; then sec=120; fi
  setsid -f bash -c "CONNHOLD_AUTOCLEAR=1 sleep $sec && /home/connhold/mc/fault.sh clear >/dev/null 2>&1" >/dev/null 2>&1 </dev/null
}

setup_netem_bands() {
  local delay="$1" jitter="$2" loss="$3"
  sudo tc qdisc add dev "$DEV" root handle 1: prio bands 3 priomap 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0
  if [ "$loss" != "0" ]; then
    sudo tc qdisc add dev "$DEV" parent 1:3 handle 30: netem delay "${delay}ms" "${jitter}ms" loss "${loss}%"
  else
    sudo tc qdisc add dev "$DEV" parent 1:3 handle 30: netem delay "${delay}ms" "${jitter}ms"
  fi
}

filter_port() {
  local port="$1"
  sudo tc filter add dev "$DEV" protocol ip parent 1:0 prio 1 u32 match ip dport "$port" 0xffff flowid 1:3
  sudo tc filter add dev "$DEV" protocol ip parent 1:0 prio 1 u32 match ip sport "$port" 0xffff flowid 1:3
}

case "$CMD" in
  clear)
    clear_all
    echo "CLEARED"
    ;;
  outage)
    SEC="${2:-35}"
    clear_all
    sudo iptables -N CONNHOLD_IN
    sudo iptables -N CONNHOLD_OUT
    sudo iptables -A CONNHOLD_IN -p tcp --dport 25565 -j DROP
    sudo iptables -A CONNHOLD_OUT -p tcp --sport 25565 -j DROP
    sudo iptables -A CONNHOLD_OUT -p tcp --dport 443 -j DROP
    sudo iptables -I INPUT 1 -j CONNHOLD_IN
    sudo iptables -I OUTPUT 1 -j CONNHOLD_OUT
    auto_clear "$SEC"
    echo "OUTAGE active for ${SEC}s (25565+443 dropped, ssh 22 untouched)"
    ;;
  netem)
    SEC="${2:-35}"
    DELAY="${3:-300}"
    JITTER="${4:-150}"
    LOSS="${5:-0}"
    PROBE_MATCH="${6:-yes}"
    clear_all
    setup_netem_bands "$DELAY" "$JITTER" "$LOSS"
    filter_port 25565
    if [ "$PROBE_MATCH" = "yes" ]; then
      filter_port 443
    fi
    auto_clear "$SEC"
    echo "NETEM active for ${SEC}s (delay=${DELAY}ms±${JITTER}ms loss=${LOSS}% probe=${PROBE_MATCH})"
    ;;
  drop_client_port)
    SEC="${2:-40}"
    CPORT="${3:?client port required}"
    clear_all
    sudo iptables -N CONNHOLD_IN
    sudo iptables -N CONNHOLD_OUT
    sudo iptables -A CONNHOLD_IN -p tcp --sport "$CPORT" --dport 25565 -j DROP
    sudo iptables -A CONNHOLD_OUT -p tcp --sport 25565 --dport "$CPORT" -j DROP
    sudo iptables -I INPUT 1 -j CONNHOLD_IN
    sudo iptables -I OUTPUT 1 -j CONNHOLD_OUT
    auto_clear "$SEC"
    echo "DROP client port ${CPORT} for ${SEC}s (443 & other players untouched)"
    ;;
  status)
    sudo tc qdisc show dev "$DEV"
    sudo iptables -S CONNHOLD_IN 2>/dev/null || true
    sudo iptables -S CONNHOLD_OUT 2>/dev/null || true
    ;;
  *)
    echo "Usage: $0 {clear|outage [sec]|netem [sec] [delay] [jitter] [loss] [probe:yes|no]|drop_client_port [sec] [port]|status}"
    exit 1
    ;;
esac
EOF
chmod +x ~/mc/fault.sh

cat > ~/mc/start.sh <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
pkill -f "folia\.jar" 2>/dev/null || true
pkill -f "velocity\.jar" 2>/dev/null || true
sleep 1
cd ~/mc/folia
setsid -f ~/mc/java25/bin/java -Xms1G -Xmx3G -jar folia.jar --nogui > ~/mc/folia/console.log 2>&1 </dev/null
cd ~/mc/velocity
setsid -f ~/mc/java25/bin/java -Xms256M -Xmx1G -jar velocity.jar > ~/mc/velocity/console.log 2>&1 </dev/null
echo "STARTED"
EOF
chmod +x ~/mc/start.sh
echo "CONFIG_OK"
