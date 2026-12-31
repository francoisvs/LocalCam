# LocalCam

**Watch your iCSee / XMeye cameras on your own Wi-Fi, without the cloud.**

LocalCam is a free Android app for the cheap Wi-Fi security cameras that normally use the
*iCSee* app (cameras built on Xiongmai / "XMeye" firmware). iCSee sends everything through
its cloud, so when your internet goes down you can't see your cameras, even though they and
your phone are on the same Wi-Fi. LocalCam talks to the cameras directly on your local
network, so it keeps working whenever your router has power.

<!-- Add screenshots here, e.g. ![Camera grid](screenshots/grid.png) -->

## Screenshots

<p>
  <img src="screenshots/grid.jpg" width="250" alt="Camera grid">
  <img src="screenshots/fullscreen.jpg" width="250" alt="Full screen with pan/tilt, zoom and talk">
  <img src="screenshots/camera-menu.jpg" width="250" alt="Camera options">
</p>
<p>
  <img src="screenshots/settings.jpg" width="250" alt="Settings: alarm">
  <img src="screenshots/settings2.jpg" width="250" alt="Settings: cameras, phone, help">
  <img src="screenshots/grid2.jpg" width="250" alt="Camera grid">
</p>
<p>
  <img src="screenshots/landscape.jpg" width="760" alt="Full screen, landscape">
</p>

## Features

- **Live view of all cameras** in a grid, with an instant last-picture preview
- **Full screen** in HD or SD, with **sound**
- **Pan / tilt** with on-screen arrows, plus **3 saved positions** per camera
- **Digital zoom** up to 4×: pinch, double-tap or − / +, and drag to look around
- **Two-way talk**: hold 🎤 to speak through the camera's speaker
- **Person detection alarm**: uses the cameras' own human detection and sounds a loud alarm
  on the phone, even with the screen locked
  - alarm on/off per camera
  - **alarm hours** (for example only at night): switch the alarm on once and leave it on; it only sounds during those hours
  - **alarm history**, plus an **alarm log** in Alarm status (when the alarm started or stopped, and when camera links dropped)
- **SD-card playback**: browse recordings by day and play them, with pause and sound
- **Camera search** on your Wi-Fi, and automatic following if a camera's address changes
- **Video settings** (key-frame interval) per camera
- **Detection settings** per camera: switch the motion alarm and human detection on or off without iCSee or the internet
- No account, no cloud, no internet needed. Camera passwords are stored encrypted on the phone

## Requirements

- An Android phone (Android 7.0 or newer)
- iCSee / XMeye cameras on the same Wi-Fi network as the phone
- The camera's user name (usually `admin`) and password

You still need the iCSee app **once** to connect a new camera to your Wi-Fi. After that,
LocalCam can do the rest.

## Install

1. Download the latest `LocalCam-x.y.apk` from the [Releases](../../releases) page.
2. Open the file on your phone. If asked, allow installing apps from this source.
3. Open LocalCam, tap **+** and choose **Search the network**.

## Using the alarm

The alarm has **two kinds of switch**:

1. **The main switch**: 🔔 at the top of the screen (or ⚙️ › Alarm). It switches the whole alarm on or off.
2. **A switch per camera**: chooses *which* cameras may set off the alarm (long-press a camera, or ⚙️ › Cameras with alarm).

A camera only sets off the alarm when **both** its own switch and the main switch are on.

**Example.** You have three cameras: *Front gate*, *Street* and *Back gate*. At night you only want the two gates to set off the alarm.

- Tap 🔔 at the top, tick *Front gate* and *Back gate*, and confirm.
- The names now show: Front gate 🔔, Street 🔕, Back gate 🔔.
- Leave it like that. With **alarm hours** set (for example 18:00 – 05:00), it stays quiet during the day, so there is no need to switch it off every morning.
- Going out for the evening and want *Street* watched too? Long-press *Street* › Switch alarm ON.
- Want no alarm at all? Tap 🔔 at the top. Every camera shows 🔕, and your choice of cameras is kept for next time.

