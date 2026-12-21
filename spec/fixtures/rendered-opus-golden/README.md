# The Signal

Ana and Ben share a one-second synthetic tone. The speaker changes at
500 ms. The source hash covers the ASCII bytes of `auloud-opus-golden-source-v1`
without a newline. The original is omitted.

Regenerate the audio from this directory with FFmpeg.

```sh
ffmpeg -f lavfi -i sine=frequency=440:sample_rate=24000:duration=1 -c:a libopus -ac 1 -b:a 32k -vbr off -frame_duration 20 -bitexact -f ogg audio/ch001.ogg
```

The two invalid bundles use the same audio. `bad-opus-version` declares
version 1.2 and leaves out the optional source object. `bad-opus-omission`
sets `omitted` to `false` without a file.
