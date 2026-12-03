# rawcast

Record a screencast as two raw files: the screen with your microphone and
the desktop audio as two separate tracks, and the webcam picture. No OBS, no
scenes, no overlays. The picture-in-picture, the audio mix, cuts and captions
happen later in the editor. A clap at the start, seen in the webcam and heard
in the screencast, aligns the two.

```
record sample
Recording into /home/max/Videos/Recordings/2026-10-21T11:56-sample
Wait for the sound, clap once, then start. Enter stops both recordings.
Both recorders are running: clap, then go.
```

The sound (`RAWCAST_READY_SOUND`) plays once both files grow, a few seconds
after the start: the cue to clap once, hands in the picture, and start
talking.

```
~/Videos/Recordings/2026-10-21T11:56-sample/
├── screen.mkv   full resolution, 60 fps, H.264, two opus tracks: microphone, desktop audio
└── webcam.mkv   3840x2160, 30 fps, HEVC (~140 MB/min), no audio
```

Three babashka scripts:

| script | does |
|---|---|
| `record [--mute] [name]` | records both, into one dated folder; `--mute` silences the speakers meanwhile |
| `record-screen [out.mkv]` | records the screen |
| `record-webcam [out.mkv]` | records the webcam |

Enter or Ctrl-C stops a recording. The files are finalized before the script
exits. A recorder that stops on its own is reported at once, see
[When a recorder fails](#when-a-recorder-fails).

## Why

On KDE Plasma (Wayland) nothing simple records the screen: `ffmpeg -f x11grab`
sees only XWayland windows and `kmsgrab` needs root. The screen therefore goes
through the xdg-desktop-portal via [gpu-screen-recorder](https://git.dec05eba.com/gpu-screen-recorder/about/),
the webcam through ffmpeg. Two files instead of one composite keep every pixel
of both sources for the edit.

The desktop audio (what the speakers play: a video in the browser, a
notification) is a second track of `screen.mkv`, not mixed into the
microphone. A mix cannot be undone; separate tracks can be balanced, ducked or
muted in the edit, a video that was too loud or a notification that went off
is one fader away, and the clap stays a clean spike on the microphone
track. A second track in the same file shares the clock with the
first; a separate file would need its own alignment.

With speakers the microphone hears the desktop audio a few milliseconds late,
which sounds hollow on top of the clean track. Wear headphones, or record with
`record --mute`: the speakers are muted while recording and come back when it
stops. PipeWire takes the monitor before the mute, so the desktop audio track
is recorded all the same; you just do not hear it.

## Requirements

- [babashka](https://babashka.org/)
- gpu-screen-recorder as Flatpak:
  `flatpak install flathub com.dec05eba.gpu_screen_recorder`
- an ffmpeg with the `pulse` input device and your camera encoder
  (`hevc_nvenc`). The Ubuntu package `ffmpeg` has both; the
  Homebrew build has neither, hence the default `/usr/bin/ffmpeg`.
- `pactl` (pulseaudio-utils) and `setsid` (util-linux)

Written for a laptop with KDE Plasma 6.4 on Wayland, PipeWire, an Intel +
NVIDIA GPU, a 4K monitor, an Elgato Facecam 4K (MJPEG) and a Shure MV7 USB
microphone. Other setups need the settings below. For a 4K monitor and a 4K
webcam on a hybrid-GPU laptop, read [docs/hardware.md](docs/hardware.md)
first: which port the monitor uses decides whether the screencast loses
frames.

## Install

```
git clone https://github.com/maxweber/rawcast ~/bin/rawcast
echo 'export PATH="$HOME/bin/rawcast:$PATH"' >> ~/.bashrc
```

Open a new shell, then `record`, `record-screen` and `record-webcam` are
commands. Without the PATH line call them as `~/bin/rawcast/record`.

The first `record-screen` run shows the desktop's screen picker: pick the
screen. gpu-screen-recorder stores the portal token and restores it on every
later run (`-restore-portal-session yes`), so the picker does not come back.
To pick a different screen, delete
`~/.var/app/com.dec05eba.gpu_screen_recorder/config/gpu-screen-recorder/restore_token`.

## Settings

Environment variables, defaults in `lib/rawcast.clj`:

| variable | default | |
|---|---|---|
| `RAWCAST_MIC` | `alsa_input.usb-Shure_Inc_Shure_MV7-00.mono-fallback` | source name from `pactl list short sources` |
| `RAWCAST_DESKTOP_AUDIO` | `default_output` | second audio track of the screen: `default_output`, `app:chrome`, `app-inverse:slack` or `device:<name>` from `gpu-screen-recorder --list-audio-devices`; empty for no second track |
| `RAWCAST_CAMERA` | `/dev/v4l/by-id/usb-Elgato_Elgato_Facecam_4K_*-video-index0` | a video device; a glob picks the first match. The by-id names survive replugging, `/dev/videoN` do not |
| `RAWCAST_CAMERA_SIZE` | `3840x2160` | an MJPEG mode of the camera, see `ffmpeg -f v4l2 -list_formats all -i /dev/video0` |
| `RAWCAST_CAMERA_FPS` | `30` | |
| `RAWCAST_CAMERA_ENCODER` | `hevc_nvenc` | HEVC on the NVIDIA GPU, preset p1: 4K30 at ~1.6x realtime, ~19 Mbit/s. `copy` keeps the camera's MJPEG (~68 Mbit/s, no GPU needed); `h264_nvenc` (~0.8x realtime at 4K, too slow) or `libx264` (CPU, ~0.5x) |
| `RAWCAST_FFMPEG` | `/usr/bin/ffmpeg` | |
| `RAWCAST_SCREEN_FPS` | `60` | |
| `RAWCAST_READY_SOUND` | `/usr/share/sounds/freedesktop/stereo/complete.oga` | `record` plays it once both recorders write: start talking. Empty for no sound |
| `RAWCAST_RECORDINGS` | `~/Videos/Recordings` | somewhere in your home: the Flatpak has its own `/tmp` |

`record` and `record-screen` refuse to start when the microphone is not
connected, rather than recording with whatever input is the default.
`record` and `record-webcam` refuse when the camera is missing or does not offer
`RAWCAST_CAMERA_SIZE`. That catches a USB 3 camera on a USB 2 link: a plug
that did not seat right, a USB 2 cable or port. It still works there, but
without its 4K modes. Unplug it, plug it in again, check `lsusb -t` for
5000M.

Quality and codec of the screen are the `command` fn in `record-screen`
(`-k h264 -q very_high`, see `gpu-screen-recorder --help`), those of the
webcam the `encoder-args` map in `record-webcam`.

## How stopping works

Two traps shaped the scripts, both found by test recordings that came back
without a duration:

- A signal to `flatpak run` never reaches the program inside the sandbox; the
  recorder survives as an orphan. `record-screen` finds the
  `gpu-screen-recorder` process among the descendants of the wrapper and
  sends SIGINT to it directly.
- ffmpeg skips writing the mkv trailer when it receives a second signal
  ("Immediate exit requested"). A Ctrl-C in the terminal would be that second
  signal, so both recorders run under `setsid` in their own session, and the
  scripts send exactly one SIGINT, whether stopped by Enter, Ctrl-C or a
  SIGTERM from the parent.

## When a recorder fails

If ffmpeg or gpu-screen-recorder exits while the script still waits for
Enter, the script says so on stderr right away, so you learn it during the
recording and not after it:

```
record-webcam: ffmpeg stopped (exit 171), the webcam is NOT being recorded
record-webcam: if the error above is about hevc_nvenc or CUDA, record with RAWCAST_CAMERA_ENCODER=copy
```

At the stop such a script prints no `Saved` and exits with 1. The same
happens when the file is missing or empty. `record` then prints
`record-webcam exited with 1`. The recorder's exit code alone cannot tell,
because ffmpeg exits with 255 after the SIGINT that stops it.

`hevc_nvenc` fails whenever CUDA does, for example after an NVIDIA driver
update until the next reboot (`nvidia-smi` says "Driver/library version
mismatch"). Record with `RAWCAST_CAMERA_ENCODER=copy` until then.

## In the editor

Import both files and align them by the clap: the frame where the hands meet
in webcam.mkv on the clap's spike in the screencast audio. webcam.mkv has no
audio: a microphone track recorded with it drifted up to 1.5 s from the
picture, differently in every recording. The screencast's first audio track is
the voice, its second the desktop audio; all three editors can put each track
of a clip on its own timeline track, where the desktop audio gets its own
level or a cut.

DaVinci Resolve does not import mkv; remux without re-encoding first:

```
ffmpeg -i webcam.mkv -c copy webcam.mp4
ffmpeg -i screen.mkv -c copy screen.mp4
```

## License

MIT, see LICENSE.
