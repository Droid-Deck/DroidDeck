# GamePort by moi952

GamePort (https://github.com/gameport-project/gameport-app, GPLv3) installs the Android builds of Steam games on
headsets. DroidDeck's GamePort tab follows its idea and reads its public catalog
(https://github.com/gameport-project/gameport-catalog). `GamePortPatch` adapts the file layout and the zip rewriting of
GamePort's `SteamShimPatch`, `ZipRewriter` and `SigningKeyStore`.

`app/src/main/assets/gameport/libsteamclient.so` is GamePort's Steamworks stand-in, copied unchanged from its
`core/patch` assets (commit d14800469631). It is built from
https://github.com/gameport-project/gameport-steamworks-shim (LGPLv3), a fork of the Goldberg Steam Emulator
(https://gitlab.com/Mr_Goldberg/goldberg_emulator, LGPLv3); the source is in that repository. It is added only to games
the player owns, and reads only the public account data `GamePortPatch` writes beside it.
