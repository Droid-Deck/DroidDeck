# DroidDeck Machlator pilot

This opt-in compat tool opens Machlator on DroidDeck's existing Android mirror from the
original Cyberpunk 2077 Steam AppID (1091500). It does not replace the executable,
change Steam's per-game configuration, or copy game files. No runtime or game files
are bundled. No tool is registered unless the player opts in.

## Try it

1. Install [Machlator](https://github.com/K1rAQu/Machlator/releases) separately on a
   supported device. Pair Wireless debugging in DroidDeck so the Android app bridge can
   create a virtual display. Restart the Steam session after pairing.
2. Prepare **Cyberpunk 2077 for Apple Silicon (Mac 2.5)** with the existing Recomps Steam
   export, or reuse your already exported copy. Keep the Windows Steam installation
   in place. Use a folder Machlator can open, such as one on shared storage or SD.
3. Copy the pilot script from this branch into DroidDeck's Linux guest. With Steam closed, run:

       python3 tools/machlator/dd-machlator --register \
         --game-folder '/path/to/the/folder/containing/Cyberpunk2077.app'

   If Steam uses another root, pass it as `--steam-root`. The preflight checks the
   bundle and ARM64 slice, not the complete game version or every asset.
4. Start Steam, open **Cyberpunk 2077 → Properties → Compatibility**, and select
   **DroidDeck Machlator (Experimental)**. Press Play. The tool opens Machlator inside
   the Steam session. **Add the existing folder in Machlator once, then select
   Cyberpunk and press Start in Machlator.** It does not download or import the
   game again on its own.

For unsupported AppIDs, missing files, or an unpaired bridge, preflight falls back to an
installed ARM64 Proton wrapper and passes the original arguments unchanged. Once the
Android mirror starts, a failure does not try to run both builds. To roll back, select
your old compatibility tool in Steam; nothing in the Steam game folder needs to be
restored. Keep saves separate; no Cloud migration or session snapshots are offered.

## Before enabling this in DroidDeck

Verify Steam's selected AppID, the Android mirror, controls, audio, in-game exit and
Steam Stop on a real device. Test the same Mac files and save without re-downloading.

The [current Machlator manifest](https://github.com/K1rAQu/Machlator/blob/v0.3.51/android-app/src/main/AndroidManifest.xml)
only exports the library launcher, not the game activities. One-tap play needs a
supported handoff: register a user-approved game folder, get back a stable game ID,
and launch that ID on the DroidDeck display through the Android bridge. Don't read or
modify Machlator's private library, bypass its launcher or automate UI taps.
