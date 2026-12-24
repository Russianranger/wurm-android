# Wurm 0.11.1: the game starts again

**Install `Wurm-Server.apk`, over 0.11.0 if you have it.** Stop the game and server first. Your
worlds, mods and settings stay.

In 0.11.0 the game client stopped at the start with "Blocked". One of its graphics libraries could
not be opened on phones with 4 KB memory pages, which is nearly every phone. The server was not
affected, and no data was lost. This version repairs that library. Nothing else in the app changes.

**Coming from 0.10.53 or older?** Those are separate apps. Follow "Moving from 0.10.53, once" in
the [0.11.0 notes](https://github.com/Russianranger/wurm-android/releases/tag/v0.11.0), but
install this version instead of 0.11.0.

## Why it happened

0.11.0 prepared the libraries for new phones with 16 KB memory pages. One setting for that made a
library unusable with 4 KB pages, and the automatic checks only looked at 16 KB. Every build now
opens all native libraries with a real loader, in both page sizes, before anything is published.

## Please check on the device

1. The game starts and connects to your server.
2. Then the list in the 0.11.0 notes, above all ten minutes of normal play.
