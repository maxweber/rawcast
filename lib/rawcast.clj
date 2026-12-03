(ns rawcast
  "Settings and helpers shared by the rawcast scripts. Every setting has a
  default for the machine rawcast was written on and an environment variable
  to override it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(defn setting [env-var default]
  (or (System/getenv env-var) default))

(def mic
  "PulseAudio/PipeWire source name of the microphone, see
  `pactl list short sources`."
  (setting "RAWCAST_MIC" "alsa_input.usb-Shure_Inc_Shure_MV7-00.mono-fallback"))

(def desktop-audio
  "Second audio track of the screen recording, a gpu-screen-recorder audio
  source: default_output (what the speakers play), app:chrome (one
  application), app-inverse:slack (everything but one application) or
  device:<name> from `gpu-screen-recorder --list-audio-devices`. Empty: no
  second track."
  (setting "RAWCAST_DESKTOP_AUDIO" "default_output"))

(defn first-match
  "The first path that matches a glob such as /dev/v4l/by-id/usb-*-index0, or
  the pattern itself when nothing matches (a plain path, or a camera that is
  not plugged in)."
  [pattern]
  (if (str/includes? pattern "*")
    (let [dir (fs/parent pattern)]
      (or (when (fs/directory? dir)
            (first (sort (map str (fs/glob dir (str (fs/file-name pattern)))))))
          pattern))
    pattern))

(def camera
  "The camera's video device. A glob picks the first match: the
  /dev/v4l/by-id/ names stay the same across replugging, /dev/videoN do not."
  (first-match
   (setting "RAWCAST_CAMERA" "/dev/v4l/by-id/usb-Elgato_Elgato_Facecam_4K_*-video-index0")))

(def camera-size
  (setting "RAWCAST_CAMERA_SIZE" "3840x2160"))

(def camera-fps
  (setting "RAWCAST_CAMERA_FPS" "30"))

(def camera-encoder
  "hevc_nvenc (NVIDIA, the default), h264_nvenc, libx264 (CPU) or copy (the
  camera's MJPEG as it is). hevc_nvenc at preset p1 encodes 4K30 at ~1.6x
  realtime with ~19 Mbit/s; the MJPEG is ~68 Mbit/s. h264_nvenc at its
  slower presets manages only ~0.8x realtime at 4K, frames get lost."
  (setting "RAWCAST_CAMERA_ENCODER" "hevc_nvenc"))

(defn h264-args
  "H.264 and HEVC need 4:2:0 for most players and a keyframe every two
  seconds."
  [codec-args]
  (concat codec-args
          ["-pix_fmt" "yuv420p" "-g" (str (* 2 (parse-long camera-fps)))]))

(def encoder-args
  "ffmpeg arguments per camera encoder, constant quality."
  {"copy" ["-c:v" "copy"]
   "hevc_nvenc" (h264-args ["-c:v" "hevc_nvenc" "-preset" "p1"
                            "-rc" "vbr" "-cq" "26" "-b:v" "0" "-tag:v" "hvc1"])
   "h264_nvenc" (h264-args ["-c:v" "h264_nvenc" "-preset" "p5" "-tune" "hq"
                            "-rc" "vbr" "-cq" "20" "-b:v" "0"])
   "libx264" (h264-args ["-c:v" "libx264" "-preset" "veryfast" "-crf" "20"])})

(defn encoder
  "The ffmpeg arguments of RAWCAST_CAMERA_ENCODER."
  []
  (or (encoder-args camera-encoder)
      (throw (ex-info (str "unknown RAWCAST_CAMERA_ENCODER " camera-encoder)
                      {:known (keys encoder-args)}))))

(def ffmpeg
  "Needs the pulse input device and the camera encoder compiled in."
  (setting "RAWCAST_FFMPEG" "/usr/bin/ffmpeg"))

(def screen-fps
  (setting "RAWCAST_SCREEN_FPS" "60"))

(def ready-sound
  "Played once both recorders are writing, the cue to start talking. A file
  paplay plays; empty: no sound."
  (setting "RAWCAST_READY_SOUND" "/usr/share/sounds/freedesktop/stereo/complete.oga"))

(def recordings-dir
  (setting "RAWCAST_RECORDINGS" (str (fs/home) "/Videos/Recordings")))

(defn mic-connected? []
  (str/includes? (:out (p/shell {:out :string} "pactl list short sources"))
                 mic))

(defn require-mic!
  "Refuses to record with whatever microphone happens to be the default."
  [script]
  (when-not (mic-connected?)
    (binding [*out* *err*]
      (println (str script ": microphone " mic " not found, refusing to record.")))
    (System/exit 1)))

(defn camera-mjpeg-sizes
  "The MJPEG frame sizes the camera offers right now, empty when it is
  missing."
  []
  (let [{:keys [err]} (p/shell {:out :string :err :string :continue true}
                               ffmpeg "-hide_banner" "-f" "v4l2"
                               "-list_formats" "compressed" "-i" camera)]
    (some->> (str/split-lines err)
             (keep #(second (str/split % #"Motion-JPEG\s*:")))
             (first)
             (re-seq #"\d+x\d+")
             (set))))

(defn require-camera!
  "Refuses to record without the camera or without RAWCAST_CAMERA_SIZE. A USB
  3 camera that ends up on a USB 2 link (a plug that did not seat, a USB 2
  cable or port) works, but without its 4K modes: the recording would be in
  a lower resolution than expected."
  [script]
  (let [sizes (camera-mjpeg-sizes)
        problem (cond
                  (empty? sizes)
                  (str "camera " camera " not found, is it plugged in? A"
                       " camera that was just plugged in needs a few seconds")
                  (not (sizes camera-size))
                  (str "camera " camera " offers MJPEG only in "
                       (str/join " " (sort sizes)) ", not " camera-size
                       ". On a USB 2 link a 4K camera loses its 4K modes:"
                       " unplug it and plug it in again (flip the plug), see"
                       " `lsusb -t`"))]
    (when problem
      (binding [*out* *err*]
        (println (str script ": " problem ", refusing to record.")))
      (System/exit 1))))

(defn timestamp []
  (.format (java.time.LocalDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm")))

(defn default-output [file-name]
  (str recordings-dir "/" (timestamp) "/" file-name))

(defn interrupt!
  "SIGINT, the Ctrl-C on which both ffmpeg and gpu-screen-recorder finalize
  their file. A plain process, p/shell would register a shutdown hook, which
  fails inside a shutdown hook."
  [pid]
  @(p/process ["kill" "-INT" (str pid)]))

(defn watch!
  "Prints an alarm to stderr the moment the recorder exits on its own, that
  is while `stopping` is still false. A recorder that fails at startup (a
  broken camera encoder) or dies midway leaves the script waiting for Enter;
  the user must learn it during the recording, not after it. The map names
  the script, the recorder program, what it records and an optional hint."
  [{:keys [script program source hint]} proc stopping]
  (future
    (let [{:keys [exit]} @proc]
      (when-not @stopping
        (binding [*out* *err*]
          (println (str script ": " program " stopped (exit " exit "), the "
                        source " is NOT being recorded"))
          (when hint
            (println (str script ": " hint))))))))

(defn non-empty? [file]
  (and (fs/regular-file? file) (pos? (fs/size file))))

(defn finish!
  "After the stop: Saved when the recorder was still running at the Enter key
  and left a non-empty file. Otherwise the reason on stderr and exit 1, so
  that `record` reports it. The exit code alone cannot tell: ffmpeg exits
  with 255 after the SIGINT that stops it."
  [{:keys [script program]} output running? exit]
  (let [problem (cond
                  (not (non-empty? output))
                  (str "NOT saved, " output " is missing or empty")
                  (not running?)
                  (str "NOT saved completely, " program " had stopped before"
                       " the Enter key (exit " exit "), " output
                       " holds only the part before"))]
    (when problem
      (binding [*out* *err*]
        (println (str script ": " problem)))
      (System/exit 1))
    (println "Saved" output)))
