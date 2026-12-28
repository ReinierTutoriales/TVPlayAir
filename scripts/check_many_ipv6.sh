#!/usr/bin/env bash
# Checks that the TV announces itself in AirPlay when the router gives it many IPv6 addresses.
# Since Android 14 the system puts all of them in each mDNS answer.
# Usage: scripts/check_many_ipv6.sh path/to/app.apk
# Needs an emulator image that allows root, so not an Android TV one.
set -uo pipefail

package=com.tvplayair.receiver
apk=${1:?"Usage: $0 app.apk"}
addresses=${ADDRESSES:-14}
failures=0

report() {
  if [ "$1" = 0 ]; then echo "OK    $2"; else echo "FAIL  $2"; failures=$((failures + 1)); fi
}

# Opens the app from zero, reads what leaves the TV and waits until it sees its own services.
check_visible() {
  adb shell am force-stop "$package"
  sleep 3
  adb logcat -c
  adb shell "timeout 15 tcpdump -l -ni $link -vv udp port 5353" > mdns.txt 2> /dev/null &
  local capture=$!
  sleep 1
  adb shell am start -W -n "$package/.MainActivity" > /dev/null
  wait "$capture"
  for service in _airplay _raop; do
    # Not grep -q: it stops reading early, and with pipefail that counts as a failure.
    # An announcement has all the records as answers. A reply to a question has one, and extras.
    grep -E "\[0q\] ([4-9]|[0-9]{2,})/" mdns.txt | grep "$service._tcp.local. PTR .*TVPlayAir" > /dev/null
    report $? "$1: the TV announces its $service service"
    grep -E "\[0q\] [1-9]" mdns.txt | grep "$service._tcp.local. PTR .*TVPlayAir" > /dev/null
    report $? "$1: the TV sends its $service service when something asks"
    adb logcat -d -s MdnsAdvertiser | grep "Confirmed $service._tcp" > /dev/null
    report $? "$1: the TV sees its $service service"
  done
  echo "--- log, $1"
  grep "\[0q\]" mdns.txt | grep TVPlayAir | cut -c1-200 | head -8
  echo "$(adb logcat -d | grep -c "Error sending packet") packets that Android could not send"
  adb logcat -d | grep -E "MdnsAdvertiser:|MdnsResponder|AndroidRuntime" | head -20 | cut -c1-200
}

adb root
sleep 5
adb wait-for-device
# The default log is so small that it loses the app's lines in seconds.
adb logcat -G 16M
adb install -r -g "$apk" > /dev/null || exit 1
# Otherwise the system screens that ask for these stay in front when the app opens again.
adb shell dumpsys deviceidle whitelist "+$package" > /dev/null
adb shell appops set "$package" SYSTEM_ALERT_WINDOW allow
# Android can finish its start before it joins the Wi-Fi. Until then the emulator only has eth0,
# its mobile network, where nothing is announced.
link=wlan0
deadline=$((SECONDS + 120))
until adb shell ip -4 addr show dev "$link" 2> /dev/null | grep "inet " > /dev/null; do
  if [ "$SECONDS" -ge "$deadline" ]; then
    echo "The emulator did not join its Wi-Fi in 120 s, so nothing was checked"
    adb shell ip addr
    exit 1
  fi
  sleep 2
done
echo "network interface: $link"
check_visible "normal network"

seen_after_loss() {
  adb logcat -d -s MdnsAdvertiser | grep "Confirmed $1._tcp" > /dev/null
}

# The receiver must come back by itself each time that the TV loses its Wi-Fi.
for round in 1 2 3 4 5 6 7 8 9 10; do
  adb logcat -c
  adb shell "timeout 70 tcpdump -l -ni any -vv udp port 5353" > mdns.txt 2> /dev/null &
  capture=$!
  adb shell svc wifi disable
  sleep 5
  adb shell svc wifi enable
  deadline=$((SECONDS + 60))
  until { seen_after_loss _airplay && seen_after_loss _raop; } || [ "$SECONDS" -ge "$deadline" ]; do sleep 1; done
  adb shell pkill tcpdump
  wait "$capture"
  before=$failures
  for service in _airplay _raop; do
    grep -E "\[0q\] [1-9]" mdns.txt | grep "$service._tcp.local. PTR .*TVPlayAir" > /dev/null
    report $? "Wi-Fi lost $round times: the TV sends its $service service again"
    seen_after_loss "$service"
    report $? "Wi-Fi lost $round times: the TV sees its $service service again"
  done
  adb logcat -d -s MdnsAdvertiser | grep "does not answer"
  if [ "$failures" != "$before" ]; then
    echo "--- log, Wi-Fi lost $round times"
    adb logcat -d | grep -E "MdnsAdvertiser|NsdService|MdnsDiscovery|MdnsSocket|MdnsInterface|route=network|AndroidRuntime" | cut -c1-240 | head -120
    echo "--- packets"
    grep -E "_airplay|_raop" mdns.txt | cut -c1-300 | tail -40
  fi
done

adb shell "for number in \$(seq $addresses); do ip -6 addr add fd00:a11:7:\$number::20/64 dev $link; done"
sleep 3
[ "$(adb shell ip -6 addr show dev "$link" | grep -c fd00:a11:7:)" = "$addresses" ]
report $? "the emulator has $addresses more IPv6 addresses"
check_visible "with $addresses more IPv6 addresses"

echo "$failures check(s) failed"
[ "$failures" = 0 ]
