# Nexus Mods

**More > Nexus Mods** browses [Nexus Mods](https://www.nexusmods.com) for the games you have installed, from Steam or a store, and installs mods into their folders. Every file a mod writes is recorded and a game file it replaces is kept aside, so **Remove** puts the game back as it was.

![The Nexus Mods tab with Bomb Rush Cyberfunk's most endorsed mods](images/nexus-tab.png)

## Browse

The chips at the top are your games that Nexus Mods has, the most recently played first. Pick one, then sort by **Popular**, **Most downloaded**, **Recently updated** or **New**, or search. A search also takes a Nexus link or a mod number. Mods that Nexus Mods marks as adult content are hidden until you turn on **Show adult mods**, under the account at the end of the tab; a mod installed from the site keeps its picture and description hidden too. **Installed** lists what you have installed in that game.

Open a mod to see its picture, description and files. Main, update, optional and miscellaneous files are listed; older versions are behind **Older files**.

![A mod's page](images/nexus-mod.png)

## Your account

Browsing needs no account. Downloading needs your Nexus Mods personal API key:

1. Press **Get your key**. Nexus Mods opens on its API keys page; sign in there.
2. Copy your **Personal API Key**.
3. Come back and press **Paste key**. DroidDeck checks it with Nexus Mods and keeps it encrypted on the device.

**Sign out** forgets the key. A link from the site waits until the game it is for has been found and any running install has finished, and the request survives DroidDeck being closed while you are on the site.

With a Premium account, **Install** downloads the file straight away. Nexus Mods does not give free accounts download links through its API, so with a free account **Install** opens the file on Nexus Mods: press **Slow download** there, and the site hands the file back to DroidDeck (choose DroidDeck if Android asks which app opens it), which installs it into the game you picked. The site's **Mod manager download** buttons work the same way from any page.

## Where files go

DroidDeck follows the conventions mod managers use:

- Bethesda games (Skyrim, Fallout 3, 4 and New Vegas, Oblivion, Morrowind, Starfield): plugins and loose files go in `Data` (`Data Files` for Morrowind), and a script extender's loader goes next to the game's exe. New plugins are turned on in the game's `Plugins.txt`, and turned off again on removal. Morrowind lists its plugins in `Morrowind.ini`, which DroidDeck leaves alone.
- Stardew Valley: SMAPI mods go in `Mods`, each in its own folder.
- Every other game: the archive's contents go in the game folder, without a folder that only wraps them.

A folder that already exists keeps its spelling, so `data/scripts` in an archive lands in the game's `Data/Scripts`. Installing a newer version of the same file replaces the old one.

Before downloading, DroidDeck checks there is room for the archive, its unpacked files and the copy in the game, and **Cancel** stops a download or unpacking. Plugins are turned on in the game's `Plugins.txt`, which exists once the game has started; until then a mod with plugins asks you to start the game once. The GOG release of Skyrim Special Edition keeps its own `Plugins.txt`, which DroidDeck finds.

## Mods that touch the same files

Several mods can write the same file. The newest install wins, as in a mod manager, and every mod keeps what was there before it, so mods can be removed in any order: removing an older mod leaves the newer one's file in place, and removing the newer one brings back the older one's. A plugin goes back to how it was before the mod: off, on or not listed. A file that a companion package put in the game cannot be replaced by a mod; turn the package off first. A mod's row under **Installed** names any master files its plugins need that the game lacks, and an install cut short (DroidDeck stopped mid-copy) shows as not finished and can be removed like any other. A game moved to another library with its files keeps its mods; if its mods are recorded in a different copy of the game that is still there, remove them before installing more.

Mods whose archive is an installer with choices (a FOMOD) are not installed, because the choices are yours to make; many of these mods also offer a file without options.

## Companion packages

A [bottom-screen companion](bottom-screen-companions.md) package can name mods it needs from Nexus Mods, such as SKSE and the Address Library for Skyrim Dual Screen. Its page on the Companions tab lists each one under **Needs**, with **Get** to install its newest main, optional or miscellaneous file (update files only patch a main file, so they are not picked). Those installs show under **Installed** here too.

![Skyrim Dual Screen's needs](images/companion-needs.png)

## For developers

DroidDeck reads Nexus Mods' public GraphQL API (`api.nexusmods.com/v2/graphql`) without an account for games, mods and files, and its v1 REST API with the user's key for the account and download links. Requests name the app in the `Application-Name` and `Application-Version` headers. Code: [`nexus/`](../app/src/main/java/com/droiddeck/launcher/nexus), [`ui/NexusPage.kt`](../app/src/main/java/com/droiddeck/launcher/ui/NexusPage.kt), [`ui/NexusNeeds.kt`](../app/src/main/java/com/droiddeck/launcher/ui/NexusNeeds.kt).

Signing in through Nexus Mods' single sign-on, instead of pasting a key, needs an application id that Nexus Mods issues to a registered app.
