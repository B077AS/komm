<h1 align="center">
  <img src="src/main/resources/icon.png" alt="Komm icon" width="80"><br>
  Komm
</h1>

<h3 align="center">
  Voice, video and text chat for your community.<br>
  On a server you own.
</h3>

<p align="center">
  Voice rooms, screen sharing, chat and soundboards, in one desktop app.<br>
  Free, with no ads and no tracking.
</p>

<p align="center">
  <img alt="Java 25" src="https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white">
  <img alt="JavaFX 27" src="https://img.shields.io/badge/JavaFX-27-1B6AC6">
  <img alt="WebRTC" src="https://img.shields.io/badge/WebRTC-native-333333?logo=webrtc&logoColor=white">
  <img alt="Windows and Linux" src="https://img.shields.io/badge/Windows%20%7C%20Linux-X11%20%2B%20Wayland-4CAF50">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/License-MIT-blue"></a>
</p>

<p align="center">
  <img src=".github/assets/chat-poll.png" alt="Komm: a text channel with a poll, voice rooms and the member list" width="900">
</p>

---

<p align="center">
  <a href="https://kommvoice.com/download"><b>Download for Windows or Linux</b></a>
</p>

Install it, create an account and join a community with an invite link. Komm brings its own Java and updates itself when it starts.

> Komm is in **closed beta**: you need an invite key to register. [Ask for one](https://kommvoice.com/#beta-access) on the website.

## Why Komm

- **Your community, your server.** Messages, files and voice go straight to the server of your community. The central hub never sees them.
- **Private calls.** Voice, video and screen sharing are end-to-end encrypted.
- **Clear voice.** Echo and background noise are removed, and quiet voices are made louder.
- **Smooth screen sharing.** With system sound, encoded on your graphics card where possible. You only download the streams you watch.
- **At home on Linux.** Screen sharing works on Wayland through PipeWire.

## What you can do

- Chat with replies, reactions, mentions, polls, files, GIFs and highlighted code
- Share your screen or camera, and open a stream in its own window
- Play sounds from the soundboard of the server or your own
- Mute, deafen and play sounds with hotkeys that work in every program
- Add friends, and send them direct messages
- Give roles and permissions, for a whole server or one channel
- Kick, ban, mute and move members
- See your ping and lost packets
- Choose a light or dark theme and your accent colour

<table>
  <tr>
    <td width="50%"><img src=".github/assets/code-snippet.png" alt="A highlighted Java code snippet in a channel" width="100%"></td>
    <td width="50%"><img src=".github/assets/soundboard.png" alt="The server soundboard, open during a voice call" width="100%"></td>
  </tr>
  <tr>
    <td width="50%"><img src=".github/assets/direct-messages.png" alt="The home page: your servers, your conversations and a direct message" width="100%"></td>
    <td width="50%"><img src=".github/assets/permissions.png" alt="Server settings: roles and their permissions" width="100%"></td>
  </tr>
  <tr>
    <td width="50%"><img src=".github/assets/chat-light.png" alt="The light theme" width="100%"></td>
    <td width="50%"><img src=".github/assets/settings-appearance.png" alt="Appearance settings with the themes and accent colours" width="100%"></td>
  </tr>
</table>

## The parts of Komm

| Part | What | Who runs it |
|---|---|---|
| **komm** | The desktop app, and its [launcher](launcher/README.md) | Everyone |
| [komm-server](https://github.com/B077AS/komm-server) | The server of a community: channels, messages, voice and files | Who hosts a community |
| [komm-hub](https://github.com/B077AS/komm-hub) | Accounts, friends, direct messages and the list of servers | [kommvoice.com](https://kommvoice.com), so you don't have to |

You log in at the hub. To join a community, the app connects directly to the server and signs a challenge from it with this computer's key, which the hub
learnt when you signed in. The hub signs the certificate of each server, so the app knows it is the right one, even without a domain name.

## Linux

Komm needs PipeWire. Most desktops have everything already. If sound or screen sharing is missing, install these:

```bash
# Debian, Ubuntu
sudo apt install pipewire wireplumber pipewire-pulse pipewire-alsa alsa-utils pulseaudio-utils

# Arch
sudo pacman -S --needed pipewire wireplumber pipewire-pulse pipewire-alsa alsa-utils libpulse
```

Screen sharing on Wayland also needs `xdg-desktop-portal` with the part for your desktop. GNOME and KDE bring it.

## Build it yourself

You need JDK 25 and Maven.

```bash
mvn javafx:run                                         # run it, with a hub on localhost
mvn javafx:run -Dapi.url=https://kommvoice.com         # run it, with the official hub
mvn clean package -Ppackage,prod                       # one jar for Windows and Linux, with the official hub

# The whole install, with its own Java, in target/jpack/
mvn -f launcher/pom.xml clean package -Pall-natives
mvn clean package -Ppackage,prod,jpack
```

- **Your own hub:** add `-Dhub.url=https://my-hub -Dhub.ws.url=wss://my-hub/ws` when you package.
- **Your settings** are in `%APPDATA%\Komm` on Windows and `~/.config/Komm` on Linux. The key that keeps you signed in is in the Windows
  Credential Manager or the Linux keyring (`libsecret`); without one you type your password at each start.
- **Graphics card trouble:** `-Dkomm.video.hardware=false` turns off encoding on the graphics card.
- **Releases:** publishing a GitHub release builds the installer, the AppImage and the update files. [How the updates work](launcher/README.md)

| Package | What is in it |
|---|---|
| `api`, `service` | Calls to the hub and to the servers |
| `websocket` | Live events, with one handler for each type of message |
| `webrtc` | Voice, video, screen sharing and the sound of the microphone |
| `ui` | Pages, chat, dialogs, emoji and code blocks |
| `utils` | Hotkeys, sound devices and settings |

Built with [webrtc-java](https://github.com/devopvoid/webrtc-java), [AtlantaFX](https://github.com/mkpaz/atlantafx),
[LiveKit](https://livekit.io), RNNoise and [jpack](https://github.com/B077AS/jpack).

## License

[MIT](LICENSE)
