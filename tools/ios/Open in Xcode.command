#!/bin/bash
# Arcade Clash for iOS: get the latest code, set your Apple Team ID, generate the Xcode project and open it.
# Double-click in Finder. Run it again any time to pull the latest code (your Team ID is remembered).
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$HERE/funpixelnest-mgp"
URL="https://github.com/FunPixelNest/funpixelnest-mgp.git"

say() { printf "\n\033[1m%s\033[0m\n" "$1"; }
fail() { printf "\n\033[31m%s\033[0m\n" "$1"; read -p "Press Return to close." _; exit 1; }

# 1. Xcode
say "1/5  Checking Xcode…"
if [ ! -d /Applications/Xcode.app ] && ! xcode-select -p 2>/dev/null | grep -q Xcode; then
  fail "Xcode is not installed. Install it from the Mac App Store, open it once to finish setup, then run this again."
fi
xcodebuild -version | head -1

# 2. XcodeGen (turns iosApp/project.yml into the Xcode project)
say "2/5  Checking XcodeGen…"
if ! command -v xcodegen >/dev/null; then
  [ -x /opt/homebrew/bin/brew ] && eval "$(/opt/homebrew/bin/brew shellenv)"
  if command -v brew >/dev/null; then
    brew install xcodegen
  else
    fail "Homebrew is missing. Install it from https://brew.sh, then run this again."
  fi
fi
xcodegen --version

# 3. Code
say "3/5  Getting the latest code…"
if [ -d "$REPO/.git" ]; then
  git -C "$REPO" pull --ff-only
else
  git clone --depth 1 "$URL" "$REPO"
fi

# The Kotlin build also configures the Android side, so it needs the Android SDK's location.
if [ ! -f "$REPO/local.properties" ] && [ -d "$HOME/Library/Android/sdk" ]; then
  echo "sdk.dir=$HOME/Library/Android/sdk" > "$REPO/local.properties"
fi

# 4. Team ID (once per Mac)
LOCAL="$REPO/iosApp/Config/Local.xcconfig"
if [ ! -f "$LOCAL" ] && [ -f "$HERE/TeamID.txt" ]; then
  echo "DEVELOPMENT_TEAM = $(tr -d '[:space:]' < "$HERE/TeamID.txt")" > "$LOCAL"
fi
if [ ! -f "$LOCAL" ]; then
  say "4/5  Your Apple Team ID"
  echo "Find it at https://developer.apple.com/account → Membership details → Team ID (10 letters/digits)."
  read -p "Team ID: " TEAM
  TEAM="$(echo "$TEAM" | tr -d '[:space:]')"
  [ ${#TEAM} -eq 10 ] || fail "That doesn't look like a Team ID (it should be 10 characters)."
  echo "$TEAM" > "$HERE/TeamID.txt"
  echo "DEVELOPMENT_TEAM = $TEAM" > "$LOCAL"
else
  say "4/5  Team ID: $(sed 's/.*= *//' "$LOCAL")"
fi

# 5. Xcode project
say "5/5  Generating and opening the Xcode project…"
cd "$REPO/iosApp"
xcodegen generate --quiet
open iosApp.xcodeproj

say "Done. In Xcode: pick your iPhone at the top, then press ▶ Run."
echo "The first build takes 10–20 minutes (it compiles the shared Kotlin code)."
sleep 3
