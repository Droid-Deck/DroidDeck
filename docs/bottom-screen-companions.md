# Bottom-screen companions

On a dual-screen handheld (AYN Thor, Retroid Pocket Duo), a companion package puts a game's map, inventory, stats or shortcuts on the bottom screen while you play on the top one. Packages run inside DroidDeck: there is no separate app to install and no Steam launch option to edit.

![Isaac Duo on the Thor's bottom screen](images/companion-isaac-duo.png)

Some games need no mod at all. **Source Console** uses Portal 2's own console port: it shows the current map and the live console, and saves or loads with a tap.

![Source Console on the Thor while Portal 2 saves](images/companion-source-console.png)

The catalog also has **Stardew Dual Screen** (the day, hotbar, backpack, crops, friends and bundles; DroidDeck installs SMAPI and the mod), **Thor Pip-Boy** for Fallout 4 and **Skyrim Dual Screen** (hotkeys, items, spells, skills and quests). The last two need the game's script extender (F4SE or SKSE) and its Address Library in the game folder, which may not be redistributed. Their page on the Companions tab lists them under **Needs**, and **Get** installs each one from [Nexus Mods](nexus-mods.md) once you have signed in to Nexus Mods. **Install file** installs an archive you downloaded from the mod's page yourself, with no sign-in.

## Install one

1. Start the game.
2. On the bottom screen, open the panel picker and choose **Companion**.
3. Tap **Packages** in the bar. The first tab lists the packages for your game; tap one to install it. It is downloaded, checked and turned on.
4. If the panel says to restart the game, restart it. It asks whenever a package changes how the game starts (launch options, a secret for its link) or puts files in the game folder, since the running game only sees those on its next start.

![Packages for the running game, with Source Console turned on for Portal 2](images/companion-packages.png)

Next time you start that game, the bottom screen opens the companion by itself, unless you picked another panel for the game.

You can also choose a package before you play: in the game's settings menu, **Bottom-screen companion** lists the packages installed for it.

## The Companions tab

On a dual-screen device, **More > Companions** holds every package in one place, without a game running. Filter by **Installed**, **Your games** or **Updates**, or search by package, author or game. Open a package to install, update or remove it and turn it on or off for each of its games. Installing turns it on for its installed games that have no package on yet. Import, at the end of the list, has **Browse** to pick a `.ddcompanion` file from any folder, and lists the files in the import folder. **Edit tabs** in More can move the tab to the bar.

![The Companions tab and a package's page](images/companions-tab.png)

## Turn one off or remove it

Tap **Off** in **Packages**, **Turn off** on the package's page in the Companions tab, or choose **Off** in the game's settings. DroidDeck deletes the files the package put in the game folder, restores any game file it replaced, and stops changing the game's launch. **Remove** on the **All companions** tab deletes the package itself. Resetting the game's settings also turns its package off.

![The All companions tab, with Remove for each installed package and the import folder](images/companion-all.png)

## Verified and imported packages

Packages from the catalog are reviewed in [Droid-Deck/DroidDeck-Companions](https://github.com/Droid-Deck/DroidDeck-Companions) and show as **Verified**. You can also import a `.ddcompanion` file someone shared: tap **Browse** at the end of the Companions tab and pick it from any folder, or put it in `Download/DroidDeck/Companions` and tap **Import** there or on the **All companions** tab. Those show as **Imported**. Only import packages from people you trust: a package can put files in the game's folder and change how the game starts.

## Make one

See [DroidDeck-Companion-Template](https://github.com/Droid-Deck/DroidDeck-Companion-Template) and the [format](development/bottom-screen-companion-api.md#companion-packages). The packages in [DroidDeck-Companions](https://github.com/Droid-Deck/DroidDeck-Companions/tree/main/packages) are worked examples: a TCP mod DroidDeck listens for (Isaac Duo), the game's own console (Source Console), a WebSocket mod installed with its mod loader (Stardew Dual Screen), and script-extender plugins with a subscription protocol (Thor Pip-Boy, Skyrim Dual Screen). The last three have a mock of their mod in `preview/` for working on the page without the game.
