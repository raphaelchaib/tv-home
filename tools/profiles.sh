#!/usr/bin/env bash
# Switch Google TV profiles/accounts and come back to the fast launcher.
#
# Why a script and not a button: this vendor image always resolves HOME to
# com.google.android.apps.tv.launcherx while that package is enabled (its HOME has priority 2,
# and the role holder / set-home-activity is not enough). The profile chooser lives inside that
# package, so it has to be enabled for the few seconds it is on screen. This script enables it,
# opens the chooser, waits for you to pick a profile (or press Back), then disables it again and
# returns HOME to the launcher.
#
#   tools/profiles.sh
set -euo pipefail
cd "$(dirname "$0")/.."

ADB="${ADB:-$(command -v adb || true)}"
if [ -z "$ADB" ]; then
  echo "adb not found (set ADB=/path/to/adb)" >&2
  exit 1
fi
SERIAL="${TV_SERIAL:-$(cat tools/.tv_host 2>/dev/null || true)}"
[ -n "$SERIAL" ] && [[ "$SERIAL" != *:* ]] && SERIAL="$SERIAL:5555"
A=("$ADB")
[ -n "$SERIAL" ] && A+=("-s" "$SERIAL")
"${A[@]}" get-state >/dev/null 2>&1 || { echo "TV não encontrada (rode tools/find-tv.sh ou defina TV_SERIAL)" >&2; exit 1; }

PKG="com.google.android.apps.tv.launcherx"
CHOOSER="$PKG/.profile.chooser.ProfileChooserActivity"

echo "Ativando o seletor de perfis do Google TV…"
"${A[@]}" shell pm enable "$PKG" >/dev/null
sleep 1
"${A[@]}" shell am start -n "$CHOOSER" >/dev/null
# Wait for the chooser to come up before watching for it to leave (it takes a couple of seconds).
for _ in $(seq 1 15); do
  top="$("${A[@]}" shell dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity || true)"
  case "$top" in *ProfileChooserActivity*) break ;; *) sleep 1 ;; esac
done
echo "Escolha o perfil na TV (ou aperte Voltar). O launcher rápido volta sozinho."

for _ in $(seq 1 90); do
  top="$("${A[@]}" shell dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity || true)"
  case "$top" in
    *ProfileChooserActivity*) sleep 2 ;;
    *) break ;;
  esac
done

sleep 2
echo "Restaurando o launcher…"
"${A[@]}" shell pm disable-user --user 0 "$PKG" >/dev/null
"${A[@]}" shell cmd package set-home-activity --user 0 com.mihir.tvhome/.MainActivity >/dev/null
"${A[@]}" shell input keyevent KEYCODE_HOME >/dev/null
echo "Pronto. HOME de volta no com.mihir.tvhome."
