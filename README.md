<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/banner-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="assets/title-light.svg">
    <img src="assets/banner-dark.svg" width="372" alt="ClipSync"/>
  </picture>
</p>

<br/>

<h3 align="center">
  ClipSync is the seamless way to sync your clipboard, OTPs, and files between Android and Mac—instantly, reliably, and end-to-end encrypted. Copy on one device, paste on the other, drag files onto the floating Sharing Shelf, and transfer gigabytes over Wi-Fi or encrypted cloud fallback without breaking a sweat.
</h3>

<br/>

<p align="center">
  <a href="https://github.com/WinShell-Bhanu/Clipsync/releases/latest"><img src="assets/download(macos).svg" alt="Download for macOS" height="58"/></a>
  &nbsp;&nbsp;
  <a href="https://github.com/WinShell-Bhanu/ClipSync/releases/latest"><img src="assets/download(android).svg" alt="Download for Android" height="58"/></a>
  &nbsp;&nbsp;
  <a href=""><img src="assets/orion-badge.png" alt="Download on Orion" height="58"/></a>
</p>

<p align="center">
  <a href="https://github.com/WinShell-Bhanu/ClipSync/releases/latest"><img src="https://img.shields.io/github/v/release/WinShell-Bhanu/ClipSync?style=for-the-badge&labelColor=1c1c1e&color=0A84FF&logo=github&logoColor=white" alt="Latest Release"/></a>
  &nbsp;
  <a href="https://github.com/WinShell-Bhanu/ClipSync/releases"><img src="https://img.shields.io/github/downloads/WinShell-Bhanu/ClipSync/total?style=for-the-badge&labelColor=1c1c1e&color=3a3a3c" alt="Downloads"/></a>
  &nbsp;
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-3a3a3c?style=for-the-badge&labelColor=1c1c1e" alt="License: MIT"/></a>
  &nbsp;
  <a href="https://www.buymeacoffee.com/clipsync"><img src="https://img.shields.io/badge/buy_me_a_coffee-FFDD00?style=for-the-badge&logo=buy-me-a-coffee&logoColor=black" alt="Buy Me A Coffee"/></a>
  &nbsp;
  <a href="https://github.com/WinShell-Bhanu/Clipsync/stargazers"><img src="https://img.shields.io/github/stars/WinShell-Bhanu/Clipsync?style=for-the-badge&label=Stars&labelColor=1c1c1e&color=1c1c1e&logo=github&logoColor=white" alt="Stars"/></a>
</p>

<br/><br/>

<h1 align="center">Screenshots</h1>

<!-- TODO: Replace / add updated v3.5.0 screenshots below -->
<p align="center">
  <img src="assets/landingscreen.png" width="242" alt="Landing Screen"/>
  &nbsp;&nbsp;&nbsp;
  <img src="assets/blescreen.png" width="242" alt="BLE Pairing Screen"/>
  &nbsp;&nbsp;&nbsp;
  <img src="assets/homescreen.png" width="242" alt="Android Home Screen"/>
</p>

<p align="center">
  <img src="assets/mac.png" width="540" alt="macOS Home Screen"/>
</p>

<!-- TODO: Add new v3.5.0 screenshots (Android Settings, macOS Floating Sharing Shelf, Cloud Fallback Prompt)
<p align="center">
  <img src="assets/android-settings.png" width="242" alt="Android Settings"/>
  &nbsp;&nbsp;&nbsp;
  <img src="assets/mac-sharing-shelf.png" width="540" alt="macOS Floating Sharing Shelf"/>
</p>
-->

---

## Features

- **Instant Clipboard & Image Sync** — Copy text, links, or images on Android or Mac and paste immediately on the other device. Built with echo-loop prevention and improved Android clipboard detection that avoids stealing focus while you type.
  ```bash
  Tap Copy on Android -----> Just press Cmd+V on Mac
  ```

- **Floating Sharing Shelf (macOS)** — Drag files or entire folders to the edge of your Mac screen to drop them onto ClipSync's floating Sharing Shelf and send them directly to Android. Supports multi-file queues, folder archiving, and pinning the shelf while you gather files.
  <!-- TODO: Add screenshot of macOS Floating Sharing Shelf -->
  <!--
  <p align="center">
    <img src="assets/sharing-shelf.png" width="540" alt="macOS Floating Sharing Shelf"/>
  </p>
  -->

- **Fast Multi-File & Folder Transfers** — Send single files, batches, or nested folders of any size with live speed/progress, per-item and queue-wide **Pause / Resume / Cancel**, and custom Android destination folder selection (via Storage Access Framework).
  <p align="center">
    <img src="assets/file%20transfer.png" alt="File Transfer"/>
  </p>

- **Mid-Transfer Disconnect Recovery & Encrypted Cloud Fallback** — If Wi-Fi drops mid-transfer or you step away from your local network, ClipSync checkpoints your exact byte offset. Resume seamlessly over Wi-Fi when reconnected, or continue over the Internet using end-to-end encrypted, pipelined 4 MiB **Cloudflare R2** streaming.
  <!-- TODO: Add screenshot of Cloud Fallback ("Continue using Internet?") & Queue Recovery -->
  <!--
  <p align="center">
    <img src="assets/cloud-fallback.png" width="500" alt="Encrypted Cloud Fallback"/>
  </p>
  -->

