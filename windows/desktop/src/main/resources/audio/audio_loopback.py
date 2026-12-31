import sys
import os
import time
import threading
import audioop
import signal

try:
    import pyaudiowpatch as pyaudio
    from pycaw.pycaw import AudioUtilities
except Exception as e:
    sys.stderr.write("IMPORT_ERROR %s\n" % e)
    sys.stderr.flush()
    sys.exit(2)

OUT_RATE = 48000
OUT_CH = 2
stop_evt = threading.Event()
log_lock = threading.Lock()


def log(msg):
    with log_lock:
        try:
            sys.stderr.write(str(msg) + "\n")
            sys.stderr.flush()
        except Exception:
            pass


def stdin_watcher():
    try:
        for line in sys.stdin:
            if line.strip().lower() in ("quit", "exit", "stop"):
                break
        stop_evt.set()
    except Exception:
        stop_evt.set()


threading.Thread(target=stdin_watcher, daemon=True).start()

def _sig(signum, frame):
    stop_evt.set()

for _s in ("SIGTERM", "SIGINT"):
    try:
        signal.signal(getattr(signal, _s), _sig)
    except Exception:
        pass

vol = None
original_mute = None


def restore_mute():
    if vol is not None and original_mute is not None:
        try:
            vol.SetMute(bool(original_mute), None)
            log("RESTORED mute=%s" % original_mute)
        except Exception as e:
            log("RESTORE_ERROR %s" % e)


def main():
    global vol, original_mute
    p = pyaudio.PyAudio()
    stream = None
    try:
        wasapi = p.get_host_api_info_by_type(pyaudio.paWASAPI)
        default = p.get_device_info_by_index(wasapi['defaultOutputDevice'])
        log("DEFAULT %s rate=%s ch=%s" % (default['name'], default['defaultSampleRate'], default['maxOutputChannels']))
        loop = None
        for lb in p.get_loopback_device_info_generator():
            base = default['name'].split('(')[0].strip()[:12]
            if base and base in lb['name']:
                loop = lb
                break
        if loop is None:
            raise RuntimeError("no loopback device found for default output")
        in_rate = int(loop['defaultSampleRate'])
        in_ch = int(loop['maxInputChannels'])
        log("LOOPBACK %s rate=%d ch=%d" % (loop['name'], in_rate, in_ch))

        # Mute the host endpoint; WASAPI loopback keeps capturing the audio mix while muted (verified).
        try:
            dev = AudioUtilities.GetSpeakers()
            vol = dev.EndpointVolume
            original_mute = vol.GetMute()
            if not original_mute:
                vol.SetMute(True, None)
            log("MUTED original_mute=%s" % original_mute)
        except Exception as e:
            log("MUTE_ERROR %s" % e)

        stream = p.open(format=pyaudio.paInt16, channels=in_ch, rate=in_rate, input=True,
                        input_device_index=loop['index'], frames_per_buffer=2048)
        out = sys.stdout.buffer
        state = None
        while not stop_evt.is_set():
            data = stream.read(2048, exception_on_overflow=False)
            if not data:
                break
            if in_ch == 1:
                data = audioop.tostereo(data, 2, 1, 1)
            elif in_ch > 2:
                # take the first two channels of each frame
                nframes = len(data) // (2 * in_ch)
                buf = bytearray(nframes * 4)
                for i in range(nframes):
                    src = i * 2 * in_ch
                    dst = i * 4
                    buf[dst:dst + 4] = data[src:src + 4]
                data = bytes(buf)
            if in_rate != OUT_RATE:
                data, state = audioop.ratecv(data, 2, OUT_CH, in_rate, OUT_RATE, state)
            off = 0
            while off < len(data) and not stop_evt.is_set():
                n = min(1920, len(data) - off)  # 10 ms at 48 kHz stereo 16-bit
                out.write(data[off:off + n])
                out.flush()
                off += n
    except Exception as e:
        log("AUDIO_ERROR %s" % e)
    finally:
        try:
            if stream is not None:
                stream.stop_stream()
                stream.close()
        except Exception:
            pass
        try:
            p.terminate()
        except Exception:
            pass
        restore_mute()
        try:
            sys.stdout.flush()
        except Exception:
            pass
        log("AUDIO_EXIT")


if __name__ == "__main__":
    main()