# phonefs

**phonefs** gives you a sysfs-style way to inspect and control your Android phone from your computer (or locally if you prefer) without root access. It uses SSH, which means you get auth and encryption for free. And most information can be read without much parsing.

You can use it remotely from a computer, or you can use it locally to help your Termux scripts access Android functions. You can do this with Termux:API of course, but there are certain distinctions which I'll get to [later in the document](#differences-with-termuxapi).

The concept is simple, your phone shows up as a tree of files. You can, for example...

```bash
# ...read battery capacity...
ssh -p 2222 <phone_ip> cat /battery/capacity

# ...or watch for its changes.
ssh -p 2222 <phone_ip> watch /battery/capacity

# You can also write something to change device setting...
ssh -p 2222 <phone_ip> write /screen/brightness 80

# ...and watch for its changes too.
ssh -p 2222 <phone_ip> watch /screen/brightness
```

There are README files scattered throughout the tree if you ever need documentation, you just need to browse the built-in shell to find the file (simply `ssh -p 2222 <phone_ip>`, then `ls` and `cd` as usual) and then `cat` it. Everything works the way you expect.

A phonefs tree looks something like this:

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

You can read, write, or watch for changes on each file (depending on the file). Certain files (e.g. `capture_*` files in camera) are action files that are used with the `action` command. Those files take parameters and print action results to stdout.

## What You Can Do

- Check your battery
- Launch apps and see which one is in the foreground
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

1. Download **phonefs** from [releases](https://github.com/kyufie/phonefs/releases).
2. Open **phonefs** on your phone and add your OpenSSH public key under **Authorized Keys**.
3. Tap **Start** in the app. By default, **phonefs** listens locally on `127.0.0.1:2222`. You can change it to bind to other addresses if you want remote access.
4. Connect from your computer or locally (e.g. with Termux)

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

### General Commands

See what's available in any folder:

```bash
# List what's available in the root directory
ls /
# Read the included documentation for what's available under /system
cat /system/README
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

### Reacting to Events

Since `watch` flushes each update line-by-line, you can pipe it straight into `while read`. For example, reacting to a Quick Settings tile tap:

```bash
# /tile/1/events outputs click<TAB><time_ms>
ssh -p 2222 <ip> watch /tile/1/events | while IFS=$'\t' read -r event time_ms; do
    echo "Tile 1 tapped at $time_ms"
    # Run your command here (e.g. toggle a smart light, start a backup)
done
```

If you want to wait for a value threshold (like battery level):

```bash
ssh -p 2222 <ip> watch /battery/capacity | while read -r pct; do
    if [ "$pct" -ge 80 ]; then
        # Run your command here
        break
    fi
done
```

`watch` also supports `-1` (`--once`) to exit after the next event, and `-t <sec>` (`--timeout <sec>`) to exit with status `124` if nothing arrives in time:

```bash
# Block until the next tile tap, or time out after 30 seconds
if ssh -p 2222 <ip> watch -1 -t 30 /tile/1/events >/dev/null; then
    echo "Confirmed!"
else
    echo "Timed out waiting for tap" 
fi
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

## Differences With Termux:API

This app is somewhat comparable to Termux:API in scope.

The biggest difference is in how the operations are done. Termux:API organizes things as a flat set of commands whereas phonefs uses a hierarchy of files and folders that you can read, write, or watch. Because of it, discovering things is easy since related functions are organized using directories.

phonefs also supports remote access (as well as the auth and encryption bits that come with it). Termux:API can be used remotely as well (with Termux:API + Termux + sshd combo), but phonefs doesn't require Termux on the target device.

phonefs prioritizes plain-text input and output, whereas Termux:API is mostly JSON only. One file exposes one piece of information (with some exceptions) so the result of each query can be piped directly for further processing. You can also leverage the SIMD-esque `cat <file1> <file2>` to batch multiple reads together. JSON output (through `<name>.json` files) for tabular data may also be added in the future.

phonefs has an always-open communication channel, so in a local context it's a lot faster to invoke than Termux:API. If you're wondering about the memory footprint, the service is sitting at around ~16.2 MB PSS at idle.

## Additional Permissions

Some Android skins add their own permission on top of **Display over other apps**. If it's denied, the system may block certain functionalities (such as biometric dialog and app launch) while the app isn't visible.

For example, Xiaomi HyperOS has the non-standard **Open new windows while running in the background** permission in the app permission settings. Other ROMs may use different name so please check yours if you encountered a problem.

## About Exposing Your Server

By default, **phonefs** binds to `127.0.0.1:2222`, meaning it is only reachable from the device itself or via a local tunnel such as `adb forward`.

If you change the listen address to a specific network interface or `0.0.0.0` (all interfaces), the SSH server becomes reachable from other devices over Wi-Fi, hotspot, VPN, or mobile data.

You should never expose the server to the broader network unless you really need it and know the risks involved and the ways to mitigate them.

Although **phonefs** enforces key-only SSH authentication, anyone who has an authorized private key can read device state and trigger hardware or system controls for any Android permissions you've granted.

Only add trusted OpenSSH public keys, and use key options (such as "Forced Command" or "Limit Access to Paths") to limit what a key can access.

## Disclaimer

**phonefs** is provided "as is", without warranty of any kind. You are solely responsible for how you configure and use this app. The author is not responsible or liable for any damages, unauthorized access, data loss, hardware issues, or other consequences resulting from the use or misuse of **phonefs**.

## Building from Source

If you want to build or test the app yourself:

```bash
./gradlew testDebugUnitTest    # Run unit tests
./gradlew assembleDebug        # Build the debug APK
```

## Afterword

This app is still very early in development. My plan is to extend it further until roughly comparable to other, more common automation apps out there in terms of feature set. Any bug report or feedback is welcome.
