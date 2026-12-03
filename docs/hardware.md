# Hardware notes: 4K screen and 4K webcam on a hybrid-GPU laptop

Notes from setting up rawcast on a laptop with an Intel iGPU and an NVIDIA
dGPU (KDE Plasma on Wayland), recording a 4K60 external monitor and a 4K30
USB webcam at the same time. These traps are easy to miss because
everything *looks* like it works.

## Connect the monitor to a port of the GPU that draws the desktop

On a hybrid laptop each video output is wired to one of the two GPUs, and
the wiring differs per port. KDE draws the desktop on the iGPU. A monitor on
a port wired to the dGPU gets every frame copied from the iGPU to the dGPU,
and the screen capture (xdg-desktop-portal) has to copy it back. The result:
playback on that monitor stutters while recording, and the screencast holds
far fewer distinct frames than it should. In our case a 30 fps video played
during the recording showed up with ~15 distinct frames per second, ~7 once
the webcam was encoding on the dGPU as well. On a port of the iGPU: 30 of 30.

Which GPU drives which output:

```
for c in /sys/class/drm/card[0-9]; do
  echo "$(basename $c) $(basename $(readlink $c/device/driver)):" \
       $(ls $c | grep -E '^card[0-9]-')
done
for s in /sys/class/drm/card*-*/status; do echo "$s $(cat $s)"; done | grep -w connected
```

`i915`/`xe` is the Intel GPU, `nvidia` the dGPU. Put the monitor on a
connector of the GPU KDE draws on (often HDMI or a USB-C port that is not
wired to the dGPU; check, do not assume). After switching ports, KDE may
pick a different display scale for the monitor, and the screen picker of
`record-screen` may come back once.

## Check the screencast for lost frames

gpu-screen-recorder records at a constant frame rate (`-fm cfr`): lost
frames are filled with repeats, so the frame count and the timestamps look
perfect. Count the distinct frames instead, while something moves at a
known rate on the screen:

```
mpv --fs --fs-screen-name=<output> --length=20 "av://lavfi:testsrc2=s=1920x1080:r=30" &
(sleep 22; echo) | record-screen ~/Videos/Recordings/check.mkv

ffmpeg -i ~/Videos/Recordings/check.mkv -map 0:v \
  -vf "scale=640:360,mpdecimate=hi=200:lo=50:frac=0.05,showinfo" -f null - 2>&1 |
  grep -c pts_time
```

Divide by the seconds the test pattern ran: it should come out at ~30. The
output must be in your home, not `/tmp` (the Flatpak has its own `/tmp`).

## A 4K USB camera needs a USB 3 link

A USB 3 camera that ends up on a USB 2 link still works, but loses its 4K
modes (USB 2 carries ~1080p MJPEG at most). A plug that did not seat right
is enough, and some ports fall back to USB 2 or drop the camera
mid-recording. Check the speed after plugging in:

```
lsusb -t | grep -i video    # 5000M or more, not 480M
```

Some cameras also report a different product name or ID on USB 2 (for
example a `[USB2]` suffix). `record` refuses to start when the camera does
not offer `RAWCAST_CAMERA_SIZE`, so a 1080p fallback cannot go unnoticed.
If a port misbehaves repeatedly, use another one.

## Encoding 4K webcam video live

The camera sends 4K30 MJPEG (~70 Mbit/s). Measured on a 13th-gen Intel
laptop CPU with an RTX 40-series laptop GPU:

| step | speed |
|---|---|
| MJPEG decoding alone | ~3x realtime |
| + conversion to yuv420p | ~1.7x |
| `h264_nvenc` preset p5 | ~0.8x, too slow: frames get lost |
| `h264_nvenc` preset p1 | ~1.2x |
| `hevc_nvenc` preset p1 | ~1.6x, ~19 Mbit/s (the default) |
| `libx264` veryfast (CPU) | ~0.5x |

The bottleneck is the GPU's video encoder, not the decoding. A laptop GPU
has one encoder unit, so splitting the video into chunks and encoding them
in parallel does not help. Lossless FFV1 is no way to save space: ~300
Mbit/s, four times the MJPEG.

The screen recording does not compete for that encoder:
gpu-screen-recorder encodes on the GPU it captures from (here the iGPU), the
webcam goes to NVENC. If NVENC fails (after a driver update until the next
reboot), `RAWCAST_CAMERA_ENCODER=copy` keeps the camera's MJPEG, which needs
no encoder.

## Why webcam.mkv has no audio: clap instead

A microphone track recorded next to the camera in one ffmpeg process would
not stay in sync with the picture:

- By default ffmpeg moves each input to start at zero on its own. Camera
  and microphone open at different moments, so the picture ended up off by
  up to 1.5 s, by a different amount in every recording.
- `-use_wallclock_as_timestamps` stamps a frame when ffmpeg reads it, which
  at 4K was ~1.5 s after the capture.
- `-ts mono2abs` with `-copyts` came closest (the camera's own delay of
  ~0.1 s remained), but still did not hold up in a real recording.

The screencast carries the voice anyway. So `record` plays a sound once
both recorders write; clap once with your hands in the picture, then
start. The clap is a sharp spike on the screencast's microphone track and a
visible moment in the webcam picture: put the frame where the hands meet on
the spike, and the two files are aligned to the frame.

A test for any sync setup: clap a few times and compare the audio spikes
with the frames where the hands meet (or show a white flash with a beep).
Comparing two microphone tracks with each other says nothing about the
picture.
