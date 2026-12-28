# phonefs

**phonefs** gives you a sysfs-style way to inspect and control your Android phone from your computer (or locally if you prefer). It uses SSH, which means you get auth and encryption for free. And most information can be read without much parsing.

Once you open the app and start the server, your phone exposes its battery, sensors, network status, etc. as files and folders over SSH that you can explore using the interactive shell.

```
/
├── battery/
│   ├── capacity                # Remaining charge (0-100%)
│   ├── status                  # charging, discharging, full, ...
│   ├── plugged                 # none, ac, usb, wireless, dock
│   └── temperature             # Battery temperature (°C)
├── button/
│   ├── events                  # Watch hardware button press/release events
│   ├── volume_up/
│   │   ├── events              # Volume up button events
│   │   └── grab                # Intercept button instead of passing to Android
│   └── volume_down/ ...
├── camera/
│   ├── present                 # Whether any camera hardware is present
│   ├── default/
│   │   ├── formats             # Supported formats & resolutions
│   │   ├── capture_<format>    # Take a photo
│   │   └── flash/
│   │       ├── enabled         # Toggle torch (true/false)
│   │       └── strength        # Torch brightness level
│   └── back/, front/, external/ ...
├── sensor/
│   ├── accelerometer/{present, default/, 0/, ...}
│   ├── light/{present, default/, 0/, ...}
│   ├── proximity/{present, default/, 0/, ...}
│   └── ...
├── notification/
│   ├── ...
...
```

You can read, write, or watch for changes on each file.

## What You Can Do

- Check your battery
- Read hardware sensors
- Monitor your connections
- See what's playing and control playback
- View system info
- Trigger your own scripts from Quick Settings tiles
- Trigger vibrations
- React to the volume buttons
- And more

## Getting Started

<p align="center">
  <img src="docs/screenshots/main.png" width="320" alt="phonefs app showing SSH Server and Authorized Keys cards" />
</p>

1. Open **phonefs** on your phone and add your OpenSSH public key under **Authorized Keys**.
2. Tap **Start** in the app. By default, **phonefs** listens locally on `127.0.0.1:2222`.
3. Connect from your computer or locally (e.g. with Termux)

   Open an interactive shell (change localhost to your phone's IP if connecting remotely):

   ```bash
   ssh -p 2222 localhost
   ```  

   Or run a quick one-off command:

   ```bash
   # Watch for changes in battery capacity
   ssh -p 2222 localhost watch /battery/capacity
   ```

## Examples

See what's available in any folder:

```bash
# List what's available in the root directory
ls /
# Read the included documentation for what's available under /system
cat /system/README
```

Check your battery level and status:

```bash
cat /battery/capacity /battery/status
```

Watch your light sensor for changes:

```bash
watch /sensor/light/default/value
```

Dim your screen brightness:

```bash
write /screen/brightness 80
```

Post or watch notifications:

```bash
action /notification/post "Hello from SSH"
watch /notification/events
```

Pause the music or jump to 1:30:

```bash
cat /media/title /media/artist
action /media/control pause
write /media/position_ms 90000
```

Set up a Quick Settings tile and wait for taps (add the **PhoneFS 1** tile from your Quick Settings editor first):

```bash
write /tile/1/label "Desk lamp"
write /tile/1/icon lightbulb
watch /tile/1/events
```

List available commands:

```bash
help
```

## Recommended Client Setup

If you plan to run lots of quick `ssh` commands from scripts or your terminal, you can tell OpenSSH to reuse a single background connection in your `~/.ssh/config`:

```sshconfig
Host phonefs
    # Change the following to your phone's IP address
    HostName 127.0.0.1
    Port 2222
    ControlMaster auto
    ControlPath ~/.ssh/cm-%C
    ControlPersist 10m
```

After your first `ssh phonefs ...` command, next commands reuse the open connection immediately without waiting for a new SSH handshake.

## About Exposing Your Server

By default, **phonefs** binds to `127.0.0.1:2222`, meaning it is only reachable from the device itself or via a local tunnel such as `adb forward`.

If you change the listen address to a specific network interface or `0.0.0.0` (all interfaces), the SSH server becomes reachable from other devices over Wi-Fi, hotspot, VPN, or mobile data.

You should never expose the server to the broader network unless you really need it and that you know the risks involved and the ways to mitigate them.

Although **phonefs** enforces key-only SSH authentication, anyone who has an authorized private key can read device state and trigger hardware or system controls for any Android permissions you've granted.

Only add trusted OpenSSH public keys, and use key options (such as "Forced Command" or "Limit Access to Paths") to limit what a key can access.

## Disclaimer

**phonefs** is provided "as is", without warranty of any kind. You are solely responsible for how you configure, and use this app. The author is not responsible or liable for any damages, unauthorized access, data loss, hardware issues, or other consequences resulting from the use or misuse of **phonefs**.

## Building from Source

If you want to build or test the app yourself:

```bash
./gradlew testDebugUnitTest    # Run unit tests
./gradlew assembleDebug        # Build the debug APK
```

## Afterword

This app is still very early in development. Any bug report or feedback is welcome.
