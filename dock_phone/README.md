# Music Dock (phone version)

Android app that sends the song playing on your phone (YouTube Music, Spotify, anything with media controls)
to the ESP32 dock over Bluetooth. Only the phone and the dock are needed. Internet is used only for lyrics.

Build: put this folder in a GitHub repo, push, open Actions > latest run > Artifacts > music-dock-phone-run-N > unzip > install app-debug.apk.

First run on the phone:
1. Open Music Dock. Tap "1. Allow Bluetooth" > Allow.
2. Tap "2. Allow notification access" > switch Music Dock on. If it is greyed out: tap "App info", the 3-dots menu, "Allow restricted settings", then try again.
3. Dock shows "Waiting for the bridge...". Keep the Music Dock app open the first time. The phone pops up a pairing box: type the 6 digits shown on the dock.
4. Play a song. Title, cover and lyrics appear on the dock; dock buttons and the knob control the phone.

If it will not pair: phone Bluetooth settings > forget MusicDock, restart the dock, try again.
If it stops after a while: Settings > Apps > Music Dock > Battery > Unrestricted.
