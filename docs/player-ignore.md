# Personal player ignore

Players can hide chat from one account without preventing that account from
speaking:

- `/lunachat ignore <player>` hides the player's messages only for the command
  sender.
- `/lunachat unignore <player>` restores those messages.
- `/lunachat ignore list` displays the sender's current ignore list.

The relationship is directed and UUID-based. It applies to LunaChat channel and
global chat, plain Bukkit normal chat when LunaChat handles it, and LunaChat
private messages. Other recipients continue to see the message, and the ignored
player can chat and receive messages normally. Hidden players are not suggested
or resolved unless already visible to the command sender.

In network-edge mode, Velocity is the durable authority. Paper reads and updates
the owner's preferences over authenticated wire 10 frames; Velocity accepts an
update only when the owner is currently connected through that requesting
backend and saves it before acknowledging success. Paper keeps a local cache for
delivery and short authority interruptions. Standalone mode stores preferences
in `player-ignores.yml` beside the Paper plugin data. Network mode requires all
Paper and Velocity artifacts to be upgraded together because wire 9 peers are
rejected.
