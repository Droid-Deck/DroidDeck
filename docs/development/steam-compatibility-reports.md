# Steam compatibility reports

The Compatibility tab and the Steam drawer read the same offline catalogue. On a second screen select Compatibility directly, or open it from the selected game's artwork. Browsing never submits a report, fetches a game's results or changes the Steam tool mapping.

## Evidence

The bundled [website snapshot](https://github.com/Droid-Deck/Website/blob/c5f1470fc43b2f48208349379d67d847ac17d8ac/data/compat.json) contributes 508 reports. Keep only records with an AppID and Steam as the sole storefront. An AppID can also be present for artwork on reports from other stores. Rows in `app/src/main/assets/steam-reports.tsv` are UTF-8 in source order with the AppID, title, device, month, grade and optional note. Collapse whitespace in notes. Keep every report for a repeated ID. Review new notes for personal information before shipping them.

The website does not consistently identify the runtime. Preserve those reports separately from the manually reviewed Machlator list in `SteamCompatibility.kt`. A successful Windows session says nothing about a Mac depot. The evidence for the initial list comes from these sources.

- [DroidDeck #4368](https://github.com/Droid-Deck/DroidDeck/pull/4368) tested Cyberpunk 2077 and DREDGE with the 0.4.12 patch queue. [#4359](https://github.com/Droid-Deck/DroidDeck/pull/4359) tested Cyberpunk cloud saves.
- [DroidDeck #4270](https://github.com/Droid-Deck/DroidDeck/pull/4270) records the earlier Control crash, retry and 8 GB Cyberpunk limitation.
- [Armada on SM8750](https://github.com/armada-os/armada/tree/fa5befab7475a432fc453d30cd635584f4d1666a/packages/machlator) confirmed startup, including a controller issue in Cult of the Lamb.
- [Machlator v0.4.12](https://github.com/K1rAQu/Machlator/tree/v0.4.12) describes upstream Android tests. Only include candidates with Steam Mac builds.

## Session activity

The launcher's existing active Steam game detection supplies local observations. Steam selection alone never adds an entry. Durations measure observed activity, so a focus gap can split a run and a crash before a window appears may be missed. The app makes no success judgment. The user supplies the outcome and optional runtime explicitly.

Keep at most 20 entries in process memory. A new session or process restart clears them. Turning off recording clears the list for this process. The Android share sheet receives only the text shown in the preview, after the user asks to share. It does not publish directly to the website.
