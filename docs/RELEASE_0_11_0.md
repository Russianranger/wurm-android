# Wurm 0.11.0: one permanent app, safer worlds

> **Install 0.11.1 instead.** In 0.11.0 the game client can't start on phones with 4 KB memory
> pages, which is nearly every phone. The steps below stay the same.

This is the first version of the permanent Wurm app. Later versions install over it and keep
your worlds, mods and settings, so you only have to move once.

**Install `Wurm-Server.apk`.** `Wurm-Server-Diagnostics.apk` is only for investigating a crash.

## Moving from 0.10.53, once

0.10.53 and older are separate apps, so Android can't update them into this one.

1. In the old app, stop the game and choose **Save & stop server**.
2. Open **Setup & runtime → Backups & migration → Export complete backup** and keep that file.
   It contains your worlds and game files, so don't share it.
3. Install `Wurm-Server.apk`. A second Wurm icon appears. Its App info shows version 0.11.0.
4. In the new app, open **Backups & migration → Restore complete backup** and choose the file.
   This needs free space for another full copy.
5. Start the server, play for a moment, and check your character, mods and settings.

Keep the old app until your world runs in the new one. Uninstalling an app deletes its worlds.

For later updates, stop the game and server, then install the new APK over the old one.

## What changed

**A crash no longer costs the whole session.** After an interrupted session you can choose
**Check & keep current world**. Every database is checked first, on separate copies. If one is
damaged, the app names it and changes nothing. Before, the only way on was to go back to the
checkpoint from before that session.

**Several checkpoints instead of one.** The app keeps the last three. The newest one that
followed a normal shutdown is never replaced by later interrupted sessions.

**Exported worlds can be imported again.** The current world is saved as a checkpoint first.

**World data survives more.** Opening the world settings never deletes a damaged login
database. If a power cut damages the note that says which world is current, the app repairs it.

**Force stop works.** On Android 13 it only asked the server to stop, like the normal button.
Now it ends a server or game that no longer responds.

**No constant storage writes while playing.** Every frame used to end up on the phone's
storage: about 220 MB per second at 720p and 60 FPS in a test on Linux. Now almost nothing is
written, and publishing a frame takes about a third less time.

**Smoother memory cleanup.** The client now uses Java's G1 collector, which cleans up while the
game runs. In a simulation on a computer the longest pause fell from about 400 ms to 30 ms.
If the game crashes or runs short of memory, turn off **Diagnostics → Smooth memory cleanup**.
That returns to exactly the settings of 0.10.53.

**A faster normal app.** Memory-error detection (AddressSanitizer) moved to the separate
diagnostics APK. That one has the same ID and key, so it installs over the normal app to
investigate a crash, and the normal app installs over it again. Your data stays.

**Mods can be updated and removed.** An update keeps your settings and the mod's saved files.
A damaged mod that is switched off no longer stops the game from starting.

**Newer phones, first half.** Some phones with Android 15 or newer use 16 KB memory pages. All
libraries built by this project now support them. The included Java runtime does not yet, so
don't expect the app to work on those phones. Phones with Android 13 or 14 are not affected.

## Please check on the device

This version was tested on a computer, not on a phone yet.

1. The move described above, including your character, mods and controller settings.
2. Ten minutes of normal play with **Smooth memory cleanup** on. Watch for stutters and memory.
3. With the server running and nothing important going on: **Advanced session controls → Force
   stop server**, then **Check & keep current world**, then start again. The world should be as
   it was at its last save.
4. **Server exports & recovery → Restore a checkpoint**, then start the server.
5. On **Mods**: update one mod with its own ZIP, remove another, then start.
6. Export a support bundle from **Diagnostics** after a normal stop.
