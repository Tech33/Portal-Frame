#!/bin/bash
# Move to the directory containing this script
cd "$(dirname "$0")"

echo "======================================================="
echo "       Portal-Frame One-Click Installer for Mac        "
echo "======================================================="
echo ""

# 1. Grab platform tools depending on OS
ADB="adb"
if ! command -v adb &> /dev/null; then
    if [ -d "platform-tools" ]; then
        ADB="./platform-tools/adb"
    else
        echo "[+] Downloading ADB platform-tools..."
        if [[ "$OSTYPE" == "darwin"* ]]; then
            curl -L -o tools.zip https://dl.google.com/android/repository/platform-tools-latest-darwin.zip
        else
            curl -L -o tools.zip https://dl.google.com/android/repository/platform-tools-latest-linux.zip
        fi
        unzip -q tools.zip && rm tools.zip
        ADB="./platform-tools/adb"
    fi
fi

# 2. Download latest APK assets
echo "[+] Downloading latest Portal-Frame application..."
curl -L -o portal-frame.apk https://github.com/Tech33/Portal-Frame/releases/latest/download/Frame.apk

echo ""
echo "Please connect your Meta Portal via USB."
echo "Ensure ADB is enabled under Settings -> Debug -> ADB Enabled."
read -p "Press [Enter] when ready to continue..."

echo "[+] Waiting for Portal connection..."
$ADB wait-for-device
echo "[+] Device connected!"

# 3. Process installations
echo "[+] Sideloading Portal-Frame..."
INSTALL_RES=$($ADB install -r -d portal-frame.apk 2>&1)
echo "$INSTALL_RES"

if [[ "$INSTALL_RES" == *"INSTALL_FAILED_UPDATE_INCOMPATIBLE"* ]]; then
    echo "------------------------------------------------------------"
    echo "WARNING: Signature mismatch detected!"
    echo "An existing version of Frame is installed with a conflicting certificate"
    echo "(e.g., debug vs. release key)."
    echo "To update, the existing app must be uninstalled first."
    echo "WARNING: This will reset your on-device settings and album links."
    echo "------------------------------------------------------------"
    read -p "Uninstall the existing version and retry installation? (y/n) [y]: " uninstall_choice
    uninstall_choice=${uninstall_choice:-y}
    if [[ "$uninstall_choice" =~ ^[Yy]$ ]]; then
        echo "[+] Uninstalling existing app..."
        $ADB uninstall com.portalhacks.frame
        echo "[+] Reinstalling..."
        $ADB install portal-frame.apk
    else
        echo "[-] Installation aborted by user."
        rm -f portal-frame.apk
        exit 1
    fi
fi

# 4. Grant Required Permissions & Background Survival via ADB
echo "[+] Automating application permissions..."
# Grant Portal-Frame camera access (used for setup QR scanning)
$ADB shell pm grant com.portalhacks.frame android.permission.CAMERA 2>/dev/null || true
# Optional: sound level amplitude monitoring for Home Assistant
$ADB shell pm grant com.portalhacks.frame android.permission.RECORD_AUDIO 2>/dev/null || true
# Grant READ_LOGS for native hardware presence detection
$ADB shell pm grant com.portalhacks.frame android.permission.READ_LOGS 2>/dev/null || true
# Auto-enable media session notification listener for Spotify and Now Playing widget
$ADB shell cmd notification allow_listener com.portalhacks.frame/.PortalMediaNotificationListener 2>/dev/null || true
# Secure settings grant for screensaver management and hardware display control
$ADB shell pm grant com.portalhacks.frame android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true
# Auto-enable hardware screen sleep & OTA accessibility service
$ADB shell settings put secure enabled_accessibility_services com.portalhacks.frame/.PortalAccessibilityService 2>/dev/null || true
$ADB shell settings put secure accessibility_enabled 1 2>/dev/null || true
# Allow background focus reclaim & installer popups on Android 10
$ADB shell appops set com.portalhacks.frame SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
# Exempt Portal-Frame from Android 10 Doze / battery optimization
$ADB shell dumpsys deviceidle whitelist +com.portalhacks.frame 2>/dev/null || true

# 5. Enable on-device installs (Wireless OTA & Sideloading Support)
echo "[+] Enabling on-device installs (Unknown Sources & OTA)..."
$ADB shell settings put secure install_non_market_apps 1 2>/dev/null || true
$ADB shell cmd overlay disable --user 0 com.oculus.apps.installer.overlay 2>/dev/null || true
# Disable Meta RRO overlay that hides package installer action buttons
$ADB shell pm disable-user --user 0 com.facebook.aloha.rro.niu.android 2>/dev/null || true
# Grant in-app update install permission directly via appops
$ADB shell appops set com.portalhacks.frame REQUEST_INSTALL_PACKAGES allow 2>/dev/null || true
$ADB shell settings put global package_verifier_enable 0 2>/dev/null || true

