# Wurm 0.11.2: ready for phones with 16 KB memory pages

**Install `Wurm-Server.apk` over 0.11.1.** Stop the game and server first. Your worlds, mods and
settings stay.

**Coming from 0.10.53 or older?** Those are separate apps. Follow "Moving from 0.10.53, once" in
the [0.11.0 notes](https://github.com/Russianranger/wurm-android/releases/tag/v0.11.0), but
install this version instead of 0.11.0.

## What changed

Some phones with Android 15 or newer use 16 KB memory pages. The included Java is now built for
them as well, so every library in the normal app supports both page sizes. It is the same Java
17.0.20 from the same source code; only the layout of its libraries changed. If 0.11.1 works on
your phone, this version should feel exactly the same.

The first start after this update takes a little longer: the app unpacks the new Java files and
then deletes the old ones.

`Wurm-Server-Diagnostics.apk` still needs a phone with 4 KB pages.

## How it was checked

The new Java was started on a computer with the loader and system library of Android 9, by the
app's own starter, after updating an installed 0.11.1. The app's check of Java, SQLite and the
network passes. A larger test of memory cleanup, fonts, files, encryption and generated classes
gives the same results as the old Java. That covers 4 KB pages. With 16 KB pages all libraries
open, but nobody has started the app on such a phone yet.

## Please check on the device

1. After installing, your world, character, mods and settings are all still there.
2. The server starts, and the game connects to it.
3. Ten minutes of normal play feel the same as in 0.11.1.

If you have a phone with 16 KB pages, a support bundle from **Diagnostics** helps either way. It
shows the page size.
