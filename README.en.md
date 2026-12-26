# Pixel IMS: Enable VoLTE on Tensor Pixel devices

## **Notice:** Changes may not persist across reboot on devices with Android 16 QPR2 Beta 3 or newer
Due to security measures applied on Android on behalf of Google, you may have to reapply the patch across every reboot. Check FAQ section at the very bottom for more.

## Troubleshooting

Refer [here](https://github.com/kyujin-cho/pixel-volte-patch/blob/main/docs/troubleshooting.en.md).

## Reporting bugs

To report a crash, an ANR or another bug, follow the [bug reporting guide](https://github.com/kyujin-cho/pixel-volte-patch/blob/main/docs/bug-reporting.en.md) and use the [bug report form](https://github.com/kyujin-cho/pixel-volte-patch/issues/new?template=bug_report.yml). Logs can contain your IMSI, ICCID, IMEI and phone numbers: remove them before posting.

## Introduction

This document describes enabling VoLTE support on select Google Pixel devices by using Android's internal `telephony.ICarrierConfigLoader.overrideConfig()`. This patch can be considered as a rootless method of [voenabler](https://github.com/cigarzh/voenabler).

## Supported Carriers

### First-grade support

Carriers which can test if patch works or not by developer immediately

- LG U+ (Republic of Korea)

### 2차 지원

Carriers which aren't possible for testing by developer but reported as supported by community. Please refer the [Link](https://github.com/kyujin-cho/pixel-volte-patch/blob/main/docs/compatibility-chart.en.md) for complete list of carriers.

## Applying Patch

### Requirement

- Pixel device with Google Tensor Chipset
  - Google Pixel 6
  - Google Pixel 6a
  - Google Pixel 6 Pro
  - Google Pixel 7
  - Google Pixel 7a
  - Google Pixel 7 Pro
  - Google Pixel 8
  - Google Pixel 8 Pro
  - Google Pixel Fold
  - Google Pixel 9 Pro XL

#### Optional

only if installing Shizuku using ADB

- Windows, macOS or Linux PC with [Android Platform Tools](https://developer.android.com/studio/command-line/adb) installed
- USB-A to USB-C or USB-C to USB-C cable to connect Pixel to the PC

### Installing Shizuku

[Shizuku](https://shizuku.rikka.app/) makes possible to call internal Android API without root permission by creating a proxy service with ADB user.

1. Install [Shizuku](https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api) at the Pixel device you're trying to patch.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035249.png">
2. Open installed applciation.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035312.png">

### Starting Shizuku without PC (Wi-Fi connection required)

1. Follow the [official guide to start Shizuku using Wifi debugging](https://shizuku.rikka.app/guide/setup/#start-via-wireless-debugging) without needing any external PC, after that you should see something like "Shizuku is running" at your Pixel phone.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035351.png">
2. Now continue to next section.

### Starting Shizuku with PC

1. Connect your Pixel phone with PC by following [this description](https://shizuku.rikka.app/guide/setup/#start-by-connecting-to-a-computer).
2. Start shizuku service by executing `adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh`. You should see something like "Shizuku is running" at your Pixel phone.  
   <img width="974" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot%202023-02-06%20at%203.54.00%20AM.png">
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035351.png">
3. Now continue to next section.

### Install Pixel IMS application
1. As for now, there are two ways to obtain the application. Choose you favourite way and install the application.
   - Via [Play Store](https://play.google.com/store/apps/details?id=dev.bluehouse.enablevolte)
   - From [Github Releases](https://github.com/kyujin-cho/pixel-volte-patch/releases/download/1.5.0/dev.bluehouse.enablevolte.apk), by downloading APK file
   - Update prompts come from GitHub Releases. By default only stable releases are offered; beta builds default to the beta channel. Choose the update channel (Stable / Beta) in the Version section of the home screen (hidden for Play Store installs, which update through Google Play).
2. Start installed application.
3. Tap "Allow all the time" when seeing prompt asking for Shizuku permission.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230208-235239.png">
4. Toggle "Enable VoLTE" to enable VoLTE.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230208-234343.png">
5. Restart your Pixel phone a couple of times until you can see VoLTE is working.

### Build application from source
Download [patched android.jar](https://github.com/Reginer/aosp-android-jar/raw/main/android-34/android.jar), put it under `$ANDROID_PATH/sdk/platforms/android-34` and start hacking as usual.

## FAQ

### I am looking for somewhere to post feedback.

- Bug report and feature request: [Issues](https://github.com/kyujin-cho/pixel-volte-patch)
- Anything else (including general questions): [Discussions](https://github.com/kyujin-cho/pixel-volte-patch/discussions)

### Does it also work on any carriers other than LG U+?

AYOR. Tested and checked working only with LG U+.

### How do I know if VoLTE is enabled or not?

`Registered` IMS Status at Home page means VoLTE is activated.  
<img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230208-234340.png">

For more information, you can make use of Pixel's internal application. To open it:

1. Open vanilla Dialer app from your Pixel phone.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035705.png">
2. Dial `*#*#4636#*#*`.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035701.png">
3. Tap "Phone information" menu.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035650.png">
4. Tap triple-dot icon at the upper right screen then select "IMS Service Status" menu.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-030524.png">
5. You should see `IMS Registration: Registered` if everything's done well.  
   <img width="360" src="https://github.com/kyujin-cho/pixel-volte-patch/raw/main/assets/Screenshot_20230206-035645.png">

### Do I have to do this every time I reboot the phone?

- Devices running **Android 16 QPR2 Beta 3** or newer: Android forgets the settings on every reboot ([#398](https://github.com/kyujin-cho/pixel-volte-patch/issues/398)). Recent Pixel updates reject the request to keep them from anything but a system app, root included. With "Re-apply settings automatically when Android forgets them" turned on (the default; one switch for all SIMs, shown on every SIM's settings page), Pixel IMS remembers the changes you make on each SIM and applies them again by itself once Shizuku is running after a reboot, and whenever the phone service restarts. You still need to start Shizuku after each reboot, unless Shizuku starts on boot (root, or Shizuku's "Start on boot" for wireless debugging). Changes made with a version before this feature are picked up when you open Pixel IMS while they are still active; otherwise toggle them once more. "Restore log" on the home page shows what was restored and when.
  - To keep VoLTE on without starting Shizuku after each reboot, turn on "Keep VoLTE on after reboot, even without Wi-Fi or Shizuku" on the SIM's settings page. Shizuku is needed only while you turn it on. This covers basic VoLTE only: Wi-Fi calling, video calling, VoNR and the other settings still have to be re-applied. The setting stays in Android after Pixel IMS is uninstalled, so turn it off first if you no longer want it.
- Others: No.

### Do I have to do this after updating my Pixel?

Yes.

### How does it work?

There is a checker method, `ImsManager.isVolteEnabledByPlatform(Context)`, which determines if VoLTE is possible for your device-carrier combination(ref: [googlesource.com](https://android.googlesource.com/platform/frameworks/opt/net/ims/+/002b204/src/java/com/android/ims/ImsManager.java)). The abstract logic of that method is:

1. Check if `persist.dbg.volte_avail_ovr` System Property is true
   - If yes, return true
     - This is how voenabler works
   - Else continue
2. Check if device supports VoLTE
   - If not, return false
   - Else continue
3. **Check if your carrier supports VoLTE**
   - If not, return false
   - Else continue
4. Check if your carrier requires BGA-capable SIM for VoLTE
   - If not, return true
   - Else continue
5. Check if GBA bit is active at EF IST
   - If yes, return true
   - If not, return false

This patch alters the bolded logic, by force injecting config values as true regardless of carrier configuration.

Newer Android versions have one more check between 1 and 2 (ref: [Android 17](https://android.googlesource.com/platform/frameworks/opt/net/ims/+/refs/tags/android-17.0.0_r2/src/java/com/android/ims/ImsManager.java#824)): if the SIM's VoIMS opt-in is on, the method returns true without looking at the device or carrier configuration. The opt-in is stored in the subscription database instead of the carrier configuration, so it survives a reboot. "Keep VoLTE on after reboot, even without Wi-Fi or Shizuku" turns it on. Other features such as Wi-Fi calling and VoNR have no such opt-in.
