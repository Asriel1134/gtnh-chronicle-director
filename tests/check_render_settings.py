#!/usr/bin/env python3
"""Reproduce the pinned ReplayMod settings/FFmpeg argv contract on a real codec.
Requires external official ReplayMod JAR and Java 17+; no game or private replay.
The fixture is synthetic pixels, NOT a real Minecraft render.
"""
import argparse
import hashlib
import json
import pathlib
import subprocess
import tempfile

PIN = '00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09'
root = pathlib.Path(__file__).resolve().parents[1]

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--replaymod-jar', required=True, type=pathlib.Path)
    p.add_argument('--java-home', required=True, type=pathlib.Path)
    p.add_argument('--ffmpeg', required=True, type=pathlib.Path)
    p.add_argument('--ffprobe', required=True, type=pathlib.Path)
    p.add_argument('--extra-classpath', action='append', default=[], type=pathlib.Path)
    a = p.parse_args()
    if hashlib.sha256(a.replaymod_jar.read_bytes()).hexdigest() != PIN:
        p.error('official V2.0 release SHA256 mismatch')
    import os
    binary = '.exe' if os.name == 'nt' else ''
    java = a.java_home / 'bin' / ('java' + binary)
    javac = a.java_home / 'bin' / ('javac' + binary)
    cp = os.pathsep.join(str(x.resolve()) for x in [a.replaymod_jar, *a.extra_classpath])
    with tempfile.TemporaryDirectory(prefix='chronicle codec fixture 试验 ') as d:
        folder = pathlib.Path(d)
        classes = folder / 'classes'
        classes.mkdir()
        src = root / 'src/main/java/cn/gtnh/chronicle/director/ReplayAdapter.java'
        test = root / 'tests/RenderSettingsContract.java'
        subprocess.run([str(javac), '-proc:none', '--release', '8', '-cp', cp,
                        '-d', str(classes), str(src), *[str(src.with_name(n+".java")) for n in ("AudioBridge","AudioDecode","OfflineSoundMix","GameSoundCapture")], str(src.with_name("StartupGate.java")), str(src.with_name("WarmupGate.java")),
                        str(src.with_name("SessionFlag.java")), str(src.with_name("TerrainProbe.java")), str(test)], check=True)
        subprocess.run([str(java), '-cp', os.pathsep.join([cp, str(classes)]),
                        'cn.gtnh.chronicle.director.RenderSettingsContract', str(folder), str(a.ffmpeg.resolve())], check=True)
        data = json.loads(subprocess.check_output([str(a.ffprobe.resolve()), '-v','error','-select_streams','v:0',
            '-show_entries','stream=codec_name,pix_fmt,width,height,r_frame_rate,duration,nb_frames','-of','json',str(folder/'fixture.mp4')]))
        s = data['streams'][0]
        assert s['codec_name'] == 'h264' and s['pix_fmt'] == 'yuv420p'
        assert (s['width'],s['height']) == (320,180) and s['r_frame_rate'] == '24/1'
        assert int(s['nb_frames']) == 24 and abs(float(s['duration']) - 1.0) < 0.01
        print(json.dumps(s, indent=2))

if __name__ == '__main__':
    main()
