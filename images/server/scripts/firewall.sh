#!/bin/bash
# the host firewall under every sandbox. the server runs this in a short-lived helper container with
# NET_ADMIN in the host's network namespace; sandboxes hold no capabilities and never see these rules.
#
#   firewall.sh addresses                        the host's own ipv4 addresses, one per line
#   firewall.sh gateways                         the host's default ipv4 gateways, one per line
#   firewall.sh backend                          the iptables variant docker's own rules are in; read-only
#   firewall.sh apply PREFIX BRIDGE UID < RULES  replace the PREFIX chains with RULES, print the fingerprint;
#                                                refuses a host whose bridged traffic skips iptables
#   firewall.sh check PREFIX BRIDGE              print the fingerprint
#   firewall.sh remove PREFIX                    unhook and delete every PREFIX chain
#
# RULES is iptables-restore input built by the server: its filter table, and the nat table that sends
# proxied sandboxes to the egress proxy. this script only guards it and hooks it in. UID is the egress
# proxy's, which ipv6 refuses everything.
set -euo pipefail
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

fail() {
  echo "$*" >&2
  exit 1
}

action="${1:?missing action}"

if [[ "$action" == addresses ]]; then
  ip -4 -o addr show | awk '{ split($4, a, "/"); print a[1] }'
  exit 0
fi

if [[ "$action" == gateways ]]; then
  ip -4 route show default | awk '$1 == "default" && $2 == "via" { print $3 }' | sort -u
  exit 0
fi

# the daemon programs one netfilter backend, and rules written to the other land in tables nothing
# traverses. use the backend whose FORWARD chain shows docker's own rules; never guess.
# (no pipe into grep -q: it would close the pipe early and pipefail would read that as a failure.)
ip4=""
for candidate in iptables-nft iptables-legacy; do
  forward="$("$candidate" -S FORWARD 2>/dev/null || true)"
  if [[ "$forward" == *"-j DOCKER"* ]]; then
    ip4="$candidate"
    break
  fi
done
[[ -n "$ip4" ]] || fail "docker's iptables rules are not visible from here: unknown netfilter backend"

if [[ "$action" == backend ]]; then
  echo "$ip4"
  exit 0
fi

prefix="${2:?missing chain prefix}"
[[ "$prefix" =~ ^RGL_[0-9A-F]{8}$ ]] || fail "invalid chain prefix"

ip6="${ip4/iptables/ip6tables}"

# the legacy backend fails at once when docker holds its lock, unless it is told to wait its turn.
ipt4() { "$ip4" -w 30 "$@"; }
ipt6() { "$ip6" -w 30 "$@"; }

ipv6=false
if ipt6 -S FORWARD >/dev/null 2>&1; then ipv6=true; fi

# whether traffic between two ports of one bridge passes these rules at all. it is what keeps sandboxes apart,
# docker's own switch for it included, and any sysctl run on the host can turn it off.
bridged() {
  cat /proc/sys/net/bridge/bridge-nf-call-iptables 2>/dev/null || echo 0
}

# the rule at the top of a chain is line 2 of -S: line 1 is its policy or declaration. a hook in the
# nat table is named nat:CHAIN, one in the filter table by its chain alone.
position() {
  local tool="$1" table="$2" chain="$3" rule="$4" found name="$3" variant="$ip4"
  [[ "$table" == filter ]] || name="$table:$chain"
  [[ "$tool" == ipt4 ]] || variant="$ip6"
  found="$("$tool" -t "$table" -S "$chain" | grep -n -x -F -- "-A $chain $rule" | head -1 | cut -d: -f1 || true)"
  echo "position $variant $name $rule ${found:-missing}"
}

# a hook that lost its place moves in one commit, so there is no moment without it, and by what the rule says,
# never by its number: something else may be editing the same chain.
ensure_first() {
  local tool="$1" table="$2" chain="$3" rule="$4" listed restore="${ip4}-restore"
  [[ "$tool" == ipt4 ]] || restore="${ip6}-restore"
  listed="$("$tool" -t "$table" -S "$chain")"
  if [[ "$(sed -n 2p <<<"$listed")" != "-A $chain $rule" ]]; then
    {
      echo "*$table"
      grep -x -F -- "-A $chain $rule" <<<"$listed" | sed 's/^-A /-D /' || true
      echo "-I $chain 1 $rule"
      echo COMMIT
    } | "$restore" -w 30 --noflush
  fi
}

# everything that must still be true, compared rule for rule by the server with what applying printed.
# counting rules is not reading them: one deleted reject, or a hook that is no longer first, leaves the
# shape intact and the policy gone.
fingerprint() {
  local bridge="$1"
  ipt4 -S | grep -F -- "$prefix" || true
  ipt4 -t nat -S | grep -F -- "$prefix" || true
  position ipt4 filter FORWARD "-j DOCKER-USER"
  position ipt4 filter DOCKER-USER "-j $prefix"
  position ipt4 filter INPUT "-j ${prefix}_IN"
  position ipt4 filter OUTPUT "-j ${prefix}_O"
  position ipt4 nat PREROUTING "-j ${prefix}_R"
  if [[ "$ipv6" == true ]]; then
    ipt6 -S | grep -F -- "$prefix" || true
    position ipt6 filter FORWARD "-j ${prefix}_6"
    position ipt6 filter INPUT "-j ${prefix}_6"
    position ipt6 filter OUTPUT "-j ${prefix}_6O"
  fi
  echo "bridged traffic filtered $(bridged)"
  # presence only: a bridge's operstate flips with the first attached container and is not drift.
  if [[ -e "/sys/class/net/$bridge" ]]; then echo "bridge $bridge present"; else echo "bridge $bridge missing"; fi
}

