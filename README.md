# phonefs

**phonefs** gives you a sysfs-style way to inspect and control your Android phone from your computer (or locally if you prefer). It uses SSH, so you get auth and encryption for free and most information can be `cat`-ed or `watch`-ed without additional parsing.

Once you open the app and start the server, your phone exposes its battery, sensors, network status, cameras, and flash controls as files and folders over SSH. Photos can be captured with the `action` command and saved as JPEG output.

## Getting Started

1. Open **phonefs** on your phone and add your OpenSSH public key under **Authorized Keys**.
2. Tap **Start** in the app. By default, **phonefs** listens locally on `127.0.0.1:2222`.
3. Connect from your computer or locally (e.g. with Termux)
   Open an interactive shell (change localhost to your phone's IP if connecting remotely):

   ```bash
   ssh -p 2222 localhost
   ```

   Or run a quick one-off command:

   ```bash
   ssh -p 2222 localhost cat /battery/capacity
   ```

### Key options

A key line may start with `restrict`, `no-pty`, `no-shell`, `command="..."`, `no-port-forwarding`, `no-agent-forwarding`, `no-X11-forwarding` or `no-user-rc`. Keys with any other option (such as `from=` or `expiry-time=`) are refused, because **phonefs** would not enforce it. Each public key can be added only once.

## What You Can Do

- Check your battery
- Read hardware sensors
- Inspect and tweak your screen
- Monitor your connections
- See what's playing and control playback
- View system info
- Trigger your own scripts from Quick Settings tiles
- And more

Almost every folder includes an auto-generated `README` file. Whenever you aren't sure what a file does, whether you can change it or what permission it requires, just run `cat README` in that folder.

## Examples

Check your battery level and status:

```bash
cat /battery/capacity /battery/status
```

Watch your light sensor for changes (press `Ctrl+C` to stop, or use `-1` to wait for a single change):

```bash
watch /sensors/light/default/value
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

Pause the music or jump to 1:30 (requires Notification Access):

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

Tapping a tile doesn't change its state, so write `/tile/1/state` (`active` or `inactive`) from your script. Tile settings aren't saved: they reset when the server stops.

See what's available in any folder:

```bash
ls /system
cat /system/README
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

## Building from Source

If you want to build or test the app yourself:

```bash
./gradlew testDebugUnitTest    # Run unit tests
./gradlew assembleDebug        # Build the debug APK
```

## Afterword

This app is still very early in development. Any bug report or feedback is welcome.
