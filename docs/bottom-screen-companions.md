# Bottom-screen companions

On a dual-screen handheld (AYN Thor, Retroid Pocket Duo), a companion package puts a game's map, inventory, stats or shortcuts on the bottom screen while you play on the top one. Packages run inside DroidDeck: there is no separate app to install and no Steam launch option to edit.

![Isaac Duo on the Thor's bottom screen](images/companion-isaac-duo.png)

Some games need no mod at all. **Source Console** uses Portal 2's own console port: it shows the current map and the live console, and saves or loads with a tap.

![Source Console on the Thor while Portal 2 saves](images/companion-source-console.png)

## Install one

1. Start the game.
2. On the bottom screen, open the panel picker and choose **Companion**.
3. Tap **Packages** in the bar. Under **Catalog**, tap **Install** next to a package for your game. It is downloaded, checked and turned on.
4. If the panel says to restart the game, restart it. It asks whenever a package changes how the game starts (launch options, a secret for its link) or puts files in the game folder, since the running game only sees those on its next start.

![The catalog offering Source Console while Portal 2 runs](images/companion-catalog.png)

Next time you start that game, the bottom screen opens the companion by itself, unless you picked another panel for the game.

You can also choose a package before you play: in the game's settings menu, **Bottom-screen companion** lists the packages installed for it.

## Turn one off or remove it

Turn its switch off in **Packages**, or choose **Off** in the game's settings. DroidDeck deletes the files the package put in the game folder, restores any game file it replaced, and stops changing the game's launch. **Remove** under **Installed** deletes the package itself. Resetting the game's settings also turns its package off.

## Verified and imported packages

Packages from the catalog are reviewed in [Droid-Deck/DroidDeck-Companions](https://github.com/Droid-Deck/DroidDeck-Companions) and show as **Verified**. You can also import a `.ddcompanion` file someone shared: put it in `Download/DroidDeck/Companions` and tap **Import** in **Packages**. Those show as **Imported**. Only import packages from people you trust: a package can put files in the game's folder and change how the game starts.

## Make one

See [DroidDeck-Companion-Template](https://github.com/Droid-Deck/DroidDeck-Companion-Template) and the [format](development/bottom-screen-companion-api.md#companion-packages).
