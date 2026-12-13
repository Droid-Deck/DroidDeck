# Discord Rich Presence

**Launcher > Look > Show my game on Discord** (off by default) sets the user's Discord
status while a session runs:

| Session | Discord shows |
| --- | --- |
| Steam, game in front | Playing *game*, Steam header art, DroidDeck icon, elapsed time |
| Steam menus | Playing DroidDeck, "In Steam" |
| Desktop | Playing DroidDeck, "On the desktop" |
| Run (emulators, Epic, Battle.net, Flatpaks) | Playing *program name* |

The status clears when the session ends. The launcher alone never sets one.

## How it reaches Discord

DroidDeck binds the Discord app's `com.discord.socialsdk.rpc.IDiscordRpcService`, the
service Discord's Social SDK uses on Android for Rich Presence without account linking
(SDK 1.10+), and sends Discord RPC `SET_ACTIVITY` frames over it
(`app/src/main/java/com/droiddeck/launcher/discord/DiscordRpc.kt`). There is no SDK
binary, native code, sign-in or token: the Discord app installed and signed in on the
same device is the only requirement. Without it the toggle does nothing and the log
says `the Discord app is not installed`.

Game art is Steam's public `header.jpg`. The small icon is
`artwork/discord/droiddeck-icon.png` on `main`, loaded by URL, so it must stay at that
path.

## Discord application

`DiscordPresence.APPLICATION_ID` is the Discord application the status is published
as. Its name is what Discord shows outside a game ("Playing DroidDeck"), so name it
DroidDeck. While the id is `0` the setting is hidden. To set it up:

1. Create an application at <https://discord.com/developers/applications> named DroidDeck,
   with the DroidDeck icon.
2. Put its Application ID in `DiscordPresence.APPLICATION_ID`.
3. If Discord closes the connection with code 4000 (invalid client id, logged under the
   `DiscordPresence` tag), enable the Discord Social SDK for the application in the
   portal.

The activity carries `name: "DroidDeck"`. Without it the Discord app fills in "Game",
and that is what the profile card shows as its title.

## Testing

Presence only shows when the Discord account has **Settings > Content & Social >
Activity Sharing > Share my activity** on. With it off, Discord accepts every
`SET_ACTIVITY` and shows nothing, not even on the user's own profile.

Turn the setting on, start a Steam session and open a game. Discord on another device
(or the same account on desktop) shows the status. `adb logcat -s DiscordPresence`
shows refusals and close codes.
