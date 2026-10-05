# Personal player ignore

Players can hide chat from one account without preventing that account from
speaking:

- `/lunachat ignore <player>` hides the player's messages only for the command
  sender.
- `/lunachat unignore <player>` restores those messages.
- `/lunachat ignore list` displays the sender's current ignore list.
- `/lunachat admin ignore <player1> <player2>` adds a protected admin-enforced
  ignore: player1 will not see player2's chat, while player2 can still speak.
- `/lunachat admin unignore <player1> <player2>` removes that admin-enforced
  ignore. Player1's ordinary `/unignore` cannot remove an admin-enforced entry.

The relationship is directed and UUID-based. It applies to LunaChat channel and
global chat, plain Bukkit normal chat when LunaChat handles it, and LunaChat
private messages. Other recipients continue to see the message, and the ignored
player can chat and receive messages normally. Hidden players are not suggested
or resolved unless already visible to the command sender.

In network-edge mode, Velocity is the durable authority. Paper reads and updates
personal ignore settings over authenticated wire 14 frames; Velocity accepts
those changes only when the owner is connected through the requesting backend.
The admin command requires `lunachat-admin.ignore`, can target a player on
another backend or offline, and stores the enforced relationship separately so
the player cannot remove it with `/unignore`. Velocity persists both ignore
lists in `player-preferences.properties` and retries updates to an online owner's
current backend until Paper acknowledges applying the state. Paper keeps a
synchronized local cache for delivery. Standalone
mode stores both lists in `player-ignores.yml` beside the Paper plugin data.
Network mode requires all Paper and Velocity artifacts to be upgraded together;
older wire peers are rejected.