# 6. Optional: Configure Tailscale persistence if installed
if $ADB shell pm list packages 2>/dev/null | grep -q "com.tailscale.ipn"; then
    echo "[+] Tailscale detected — configuring Always-on VPN (without lockdown) & Doze whitelist..."
    $ADB shell settings put secure always_on_vpn_app com.tailscale.ipn 2>/dev/null || true
    $ADB shell settings put secure always_on_vpn_lockdown 0 2>/dev/null || true
    $ADB shell dumpsys deviceidle whitelist +com.tailscale.ipn 2>/dev/null || true
fi

# 7. Freeze OS updates
echo "[+] Freezing OS updates..."
$ADB shell pm disable-user --user 0 com.facebook.systemupdates 2>/dev/null || true
$ADB shell pm disable-user --user 0 com.facebook.portal.updater 2>/dev/null || true
$ADB shell pm disable-user --user 0 com.facebook.updater 2>/dev/null || true
$ADB shell pm disable-user --user 0 com.oculus.updater 2>/dev/null || true

# 8. Replace home screen (disable legacy Aloha launcher if present)
echo "[+] Disabling legacy Aloha launcher (if present)..."
$ADB shell pm disable-user --user 0 com.facebook.aloha.launcher 2>/dev/null || true

# 9. Set Frame as screensaver and enable guard (Protected Mode)
echo "[+] Setting Frame as screensaver and enabling guard..."
$ADB shell settings put secure screensaver_enabled 1 2>/dev/null || true
$ADB shell settings put secure screensaver_components com.portalhacks.frame/.FrameDreamService 2>/dev/null || true
$ADB shell settings put secure screensaver_activate_on_dock 1 2>/dev/null || true
$ADB shell settings put secure screensaver_activate_on_sleep 0 2>/dev/null || true
$ADB shell am broadcast -n com.portalhacks.frame/.ConfigReceiver --ez guard true 2>/dev/null || true

# 10. Boot straight into Portal-Frame
echo "[+] Booting up Portal-Frame..."
$ADB shell monkey -p com.portalhacks.frame -c android.intent.category.LAUNCHER 1

# 11. Enable Wireless ADB
echo "[+] Enabling wireless ADB on port 5555..."
$ADB tcpip 5555 2>/dev/null

# Attempt to extract Portal IP address
PORTAL_IP=$($ADB shell "ip addr show wlan0" 2>/dev/null | grep -oE "inet [0-9.]+" | cut -d' ' -f2 | head -n 1)
if [ -z "$PORTAL_IP" ]; then
    PORTAL_IP=$($ADB shell ip route 2>/dev/null | awk '/src/ {print $NF}' | head -n 1)
fi

echo ""
echo "======================================================="
echo "SUCCESS: Installation and Permission Grant Complete!"
echo "======================================================="
rm -f portal-frame.apk

if [ ! -z "$PORTAL_IP" ]; then
    echo "-------------------------------------------------------"
    echo "WIRELESS ADB ENABLED!"
    echo "Your Portal IP address is: $PORTAL_IP"
    echo ""
    echo "To connect to this device wirelessly next time:"
    echo "1. Unplug the USB cable."
    echo "2. Open Terminal and run:"
    echo "   $ADB connect $PORTAL_IP:5555"
    echo "-------------------------------------------------------"
else
    echo "-------------------------------------------------------"
    echo "WIRELESS ADB ENABLED on port 5555!"
    echo ""
    echo "To connect to this device wirelessly next time:"
    echo "1. Find your Portal's IP address (Settings -> Wi-Fi -> tap your network)."
    echo "2. Unplug the USB cable."
    echo "3. Open Terminal and run:"
    echo "   $ADB connect <PORTAL-IP>:5555"
    echo "-------------------------------------------------------"
fi
echo ""
echo "To verify all remote-recovery permissions in one shot, run:"
echo "  $ADB shell \"appops get com.portalhacks.frame SYSTEM_ALERT_WINDOW; appops get com.portalhacks.frame REQUEST_INSTALL_PACKAGES; dumpsys deviceidle whitelist | grep -E 'portalhacks|tailscale'\""
echo ""
read -p "Press [Enter] to exit..."
