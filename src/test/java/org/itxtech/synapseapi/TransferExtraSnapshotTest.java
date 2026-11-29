package org.itxtech.synapseapi;

import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.entity.attribute.Attribute;
import cn.nukkit.item.Item;
import cn.nukkit.network.Compressor;
import cn.nukkit.network.SourceInterface;
import cn.nukkit.plugin.PluginLogger;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.Config;
import cn.nukkit.utils.LoginChainData;
import com.google.gson.JsonObject;
import org.itxtech.synapseapi.camera.CameraManager;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;
import org.itxtech.synapseapi.multiprotocol.utils.AdvancedGlobalBlockPalette;
import org.itxtech.synapseapi.multiprotocol.utils.AdvancedRuntimeItemPalette;
import org.itxtech.synapseapi.multiprotocol.utils.AvailableEntityIdentifiersPalette;
import org.itxtech.synapseapi.multiprotocol.utils.BiomeDefinitions;
import org.itxtech.synapseapi.network.SynapseInterface;
import org.itxtech.synapseapi.network.protocol.spp.TransferPacket;
import org.itxtech.synapseapi.runnable.SynapseEntryPutPacketThread;
import org.itxtech.synapseapi.utils.ClientData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TransferExtraSnapshotTest {
    private static final String TARGET_HASH = "target-server-hash";

    @BeforeAll
    static void initializeRegistries() {
        Block.init();
        Item.init();
        Attribute.init();
        Server server = mock(Server.class, RETURNS_DEEP_STUBS);
        doReturn(Compressor.SNAPPY).when(server).getCompressor();
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        SynapseAPI api = mock(SynapseAPI.class);
        when(api.getLogger()).thenReturn(mock(PluginLogger.class));
        when(api.getConfig()).thenReturn(new Config());
        when(api.getResource(anyString())).thenAnswer(inv ->
                TransferExtraSnapshotTest.class.getClassLoader().getResourceAsStream(inv.getArgument(0)));
        try (MockedStatic<Server> servers = mockStatic(Server.class);
             MockedStatic<SynapseAPI> apis = mockStatic(SynapseAPI.class)) {
            servers.when(Server::getInstance).thenReturn(server);
            apis.when(SynapseAPI::getInstance).thenReturn(api);
            assertTrue(AbstractProtocol.PROTOCOL_121_20.getProtocolStart() > 0);
            AdvancedGlobalBlockPalette.getBlockRegistryChecksum();
            AdvancedRuntimeItemPalette.getItemRegistryChecksum();
            BiomeDefinitions.getBiomeRegistryChecksum();
            AvailableEntityIdentifiersPalette.getEntityRegistryChecksum();
            CameraManager.getCameraRegistryChecksum();
        }
    }

    @Test
    void encodedExtraMatchesEnqueueSnapshotDespiteSubsequentMutations() {
        Harness harness = createHarness();
        SynapsePlayer player = harness.player;

        JsonObject preNested = new JsonObject();
        preNested.addProperty("stage", "lobby");
        preNested.addProperty("count", 1);
        player.getTransferExtra().addProperty("preKey", "initial");
        player.getTransferExtra().add("nested", preNested);

        JsonObject argMetadata = new JsonObject();
        argMetadata.addProperty("mode", "bedwars");
        argMetadata.addProperty("teamSize", 4);
        JsonObject argExtra = new JsonObject();
        argExtra.addProperty("argKey", "fromArg");
        argExtra.add("metadata", argMetadata);

        try (MockedStatic<Server> servers = mockStatic(Server.class)) {
            servers.when(Server::getInstance).thenReturn(harness.server);
            assertTrue(player.transfer(TARGET_HASH, argExtra));
        }

        TransferPacket enqueued = harness.captureTransferPacket();

        // Simulate continued main-thread mutations on player.getTransferExtra() and passed extra after transfer() returns.
        player.getTransferExtra().remove("preKey");
        player.getTransferExtra().addProperty("argKey", "mutated-after-transfer");
        player.getTransferExtra().addProperty("postTransfer", true);
        player.getTransferExtra().getAsJsonObject("nested").addProperty("stage", "mutated");
        player.getTransferExtra().getAsJsonObject("nested").addProperty("extra", 99);
        player.getTransferExtra().getAsJsonObject("metadata").addProperty("mode", "skywars");
        player.getTransferExtra().getAsJsonObject("metadata").remove("teamSize");
        argMetadata.addProperty("mode", "mutated-arg");

        TransferPacket decoded = encodeAndDecode(enqueued);
        assertEquals(harness.sessionId, decoded.sessionId);
        assertEquals(TARGET_HASH, decoded.clientHash);
        assertEquals("TestPlayer", decoded.extra.get("username").getAsString());
        assertEquals("xuid-123", decoded.extra.get("xuid").getAsString());

        assertTrue(decoded.extra.has("preKey"));
        assertEquals("initial", decoded.extra.get("preKey").getAsString());
        assertEquals("fromArg", decoded.extra.get("argKey").getAsString());
        assertFalse(decoded.extra.has("postTransfer"));

        JsonObject snapshotNested = decoded.extra.getAsJsonObject("nested");
        assertNotNull(snapshotNested);
        assertEquals("lobby", snapshotNested.get("stage").getAsString());
        assertEquals(1, snapshotNested.get("count").getAsInt());
        assertFalse(snapshotNested.has("extra"));

        JsonObject snapshotMetadata = decoded.extra.getAsJsonObject("metadata");
        assertNotNull(snapshotMetadata);
        assertEquals("bedwars", snapshotMetadata.get("mode").getAsString());
        assertEquals(4, snapshotMetadata.get("teamSize").getAsInt());
    }

    @Test
    void concurrentMutationsOnTransferExtraDoNotThrowCmeDuringEncode() throws Exception {
        Harness harness = createHarness();
        SynapsePlayer player = harness.player;

        JsonObject nested = new JsonObject();
        for (int i = 0; i < 20; i++) {
            player.getTransferExtra().addProperty("base_" + i, i);
            nested.addProperty("n_" + i, i);
        }
        player.getTransferExtra().add("nested", nested);

        JsonObject extraArg = new JsonObject();
        extraArg.addProperty("route", "game-1");

        try (MockedStatic<Server> servers = mockStatic(Server.class)) {
            servers.when(Server::getInstance).thenReturn(harness.server);
            assertTrue(player.transfer(TARGET_HASH, extraArg));
        }

        TransferPacket enqueued = harness.captureTransferPacket();
        int iterations = 5000;
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> encoderFailure = new AtomicReference<>();

        Thread encoderThread = new Thread(() -> {
            ready.countDown();
            try {
                start.await();
                for (int i = 0; i < iterations; i++) {
                    enqueued.encode();
                }
            } catch (Throwable t) {
                encoderFailure.compareAndSet(null, t);
            }
        }, "transfer-packet-encoder-test");
        encoderThread.start();

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        for (int i = 0; i < iterations; i++) {
            String dynamicKey = "dyn_" + (i % 32);
            player.getTransferExtra().addProperty(dynamicKey, i);
            nested.addProperty("dyn_n_" + (i % 32), i);
            if ((i & 1) == 1) {
                player.getTransferExtra().remove(dynamicKey);
                nested.remove("dyn_n_" + (i % 32));
            }
        }
        encoderThread.join(10_000);
        assertFalse(encoderThread.isAlive(), "Encoder thread did not finish in time");

        assertNull(encoderFailure.get(), () -> "Unexpected exception during concurrent encode: " + encoderFailure.get());

        TransferPacket decoded = encodeAndDecode(enqueued);
        assertEquals("game-1", decoded.extra.get("route").getAsString());
        assertFalse(decoded.extra.has("dyn_0"));
        assertEquals(20, decoded.extra.getAsJsonObject("nested").size());
    }

    private static TransferPacket encodeAndDecode(TransferPacket packet) {
        packet.encode();
        TransferPacket decoded = new TransferPacket();
        decoded.setBuffer(packet.getBuffer(), 0);
        decoded.decode();
        return decoded;
    }

    private static Harness createHarness() {
        Server server = mock(Server.class, RETURNS_DEEP_STUBS);
        PluginManager pluginManager = mock(PluginManager.class);
        when(server.getPluginManager()).thenReturn(pluginManager);
        doReturn(Compressor.SNAPPY).when(server).getCompressor();

        ClientData clientData = new ClientData();
        clientData.clientList.put(TARGET_HASH, new ClientData.Entry("127.0.0.1", 19132, 0, 100, "target"));

        SynapseEntryPutPacketThread putPacketThread = mock(SynapseEntryPutPacketThread.class);
        SynapseInterface synapseInterface = mock(SynapseInterface.class);
        when(synapseInterface.getPutPacketThread()).thenReturn(putPacketThread);

        SynapseEntry synapseEntry = mock(SynapseEntry.class);
        when(synapseEntry.getClientData()).thenReturn(clientData);
        when(synapseEntry.getSynapseInterface()).thenReturn(synapseInterface);
        when(synapseEntry.isMainThreadInputEnabled()).thenReturn(false);

        SourceInterface sourceInterface = mock(SourceInterface.class);
        LoginChainData loginChainData = mock(LoginChainData.class);
        when(loginChainData.getXUID()).thenReturn("xuid-123");
        when(loginChainData.getViaProxyAuthToken()).thenReturn(null);

        UUID sessionId = UUID.randomUUID();
        TestPlayer player;
        try (MockedStatic<Server> servers = mockStatic(Server.class)) {
            servers.when(Server::getInstance).thenReturn(server);
            player = new TestPlayer(sourceInterface, synapseEntry, 1L, new InetSocketAddress("127.0.0.1", 19132));
        }
        player.configure(server, sessionId, "TestPlayer", loginChainData);

        return new Harness(server, putPacketThread, sessionId, player);
    }

    private record Harness(Server server, SynapseEntryPutPacketThread putPacketThread, UUID sessionId, TestPlayer player) {
        TransferPacket captureTransferPacket() {
            ArgumentCaptor<TransferPacket> captor = ArgumentCaptor.forClass(TransferPacket.class);
            verify(putPacketThread).addTransferBarrier(eq(player), captor.capture());
            return captor.getValue();
        }
    }

    static class TestPlayer extends SynapsePlayer {
        TestPlayer(SourceInterface source, SynapseEntry entry, Long id, InetSocketAddress address) {
            super(source, entry, id, address);
        }

        void configure(Server server, UUID sessionId, String originName, LoginChainData loginChainData) {
            this.server = server;
            this.sessionId = sessionId;
            this.originName = originName;
            this.loginChainData = loginChainData;
            this.isSynapseLogin = true;
        }
    }
}
