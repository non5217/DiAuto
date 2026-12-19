# Neta V: navigation speech on the right side

The optional **Navigation on right speakers** switch in Settings and Quick Settings keeps
Android Auto music stereo and sends navigation speech to the right channel only.
With the Neta V sound balance centered, the car's DSP sends that channel to
the front-right and rear-right speakers. The Assistant keeps its usual routing
when Android Auto reports an active voice session.

To build the locally signed debug APK using the original package name and the
DiAuto label, run `gradlew :app:assembleGithubDebug -PmainPackage`. This build
requires uninstalling an installation signed with a different key. Back up
settings before replacing it. The default debug build retains its separate ID.

The Android Auto speech channel is 16 kHz mono PCM16. In regular playback,
DiAuto opens a stereo `AudioTrack` for that channel and expands each sample to
`(left=0, right=sample)`. In Static Audio Focus mode, its shared stereo mixer
does the same during mono-to-stereo conversion. The music channel is unchanged
in both modes. The switch is off by default and takes effect after the audio
tracks restart.

On-car routing evidence, captured on 2026-12-18, is in the NetaV project's
`recon/FINDINGS.md` section 32. Direct stereo probes confirmed that the right
channel reaches both right-side speakers while the front-left speaker is
silent. The car's fader controls all sources, so this feature does not change
it. On 2026-12-19,
the test build logged `rightOnly=true` for speech and `rightOnly=false` for
stereo media. After labeling speech with `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`,
the PCM check reported zero nonzero left samples and nonzero right samples.
The listener confirmed the front-left speaker was silent during navigation.
The earlier build used the media label and the first listening report was inconclusive.

## Neta V state of charge

DiAuto reads the existing `carstate.txt` heartbeat and advertises `FUEL_LEVEL`.
It sends an integer percentage every 10 seconds after a fuel sensor request,
provided the state is at most 90 seconds old. A diagnostic event is also queued
once per session after the driving status request if fuel was not requested.
On the Honor test on 2026-12-19, the phone did not request fuel and Google Maps
did not display the percentage. Receipt by the phone remains unconfirmed.
