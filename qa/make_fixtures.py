"""Create silent 1080p60 HLS and a 52-second MP4 for the opt-in TV acceptance test.

Requires FFmpeg (FFMPEG environment variable or PATH). Only writes under --output.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument('--output', type=Path, default=Path(__file__).resolve().parent / 'fixtures')
args = parser.parse_args()
ffmpeg = os.environ.get('FFMPEG') or shutil.which('ffmpeg')
if not ffmpeg:
    raise SystemExit('FFmpeg is required: set FFMPEG or add ffmpeg to PATH')
media = args.output.resolve()
(media / 'stream').mkdir(parents=True, exist_ok=True)


def generate(*options):
    subprocess.run([ffmpeg, '-nostdin', '-hide_banner', '-v', 'error', '-y', *options], check=True)


generate('-f', 'lavfi', '-i', 'testsrc2=size=1920x1080:rate=60',
         '-f', 'lavfi', '-i', 'anullsrc=r=48000:cl=stereo',
         '-t', '52', '-vf', 'scale=854:480,format=yuv420p',
         '-c:v', 'libx264', '-threads', '2', '-preset', 'veryfast', '-b:v', '1800k',
         '-c:a', 'aac', '-b:a', '64k', '-movflags', '+faststart', str(media / 'vod.mp4'))
generate('-f', 'lavfi', '-i', 'testsrc2=size=1920x1080:rate=60',
         '-f', 'lavfi', '-i', 'anullsrc=r=48000:cl=stereo',
         '-t', '116', '-vf', 'format=yuv420p',
         '-c:v', 'libx264', '-threads', '4', '-preset', 'veryfast', '-profile:v', 'high',
         '-level:v', '4.2', '-b:v', '6500k', '-maxrate', '8500k', '-bufsize', '12000k',
         '-sc_threshold', '0', '-g', '120', '-c:a', 'aac', '-b:a', '64k',
         '-f', 'hls', '-hls_time', '2', '-hls_list_size', '0',
         '-hls_segment_filename', str(media / 'stream' / 'seg%03d.ts'),
         str(media / 'stream' / 'index.m3u8'))
assert len(list((media / 'stream').glob('seg*.ts'))) >= 58
print('Fixtures ready:', media)