- **Ultra-Fast Transfer Mode** — Zero-copy LAN streaming for multi-gigabyte files at speeds that rival or beat AirDrop, protected by pairing-key HMAC header authentication. Because payload encryption is bypassed for maximum throughput, Ultra-Fast mode is recommended on trusted/private home networks.
  <p align="center">
    <img src="assets/uft.png" alt="Ultra-Fast Transfer"/>
  </p>

- **Hybrid (Cloud + Local) & Local-Only Modes** — Use **Hybrid Mode** for anywhere-access clipboard & cloud fallback, or **Local-Only Mode** so your data never leaves your local Wi-Fi network.
  <p align="center">
    <img src="assets/syncmodemac.png" width="300" alt="Sync Modes"/>
  </p>

- **SMS & Email OTP Sync** — Automatically detects One-Time Passwords on Android and displays a sleek floating OTP bubble on your Mac with instant copy—no more typing 6-digit codes by hand.
  <p align="center">
    <img src="assets/otp.png" width="200" alt="OTP Syncs"/>
  </p>

- **Privacy & Security First** —
  - **Verified BLE Pairing**: ECDH key exchange with 6-digit SAS code confirmation binding device identity, region, and sync mode into the cryptographic transcript.
  - **End-to-End Encryption**: AES-256-GCM across clipboard sync, OTPs, files, shared settings, and BLE control messages, with keys stored in macOS Keychain and Android hardware-backed `EncryptedSharedPreferences`.
  - **Password Manager Protection**: Automatically skips sensitive/concealed clips (`EXTRA_IS_SENSITIVE` on Android 13+, `ConcealedType` / `TransientType` on macOS) so passwords aren't synced or logged in history.

- **Synced Settings & Built-In Diagnostics** — Changes to sync mode, Ultra-Fast transfer, or cloud fallback stay in sync between your Mac and phone, and an in-app **Diagnostic Console** helps verify Bluetooth, Wi-Fi, and TCP reachability in seconds.
  <!-- TODO: Add screenshot of Settings & Diagnostic Console -->
  <!--
  <p align="center">
    <img src="assets/settings-diagnostics.png" width="540" alt="Synced Settings and Diagnostics"/>
  </p>
  -->

---

## Installation

### macOS
Head to the [Releases tab](https://github.com/WinShell-Bhanu/Clipsync/releases/latest) or click **Download for macOS** above to grab the latest `ClipSync.vX.X.X.zip` release.

**Installation steps:**
1. Unzip the downloaded archive.
2. Drag `ClipSync.app` into your **Applications** folder (or run the included installer if provided).
3. On first launch, if macOS displays an "unidentified developer" prompt, open **System Settings** ➔ **Privacy & Security**, scroll down, and click **"Open Anyway"**.
4. Grant **Bluetooth**, **Local Network**, and **Notifications** permissions when prompted.

> [!NOTE]
> **Upgrading from v3.0.0 to v3.5.0?** Because v3.5.0 upgrades the BLE pairing and control protocol for stronger end-to-end authentication, update **both** macOS and Android to v3.5.0 and re-pair once.

### Android
Head to the [Releases tab](https://github.com/WinShell-Bhanu/Clipsync/releases/latest) or click **Download for Android** above to grab `app-release.apk` and install it.

> [!WARNING]
> **Accessibility Permission Blocked?**
> Android may restrict accessibility permissions for sideloaded APKs. If it's blocked:
> 1. Close the app (don't swipe it away from recents).
> 2. Long-press the ClipSync app icon and tap **App Info**.
> 3. Tap the **3 dots** in the top-right corner and select **"Allow restricted settings"**.
> 4. Authenticate with your PIN or fingerprint.
> 5. Return to ClipSync and grant the Accessibility permission.

---

## Local Build

If you prefer to compile ClipSync from source yourself, follow the instructions below.

### macOS Build
1. Clone the repository and open the macOS project:
   ```bash
   git clone https://github.com/WinShell-Bhanu/Clipsync
   cd Clipsync/mac
   ```
2. Open `ClipSync.xcodeproj` in Xcode.
3. In the Xcode scheme selector at the top bar, choose **`ClipSync Self Compiled`**.
4. In the menu bar, go to **Product ➔ Archive** and wait for it to finish compiling.
5. Open **Window ➔ Organizer**, select the archive, click **Distribute App ➔ Custom ➔ Copy App**, and export it locally.
6. Drag `ClipSync.app` into your **Applications** folder.

> [!NOTE]
> The **`ClipSync Self Compiled`** scheme defaults cleanly to **Local-Only mode** so it works out-of-the-box without Firebase credentials. Cloud sync and cloud file fallback require your own Firebase (`google-services.json` / `GoogleService-Info.plist`) and backend configuration.

### Android Build
1. Open the `android` folder from the cloned repository in Android Studio.
2. Go to **Build ➔ Generate App Bundles or APKs ➔ Generate APKs** (or run `./gradlew :app:assembleDebug`).
3. Install the generated APK on your device.

---

## Contributing

As this project is completely free and server costs are handled personally, any contributions—code, bug reports, testing, or simply starring and sharing the repo—are hugely appreciated!

<a href="https://github.com/WinShell-Bhanu/ClipSync/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=WinShell-Bhanu/CLipSync" />
</a>

<p align="center">
  <a href="https://www.buymeacoffee.com/clipsync"><img src="https://img.shields.io/badge/buy_me_a_coffee-FFDD00?style=for-the-badge&logo=buy-me-a-coffee&logoColor=black" alt="Buy Me A Coffee"/></a>
</p>

## License

[MIT](LICENSE)
