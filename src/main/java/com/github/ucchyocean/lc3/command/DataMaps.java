/*
 * @author     ucchy
 * @license    LGPLv3
 * @copyright  Copyright ucchy 2020
 */
package com.github.ucchyocean.lc3.command;

import java.util.HashMap;
import java.util.UUID;

/**
 * データマップ
 * @author ucchy
 */
public class DataMaps {

    /** 招待された人→招待されたチャンネル名 のマップ */
    protected static HashMap<String, String> inviteMap;

    /** 招待された人→招待した人 のマップ */
    protected static HashMap<String, String> inviterMap;

    /** tell/rコマンドの送信者→受信者 のマップ */
    protected static HashMap<String, String> privateMessageMap;
    /** UUID-only reply state for network mode; names are display/cache hints only. */
    protected static HashMap<UUID, UUID> privateReplyMap;
    protected static HashMap<UUID, String> privateReplyNames;

    static {
        inviteMap = new HashMap<String, String>();
        inviterMap = new HashMap<String, String>();
        privateMessageMap = new HashMap<String, String>();
        privateReplyMap = new HashMap<UUID, UUID>();
        privateReplyNames = new HashMap<UUID, String>();
    }

    public static synchronized void rememberPrivate(UUID sender, String senderName, UUID target, String targetName) {
        privateReplyMap.put(sender, target); privateReplyNames.put(sender, targetName);
        privateReplyMap.put(target, sender); privateReplyNames.put(target, senderName);
    }

    /** Records the caller's reply target when `/tell <player>` opens a conversation without sending a message. */
    public static synchronized void rememberPrivateReplyTarget(UUID sender, UUID target, String targetName) {
        privateReplyMap.put(sender, target);
        privateReplyNames.put(sender, targetName);
    }

    /** Drops session-only reply state when either participant leaves the network. */
    public static synchronized void clearPrivateReply(UUID player) {
        if (player == null) return;
        privateReplyMap.remove(player);
        privateReplyNames.remove(player);
        privateReplyMap.entrySet().removeIf(entry -> {
            if (!player.equals(entry.getValue())) return false;
            privateReplyNames.remove(entry.getKey());
            return true;
        });
    }
}
