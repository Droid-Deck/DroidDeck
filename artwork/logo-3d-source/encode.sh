#!/bin/bash
# encode.sh PNGDIR OUTDIR: last picture held to 6.3 s, short fade from black, the original soundtrack
set -e; O=$2; mkdir -p "$O"; P=$(realpath "$1") O=$(realpath "$O"); cd "$(dirname "$0")"
IN60="-framerate 60 -i $P/f%05d.png"; HOLD="tpad=stop_mode=clone:stop_duration=1,fade=t=in:st=0:d=0.2"
C="scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int,format=yuv420p"
T="-colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv"
ffmpeg -v error -y $IN60 -i ../boot-animation-source/droiddeck-boot-sound.wav -map 0:v -map 1:a -vf "$HOLD,$C" -t 6.317 -c:v libvpx -b:v 9M -maxrate 14M -bufsize 14M -crf 6 -qmin 2 -deadline good -cpu-used 2 -threads 4 -auto-alt-ref 1 -lag-in-frames 16 -g 120 -c:a libopus -b:a 160k $T $O/droiddeck-startup-60.webm &
ffmpeg -v error -y $IN60 -i ../boot-animation-source/droiddeck-boot-sound.wav -map 0:v -map 1:a -vf "$HOLD,fps=30:round=down,$C" -t 6.317 -c:v libvpx -b:v 6M -maxrate 10M -bufsize 10M -crf 6 -qmin 2 -deadline good -cpu-used 2 -threads 4 -auto-alt-ref 1 -lag-in-frames 16 -g 60 -c:a libopus -b:a 160k $T $O/droiddeck-startup.webm &
ffmpeg -v error -y $IN60 -i ../boot-animation-source/droiddeck-boot-sound.wav -map 0:v -map 1:a -vf "$HOLD,$C" -t 6.317 -c:v libx264 -preset slow -crf 14 -profile:v high -g 120 -c:a aac -b:a 192k -movflags +faststart $T $O/DroidDeck-steam-movie-3D.mp4 &
wait; ls -la $O
