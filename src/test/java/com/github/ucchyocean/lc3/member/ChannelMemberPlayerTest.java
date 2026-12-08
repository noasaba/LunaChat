package com.github.ucchyocean.lc3.member;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ChannelMemberPlayerTest {
    @Test
    public void exactOnlineFloodgateNameResolvesWithoutAnOfflineProfileLookup() throws Exception {
        UUID bedrockId = UUID.randomUUID();
        UUID javaId = UUID.randomUUID();
        String bedrockName = ".BedrockPlayerLongerThan16";
        String javaName = "BedrockPlayer";
        Player bedrock = player(bedrockId, bedrockName);
        Player java = player(javaId, javaName);
        Map<String, Player> byName = Map.of(bedrockName, bedrock, javaName, java);
        Map<UUID, Player> byId = Map.of(bedrockId, bedrock, javaId, java);
        Server server = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayerExact" -> byName.get(args[0]);
                    case "getPlayer" -> byId.get(args[0]);
                    default -> throw new AssertionError("Unexpected server lookup: " + method.getName());
                });
        Field serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Object previous = serverField.get(null);
        serverField.set(null, server);
        try {
            assertEquals("$" + bedrockId, ChannelMemberPlayer.getChannelMember(bedrockName).toString());
            assertEquals("$" + javaId, ChannelMemberPlayer.getChannelMember(javaName).toString());
            assertEquals(bedrockName, ChannelMemberPlayer.getChannelMember(bedrockName).getName());
        } finally {
            serverField.set(null, previous);
        }
    }

    private static Player player(UUID id, String name) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> name;
                    default -> throw new AssertionError("Unexpected player lookup: " + method.getName());
                });
    }
}