bridge_arg() {
  local bridge="${1:?missing bridge}"
  [[ "$bridge" =~ ^[a-zA-Z0-9_.-]{1,15}$ ]] || fail "invalid bridge name"
  echo "$bridge"
}

case "$action" in
  check)
    fingerprint "$(bridge_arg "${3:-}")"
    ;;

  apply)
    bridge="$(bridge_arg "${3:-}")"
    uid="${4:-}"
    [[ "$uid" =~ ^[1-9][0-9]{0,9}$ ]] || fail "invalid egress uid"
    ip link show "$bridge" >/dev/null || fail "bridge $bridge does not exist"
    [[ "$(bridged)" == 1 ]] || fail "sandboxes could reach each other: set the sysctl net.bridge.bridge-nf-call-iptables to 1, and keep whatever sets it to 0 from doing so"
    rules="$(cat)"
    [[ "$rules" == "*filter"* && "$rules" == *COMMIT ]] || fail "rules are not a filter table"
    # the input may declare and fill only this server's chains, in the filter and nat tables; the hooks
    # below are the only other edits.
    while read -r line; do
      case "$line" in
        "" | "*filter" | "*nat" | COMMIT) continue ;;
        :*) name="${line%% *}" && name="${name#:}" ;;
        "-F "* | "-A "*) read -r _ name _ <<<"$line" ;;
        *) fail "unexpected rules line: $line" ;;
      esac
      [[ "$name" == "$prefix" || "$name" == "${prefix}_"* ]] || fail "rules touch a foreign chain: $name"
    done <<<"$rules"

    # the chain that counts open connections keeps the count in its rule: written again, it starts from nothing.
    counting="${prefix}_C"
    if [[ "$(ipt4 -S "$counting" 2>/dev/null | tail -n +2)" == "$(grep -- "^-A $counting " <<<"$rules")" ]]; then
      rules="$(grep -v -e "^:$counting " -e "^-F $counting\$" -e "^-A $counting " <<<"$rules")"
    fi

    # docker creates DOCKER-USER lazily; never assume it exists or is hooked.
    ipt4 -N DOCKER-USER 2>/dev/null || true
    "${ip4}-restore" -w 30 --noflush <<<"$rules"
    ensure_first ipt4 filter FORWARD "-j DOCKER-USER"
    ensure_first ipt4 filter DOCKER-USER "-j $prefix"
    ensure_first ipt4 filter INPUT "-j ${prefix}_IN"
    ensure_first ipt4 filter OUTPUT "-j ${prefix}_O"
    ensure_first ipt4 nat PREROUTING "-j ${prefix}_R"

    # chains of sandboxes whose policy was released: the dispatch rules pointing at them are gone.
    declared="$(grep -o '^:[^ ]*' <<<"$rules" | cut -c2- || true)"
    for table in filter nat; do
      for chain in $(ipt4 -t "$table" -S | awk -v s="-N ${prefix}_S" -v t="-N ${prefix}_T" 'index($0, s) == 1 || index($0, t) == 1 { print $2 }'); do
        if ! grep -q -x -F -- "$chain" <<<"$declared"; then
          ipt4 -t "$table" -F "$chain"
          ipt4 -t "$table" -X "$chain"
        fi
      done
    done

    # nothing crosses the bridge over ipv6 in either direction, and the egress proxy sends nothing over it.
    # sandboxes also disable ipv6 inside, and a kernel without ipv6 simply has nothing here to filter.
    if [[ "$ipv6" == true ]]; then
      "${ip6}-restore" -w 30 --noflush <<RULES6
*filter
:${prefix}_6 - [0:0]
:${prefix}_6O - [0:0]
-F ${prefix}_6
-F ${prefix}_6O
-A ${prefix}_6 -i $bridge -j DROP
-A ${prefix}_6 -o $bridge -j DROP
-A ${prefix}_6O -m owner --uid-owner $uid -j DROP
COMMIT
RULES6
      ensure_first ipt6 filter FORWARD "-j ${prefix}_6"
      ensure_first ipt6 filter INPUT "-j ${prefix}_6"
      ensure_first ipt6 filter OUTPUT "-j ${prefix}_6O"
    fi

    fingerprint "$bridge"
    ;;

  remove)
    while ipt4 -D DOCKER-USER -j "$prefix" 2>/dev/null; do :; done
    while ipt4 -D INPUT -j "${prefix}_IN" 2>/dev/null; do :; done
    while ipt4 -D OUTPUT -j "${prefix}_O" 2>/dev/null; do :; done
    while ipt4 -t nat -D PREROUTING -j "${prefix}_R" 2>/dev/null; do :; done
    for table in filter nat; do
      for chain in $(ipt4 -t "$table" -S | awk -v p="$prefix" '$1 == "-N" && index($2, p) == 1 { print $2 }'); do
        ipt4 -t "$table" -F "$chain"
      done
      for chain in $(ipt4 -t "$table" -S | awk -v p="$prefix" '$1 == "-N" && index($2, p) == 1 { print $2 }'); do
        ipt4 -t "$table" -X "$chain"
      done
    done
    if [[ "$ipv6" == true ]]; then
      while ipt6 -D FORWARD -j "${prefix}_6" 2>/dev/null; do :; done
      while ipt6 -D INPUT -j "${prefix}_6" 2>/dev/null; do :; done
      while ipt6 -D OUTPUT -j "${prefix}_6O" 2>/dev/null; do :; done
      for chain in "${prefix}_6" "${prefix}_6O"; do
        ipt6 -F "$chain" 2>/dev/null || true
        ipt6 -X "$chain" 2>/dev/null || true
      done
    fi
    ;;

  *)
    fail "unknown action: $action"
    ;;
esac
