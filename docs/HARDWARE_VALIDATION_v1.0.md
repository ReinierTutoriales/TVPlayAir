# TVPlayAir v1.0 — Hardware Validation Checklist

CI validates native SPSC ring integrity, audio PCM pipeline behavior, JVM unit tests and the Android native build, but **cannot** prove physical Android TV hardware behavior. Record every run below before claiming device support.

## Test Environment
- **TV / Box Model & SoC:** `PENDING`
- **Android / API Level:** `PENDING`
- **Apple Source Device & iOS Version:** `PENDING`
- **Network (Wi-Fi band / Ethernet):** `PENDING`
- **APK Git SHA:** `PENDING`

## Mandatory Hardware Gates

Screen mirroring is enabled (`SCREEN_MIRRORING_ENABLED = true`), so gates 2 and 3 and the mirroring part of gates 7 and 9 apply.

| Check | Expected Behavior | Status | Measured Notes |
|---|---|---|---|
| **1. Direct Web Video (4K HDR)** | `POST /play` launches Media3 ExoPlayer on native `SurfaceView`; TV switches to HDR10/HLG/Dolby Vision without OpenGL conversion | `PENDING` | |
| **2. Single-VPU Handoff** | `MirrorDecoder` (`stop()` + `release()`) completes before `ExoPlayer.prepare()`; no decoder exhaustion crash | `PENDING` | |
| **3. Return to Mirror (SPS/PPS + IDR)** | Stopping ExoPlayer recreates `MirrorDecoder`, starts again from the last key frame with its SPS/PPS/VPS, zero green screen | `PENDING` | |
| **4. Oboe Audio & Recovery** | Logs granted `AudioApi` / `SharingMode` (`Exclusive` or `Shared` fallback), `framesPerBurst * 2`, zero audible clicks, recovers HDMI/BT route disconnect via `onErrorAfterClose()` | `PENDING` | |
| **5. Audio Offset & AudioFocus** | Live `-200..+200 ms` adjustment from Compose TV menu; clean focus yield to ExoPlayer and restore on return | `PENDING` | |
| **6. DACP Remote Control** | TV remote Play/Pause/Next/Prev/Seek control iOS playback; `GET /playback-info` reflects live ExoPlayer telemetry | `PENDING` | |
| **7. D-pad controls** | The TV remote opens and dismisses TVPlayAir controls during mirroring and moves focus reliably in settings | `PENDING` | |
| **8. `:session` Crash Recovery** | `adb shell am crash com.tvplayair.receiver:session` triggers `DeathRecipient`, stops engines before `munmap()`, reconnects with exponential backoff (`250–2000 ms`) | `PENDING` | |
| **9. 30-Minute Soak Test** | Continuous playback/mirroring for 30 min with bounded memory, no thermal/VPU hang, zero uncaught crashes | `PENDING` | |
| **10. Receiver in every list** | iOS lists TVPlayAir for video (Safari, YouTube), for music and in Screen Mirroring | `PENDING` | |
| **11. Sender volume** | iPhone volume buttons change RAOP music level smoothly; the lowest step is silent | `PENDING` | |
| **12. Long idle sender** | Locking the iPhone for over 30 s during music or direct video keeps playback and controls alive | `PENDING` | |
| **13. Resume position** | Sending a video already in progress starts at the iPhone position | `PENDING` | |
| **14. Leave and return during music** | Pressing Home and reopening TVPlayAir quickly keeps music playing without a crash | `PENDING` | |
| **15. Music ends in background** | Press Home during music, stop it on the iPhone, reopen TVPlayAir and send a video: it plays | `PENDING` | |
| **16. Remote-only navigation** | Settings open from standby and music, every row is reachable, Back closes, focus is always visible | `PENDING` | |
| **17. Display mode change** | HDR or refresh-rate switch, or connecting a remote, does not restart playback | `PENDING` | |
| **18. Held seek** | Holding left or right on the timeline moves smoothly and seeks once on release | `PENDING` | |
| **19. YouTube to Spotify and back** | Starting music ends the video within about 2 s; starting a video ends the music; neither returns by itself | `PENDING` | |
| **20. Video app to video app** | The new app's video replaces the old one and the old app cannot take the TV back | `PENDING` | |
| **21. Locked iPhone** | Pause music, lock for 5 minutes, unlock and resume: it plays on the TV | `PENDING` | |
| **22. End of video** | When a video ends, TVPlayAir shows the standby screen, not the earlier song | `PENDING` | |
| **23. Covers across apps** | Switching between two music apps and a web page shows each item's own cover and title, sharp on the TV, never the previous one | `PENDING` | |
| **24. Music progress** | The line follows the phone after play, pause, seek and track change | `PENDING` | |
| **25. Minimized receiver** | Press Home and wait 10 minutes: the iPhone still lists the TV, and music plays without opening TVPlayAir | `PENDING` | v0.1.0 failed here on the owner's TV: the receiver disappeared from AirPlay |
| **26. Previous and next** | The music screen always shows both buttons, and they change the track on the iPhone | `PENDING` | v0.1.0 failed here on the owner's TV: the buttons were missing |
| **27. TV restart** | After a restart, the iPhone lists the TV without opening TVPlayAir | `PENDING` | |
| **28. Rejected video format** | A stream whose first formats the TV cannot decode continues in H.264; the log shows `action=PREPARE_WITH_H264` | `PENDING` | |
| **29. Audio on weak Wi-Fi** | Music with the phone far from the router: isolated losses cannot be heard; the log shows `concealed=` rising | `PENDING` | |
| **30. Visible receiver** | After opening the app, the log shows `Confirmed _airplay._tcp.` and `Confirmed _raop._tcp.`, and the iPhone lists the TV once | `PENDING` | |
| **31. Short Internet outage** | Disconnect the router from the Internet for 40 s during a video: it stops, then continues from the same point by itself | `PENDING` | |
| **32. Sharp screen** | Mirror a detailed photo and turn the phone 10 times: the picture never freezes, breaks up or disconnects | `PENDING` | |
| **33. Mirroring and AirPlay in turn** | Mirror, open a full-screen video, close it, play music and mirror again, 10 times: each one replaces the other, with its own sound and without reconnecting by hand | `PENDING` | |
| **34. Mirroring on weak Wi-Fi** | Walk away from the router until the picture stops, then return: it recovers by itself without broken blocks | `PENDING` | |
| **35. Screen off** | With permission to open over other apps, turn the TV off with the remote and send music, then a video: the screen turns on. Turn it off during music: the next song does not turn it on | `PENDING` | |
| **36. Long rest** | Leave the TV idle for a day with the app closed: the iPhone still finds it and it plays at once | `PENDING` | |
| **37. Opened from the app page** | Settings → Receiver notifications → Open on the TV page of the app, then Back: new music, videos and mirroring still appear | `PENDING` | |
| **38. Leave mirroring** | Back during mirroring shows the home screen at once, and the iPhone shows that mirroring ended | `PENDING` | |
| **39. Music behind other apps** | Press Home during music: the TV shows its title, and play, pause and next on the remote control change it on the iPhone | `PENDING` | |
| **40. Timeline steps** | One press on the timeline moves 10 seconds, and a held key crosses a film | `PENDING` | |
| **41. Video after video** | Open five videos in a row from the same app without waiting for each one to load: the TV always plays the last one | `PENDING` | |
| **42. Fast song changes** | Skip ten songs quickly and seek in some of them: title, cover, time and length always belong to the song that sounds | `PENDING` | |
| **43. Wi-Fi cut during a video** | Turn the Wi-Fi of the iPhone off for 10 seconds during a video from an app that sends its playlists through the phone, and seek in a live video. Save `adb logcat -s AirPlayDirectHttpServer`: it shows whether the responses have an id | `PENDING` | |
| **44. Mirrored film** | Mirror a film with sound for 5 minutes: no jumps, lips match the voice. Then photograph Settings → Status → Last mirroring | `PENDING` | |
| **45. Video after video while mirroring** | Swipe through ten videos of an app and turn the phone during three of them: no black screen between them, and the sound returns with the picture | `PENDING` | |
| **46. Pause without notice** | Pause the music in three different apps, wait 10 seconds and continue: the TV shows the pause within 2 seconds, and the time stops and continues with the sound | `PENDING` | |
| **47. Language of a web video** | Choose another audio language in an app that sends its playlists through the phone: the TV plays that language | `PENDING` | |
| **48. Receiver visible for days** | Leave the TV on for a day without restarting the app: the iPhone still finds it. If it does not, save `adb logcat -s MdnsAdvertiser` | `PENDING` | |
| **49. Web video on Android 7** | Only on a TV with Android 7: open a web video from three sites | `PENDING` | |
