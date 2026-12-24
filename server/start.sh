#!/bin/sh
set -eu
umask 077
python3 /opt/ice/control.py --check-ports
test -s server.key || wg genkey > server.key
wg pubkey <server.key >server.pub
ip link add wg0 type wireguard
ip addr add 10.77.0.1/24 dev wg0
wg set wg0 listen-port "$ICE_WG_PORT" private-key server.key
iptables -P FORWARD DROP
iptables -A INPUT -i wg0 -p tcp --dport "$ICE_API_PORT" -j ACCEPT
if [ -n "${ICE_PREVIOUS_API_PORT:-}" ]; then
 iptables -A INPUT -i wg0 -p tcp --dport "$ICE_PREVIOUS_API_PORT" -j ACCEPT
fi
iptables -A INPUT -i wg0 -p udp -d 10.77.0.1 --dport "$ICE_API_PORT" -j ACCEPT
iptables -A INPUT -i wg0 -j DROP
for net in 0.0.0.0/8 10.0.0.0/8 100.64.0.0/10 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 224.0.0.0/3 "$(cat host)"; do
 iptables -A FORWARD -i wg0 -d "$net" -j DROP
done
iptables -A FORWARD -i wg0 -o eth0 -j ACCEPT
iptables -A FORWARD -i eth0 -o wg0 -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
iptables -t nat -A POSTROUTING -o eth0 -s 10.77.0.0/24 -j MASQUERADE
ip link set wg0 mtu 1280 up
exec python3 /opt/ice/control.py
