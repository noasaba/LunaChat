package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.api.ChannelId;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ExternalTranslationDemandCodecTest {
    @Test void roundTripsStableChannelIdsAndLanguageTags() throws Exception {
        ExternalTranslationDemandCodec codec = new ExternalTranslationDemandCodec();
        Map<ChannelId, Set<String>> demands = Map.of(ChannelId.random(), Set.of("ja", "en-us"));
        assertEquals(demands, codec.decode(codec.encode(demands)));
    }

    @Test void rejectsUnknownVersionDuplicateAndEmptyDemands() throws Exception {
        ExternalTranslationDemandCodec codec = new ExternalTranslationDemandCodec();
        assertThrows(java.io.IOException.class, () -> codec.decode(new byte[]{2, 0, 0}));

        UUID id = UUID.randomUUID();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(1);
        out.writeShort(1);
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
        out.writeByte(0);
        assertThrows(java.io.IOException.class, () -> codec.decode(bytes.toByteArray()));
    }
}