Good to know:

- 🔔 next to a name means this camera will set off the alarm right now; 🔕 means it won't.
- Switching on one camera while the alarm is off also switches the main alarm on.
- Switching off the last camera also switches the main alarm off.
- ⚙️ › Alarm status shows whether each camera is really being watched, with a log of when connections dropped.
- **Ignore very short detections** (on by default): at night, insects or bats near the camera's infrared lights can fool its person detection for a split second. LocalCam skips detections shorter than 1½ seconds, unless another one follows within 30 seconds. Skipped ones are listed in Alarm history as "very short, ignored".

### Keeping the alarm working with the screen off

Phones try to save battery by stopping apps in the background. In LocalCam open
**⚙️ Settings › Keep the alarm running** and choose **Allow**.

On **Huawei / Honor** phones also go to **Settings › Battery › App launch › LocalCam**, switch
off *Manage automatically* and switch on **Auto-launch**, **Secondary launch** and
**Run in background**. Other brands (Xiaomi, Samsung, Oppo…) have similar settings; see
[dontkillmyapp.com](https://dontkillmyapp.com).

## Supported cameras

There is no complete list of makes and models, and there can't be one. Hangzhou Xiongmai makes
the electronics and firmware for well over 100 brands, and most of the cameras are sold
unbranded or under shop brands that change all the time. What matters is the **firmware inside**,
not the name on the box.

### Is my camera likely to work?

Your camera very probably uses Xiongmai firmware, and should work with LocalCam, if:

- it is set up with one of these apps: **iCSee**, **iCSee Pro**, **XMEye**, **XMEye Pro**,
  **JFeye** or **Goodeye**, or
- the iCSee app shows a **serial number / cloud ID** in the device info, and
- the camera answers on **TCP port 34567** on your network.

A network scanner may show the camera's maker as *Shenzhen iComm Semiconductor* (or similar).
That is the maker of the camera's **Wi-Fi chip**, not of the camera itself.

### Tested cameras

These models were used to develop and test LocalCam. Live view, full screen, pan/tilt, saved
positions, sound, two-way talk, the person-detection alarm and SD-card playback all work on them.

| Device version (iCSee › About Device) | Firmware | Video |
|---|---|---|
| X2-WQ-BL | V5.00.R02.000807D5 | H.265 |
| X4C-WQ-BL | V5.00.R02.000807D9 | H.265 |

To find your camera's model: in iCSee open the camera › ⚙️ Settings › **About Device** and look at
**Device Version**.

Have a different model? Please open an [issue](../../issues) with the model name and tell us what
works and what doesn't. It will be added to this table. That's how LocalCam gets better.

## Reporting a problem

Please include:

- the camera model (as shown in iCSee) and its firmware version, if you know it
- your phone model and Android version
- what you did, what you expected and what happened
- screenshots if possible

## Building from source

Open the project in **Android Studio** (2025 or newer), let Gradle sync, and press ▶ Run.

## How it works

LocalCam uses the cameras' own local protocol (TCP port 34567, often called "DVRIP" or
"Sofia"), the same one iCSee uses on the local network. Video (H.264/H.265) is decoded with
the phone's built-in decoder. RTSP (port 554) is used as a backup if a camera doesn't answer
on its own protocol.

The protocol details come from the open-source community, especially
[go2rtc](https://github.com/AlexxIT/go2rtc) and
[python-dvr](https://github.com/OpenIPC/python-dvr). Thank you!

## Credits

LocalCam was designed and tested by **Coisvs**, with the code written with help from
**Claude**, an AI assistant by Anthropic.

## Licence

LocalCam is free software, released under the **GNU General Public License v3.0**.
See [LICENSE](LICENSE).

LocalCam is an independent project. It is not made by, endorsed by or connected with the makers of
iCSee, XMeye or Xiongmai. Those names are used only to describe which cameras it works with.
