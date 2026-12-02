package org.itxtech.synapseapi;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.data.ServerConfiguration;
import cn.nukkit.entity.attribute.Attribute;
import cn.nukkit.item.Item;
import cn.nukkit.lang.BaseLang;
import cn.nukkit.lang.TranslationContainer;
import cn.nukkit.network.Compressor;
import cn.nukkit.network.SourceInterface;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.plugin.PluginLogger;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.MainLogger;
import com.google.gson.JsonObject;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;
import org.itxtech.synapseapi.multiprotocol.protocol112.protocol.ClientCacheBlobStatusPacket112;
import org.itxtech.synapseapi.multiprotocol.protocol112.protocol.ClientCacheMissResponsePacket112;
import org.itxtech.synapseapi.multiprotocol.protocol12630.protocol.ClientCacheBlobStatusPacket12630;
import org.itxtech.synapseapi.network.protocol.spp.PlayerLoginPacket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ClientBlobCacheTrackingTest {

    @BeforeAll
    static void initRegistries() {
        Block.init();
        Item.init();
        Attribute.init();
        Server bootstrapServer = mock(Server.class);
        when(bootstrapServer.getCompressor()).thenReturn(Compressor.ZLIB);
        SynapseAPI bootstrapApi = mock(SynapseAPI.class);
        when(bootstrapApi.getLogger()).thenReturn(mock(PluginLogger.class));
        try (MockedStatic<Server> global = mockStatic(Server.class);
             MockedStatic<SynapseAPI> apiStatic = mockStatic(SynapseAPI.class)) {
            global.when(Server::getInstance).thenReturn(bootstrapServer);
            apiStatic.when(SynapseAPI::getInstance).thenReturn(bootstrapApi);
            assertNotNull(AbstractProtocol.PROTOCOL_126_30);
        }
    }

    @Test
    void sharedHashSecondMissAndHitThenMissStillReturnBlobWithoutDoubleCounting() {
        Probe112 player = createProbe112();
        List<DataPacket> sent = new ArrayList<>();
        doAnswer(call -> {
            sent.add(call.getArgument(0));
            return true;
        }).when(player).dataPacket(any(DataPacket.class));

        long sharedHash = 0x1122334455667788L;
        byte[] grassBlob = new byte[]{1, 2, 3, 4};
        player.trackClientCacheBlob(sharedHash, grassBlob);
        player.trackClientCacheBlob(sharedHash, grassBlob);
        assertEquals(2, player.clientCacheTrack.get(sharedHash).refCnt());

        ClientCacheBlobStatusPacket112 missPk = new ClientCacheBlobStatusPacket112();
        missPk.missSet = LongOpenHashSet.of(sharedHash);
        missPk.hitSet = new LongOpenHashSet();

        // 第一次 miss：返回 blob，并按 refCnt=2 记账
        player.handleDataPacket(missPk);
        assertEquals(2, player.clientChunkLoadCount);
        assertSame(grassBlob, ((ClientCacheMissResponsePacket112) sent.getLast()).blobs.get(sharedHash));

        // 第二个平坦子区块的并发 miss 到达时仍能补回同一 blob，且不重复记账
        player.handleDataPacket(missPk);
        assertEquals(2, player.clientChunkLoadCount);
        assertSame(grassBlob, ((ClientCacheMissResponsePacket112) sent.getLast()).blobs.get(sharedHash));

        // 另一哈希先 hit 后 miss（如客户端缓存淘汰或竞态），仍能从最近发送缓存补回 blob
        long hitThenMissHash = 0x2233445566778899L;
        byte[] biomeBlob = new byte[]{9, 8, 7};
        player.trackClientCacheBlob(hitThenMissHash, biomeBlob);
        player.trackClientCacheBlob(hitThenMissHash, biomeBlob);

        ClientCacheBlobStatusPacket112 hitPk = new ClientCacheBlobStatusPacket112();
        hitPk.missSet = new LongOpenHashSet();
        hitPk.hitSet = LongOpenHashSet.of(hitThenMissHash);
        player.handleDataPacket(hitPk);
        assertEquals(4, player.clientChunkLoadCount);

        ClientCacheBlobStatusPacket112 lateMissPk = new ClientCacheBlobStatusPacket112();
        lateMissPk.missSet = LongOpenHashSet.of(hitThenMissHash);
        lateMissPk.hitSet = new LongOpenHashSet();
        player.handleDataPacket(lateMissPk);
        assertEquals(4, player.clientChunkLoadCount);
        assertSame(biomeBlob, ((ClientCacheMissResponsePacket112) sent.getLast()).blobs.get(hitThenMissHash));
    }

    @Test
    void protocol12630BlobStatusUsesSharedRecentCacheForConcurrentMisses() {
        Probe116100 player = createProbe116100();
        List<DataPacket> sent = new ArrayList<>();
        doAnswer(call -> {
            sent.add(call.getArgument(0));
            return true;
        }).when(player).dataPacket(any(DataPacket.class));

        long sharedHash = 0x7766554433221100L;
        byte[] subChunkBlob = new byte[]{5, 6, 7};
        player.trackClientCacheBlob(sharedHash, subChunkBlob);
        player.trackClientCacheBlob(sharedHash, subChunkBlob);

        ClientCacheBlobStatusPacket12630 missPk = new ClientCacheBlobStatusPacket12630();
        missPk.missSet = LongOpenHashSet.of(sharedHash);
        missPk.hitSet = new LongOpenHashSet();

        player.handleDataPacket(missPk);
        assertSame(subChunkBlob, ((ClientCacheMissResponsePacket112) sent.getLast()).blobs.get(sharedHash));
        assertEquals(2, player.clientChunkLoadCount);

        player.handleDataPacket(missPk);
        assertSame(subChunkBlob, ((ClientCacheMissResponsePacket112) sent.getLast()).blobs.get(sharedHash));
        assertEquals(2, player.clientChunkLoadCount);
    }

    @Test
    void blobCacheBoundsCapacityAndClearsOnDisconnect() {
        Probe112 player = createProbe112();
        List<DataPacket> sent = new ArrayList<>();
        doAnswer(call -> {
            sent.add(call.getArgument(0));
            return true;
        }).when(player).dataPacket(any(DataPacket.class));

        int total = SynapsePlayer112.CLIENT_CACHE_TRACK_MAX_SIZE + 32;
        for (int i = 1; i <= total; i++) {
            player.trackClientCacheBlob(i, new byte[]{(byte) i});
        }
        assertEquals(SynapsePlayer112.CLIENT_CACHE_TRACK_MAX_SIZE, player.clientCacheTrack.size());
        assertFalse(player.clientCacheTrack.containsKey(1L), "Oldest unacked blob track must be evicted when cap exceeded");
        assertTrue(player.clientCacheTrack.containsKey(total));

        // 走真实 SynapsePlayer112.close() 触发断线清理
        Server server = player.getServer();
        when(server.getLanguage()).thenReturn(mock(BaseLang.class));
        when(server.getOnlinePlayers()).thenReturn(Collections.emptyMap());
        when(server.getOnlinePlayerList()).thenReturn(new Player[0]);
        doNothing().when(player).despawnFromAll();
        try (MockedStatic<Server> global = mockStatic(Server.class)) {
            global.when(Server::getInstance).thenReturn(server);
            player.close(new TranslationContainer(""), "disconnect", false);
        }
        assertTrue(player.isClosed());
        assertTrue(player.clientCacheTrack.isEmpty(), "close() must clear clientCacheTrack");

        ClientCacheBlobStatusPacket112 afterCloseMiss = new ClientCacheBlobStatusPacket112();
        afterCloseMiss.missSet = LongOpenHashSet.of(total);
        afterCloseMiss.hitSet = new LongOpenHashSet();
        player.handleDataPacket(afterCloseMiss);
        assertTrue(((ClientCacheMissResponsePacket112) sent.getLast()).blobs.isEmpty(),
                "close() must clear recentClientBlobs so post-disconnect misses do not retain old blobs");
    }

    @Test
    void transferLoginRestoresBlobCacheOnlyWhenExtraFlagIsTrueAndNotFirstTimeLogin() {
        Probe112 transferTrue = createUninitProbe112();
        JsonObject extraTrue = new JsonObject();
        extraTrue.addProperty("blob_cache", true);
        PlayerLoginPacket transferPk = createLoginPacket(false, extraTrue);
        transferTrue.handleLoginPacket(transferPk);
        assertTrue(transferTrue.isBlobCacheAvailable(), "Transfer login with extra.blob_cache=true must pre-initialize blob cache");

        // 幂等：重复收到 ClientCacheStatusPacket 时不应重复翻倍 chunksPerTick
        int chunksAfterFirstInit = transferTrue.getChunksPerTick();
        transferTrue.initClientBlobCache();
        assertEquals(chunksAfterFirstInit, transferTrue.getChunksPerTick());

        Probe112 transferFalse = createUninitProbe112();
        JsonObject extraFalse = new JsonObject();
        extraFalse.addProperty("blob_cache", false);
        transferFalse.handleLoginPacket(createLoginPacket(false, extraFalse));
        assertFalse(transferFalse.isBlobCacheAvailable(), "Transfer login with extra.blob_cache=false must not enable blob cache");

        Probe112 firstTime = createUninitProbe112();
        firstTime.handleLoginPacket(createLoginPacket(true, extraTrue));
        assertFalse(firstTime.isBlobCacheAvailable(), "First-time login must wait for ClientCacheStatusPacket");
    }

    private static PlayerLoginPacket createLoginPacket(boolean firstTime, JsonObject extra) {
        PlayerLoginPacket pk = new PlayerLoginPacket();
        pk.isFirstTime = firstTime;
        pk.protocol = AbstractProtocol.PROTOCOL_112.getProtocolStart();
        pk.extra = extra;
        pk.decodedLoginPacket = mock(DataPacket.class);
        return pk;
    }

    private static Server createServer() {
        Server server = mock(Server.class);
        PluginManager plugins = mock(PluginManager.class);
        when(server.getConfiguration()).thenReturn(mock(ServerConfiguration.class));
        when(server.getPluginManager()).thenReturn(plugins);
        when(server.getLogger()).thenReturn(mock(MainLogger.class));
        return server;
    }

    private static Probe112 createUninitProbe112() {
        Server server = createServer();
        Probe112 player;
        try (MockedStatic<Server> global = mockStatic(Server.class)) {
            global.when(Server::getInstance).thenReturn(server);
            player = mock(Probe112.class, withSettings().useConstructor().defaultAnswer(CALLS_REAL_METHODS));
        }
        player.prepare(server);
        doNothing().when(player).handleDataPacket(any(DataPacket.class));
        return player;
    }

    private static Probe112 createProbe112() {
        Server server = createServer();
        Probe112 player;
        try (MockedStatic<Server> global = mockStatic(Server.class)) {
            global.when(Server::getInstance).thenReturn(server);
            player = mock(Probe112.class, withSettings().useConstructor().defaultAnswer(CALLS_REAL_METHODS));
        }
        player.prepare(server);
        player.initClientBlobCache();
        return player;
    }

    private static Probe116100 createProbe116100() {
        Server server = createServer();
        Probe116100 player;
        try (MockedStatic<Server> global = mockStatic(Server.class)) {
            global.when(Server::getInstance).thenReturn(server);
            player = mock(Probe116100.class, withSettings().useConstructor().defaultAnswer(CALLS_REAL_METHODS));
        }
        player.prepare(server);
        doReturn(true).when(player).isInitialized();
        player.initClientBlobCache();
        return player;
    }

    static class Probe112 extends SynapsePlayer112 {
        Probe112() {
            super(mock(SourceInterface.class), mock(SynapseEntry.class), 0L, new InetSocketAddress("127.0.0.1", 19132));
        }

        void prepare(Server server) {
            this.server = server;
            this.isSynapseLogin = true;
            this.connected = true;
            this.usedChunks = new Long2BooleanOpenHashMap();
            this.username = "Tester";
            this.chunksPerTick = 4;
        }
    }

    static class Probe116100 extends SynapsePlayer116100 {
        Probe116100() {
            super(mock(SourceInterface.class), mock(SynapseEntry.class), 0L, new InetSocketAddress("127.0.0.1", 19132));
        }

        void prepare(Server server) {
            this.server = server;
            this.isSynapseLogin = true;
            this.connected = true;
            this.protocol = AbstractProtocol.PROTOCOL_126_30.getProtocolStart();
            this.username = "Tester12630";
            this.chunksPerTick = 4;
        }
    }
}
