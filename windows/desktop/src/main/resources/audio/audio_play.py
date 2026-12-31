import os
import sys

try:
    import pyaudiowpatch as pyaudio
except Exception as e:
    sys.stderr.write("IMPORT_ERROR %s\n" % e)
    sys.exit(2)

RATE = 48000
CHANNELS = 2
CHUNK = 1920  # 10 ms at 48 kHz stereo 16-bit


def main():
    p = pyaudio.PyAudio()
    stream = None
    try:
        wasapi = p.get_host_api_info_by_type(pyaudio.paWASAPI)
        dev = p.get_device_info_by_index(wasapi['defaultOutputDevice'])
        sys.stderr.write("PLAY_OUT %s rate=%s ch=%s\n" % (dev['name'], dev['defaultSampleRate'], dev['maxOutputChannels']))
        sys.stderr.flush()
        stream = p.open(format=pyaudio.paInt16, channels=CHANNELS, rate=RATE, output=True,
                        output_device_index=dev['index'], frames_per_buffer=CHUNK)
        fd = sys.stdin.buffer.raw
        buf = bytearray()
        while True:
            data = os.read(0, 4096)
            if not data:
                break
            buf += data
            off = 0
            while len(buf) - off >= CHUNK:
                stream.write(bytes(buf[off:off + CHUNK]))
                off += CHUNK
            del buf[:off]
    except Exception as e:
        sys.stderr.write("PLAY_ERROR %s\n" % e)
        sys.stderr.flush()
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
        sys.stderr.write("PLAY_EXIT\n")
        sys.stderr.flush()


if __name__ == "__main__":
    main()