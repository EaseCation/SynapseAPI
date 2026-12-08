package org.itxtech.synapseapi;

import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.item.Item;
import cn.nukkit.network.Compressor;
import cn.nukkit.level.Dimension;
import cn.nukkit.level.GlobalBlockPaletteInterface.StaticVersion;
import cn.nukkit.level.Level;
import org.itxtech.synapseapi.multiprotocol.protocol18.protocol.NetworkChunkPublisherUpdatePacket18;
import cn.nukkit.math.BlockVector3;
import cn.nukkit.level.HeightRange;
import cn.nukkit.level.format.generic.ChunkBlobCache;
import cn.nukkit.level.format.generic.ChunkCachedData;
import cn.nukkit.network.protocol.ChunkRadiusUpdatedPacket;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.LevelChunkPacket;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;
import org.itxtech.synapseapi.multiprotocol.protocol11920.protocol.NetworkChunkPublisherUpdatePacket11920;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class SynapseChunkPublisherAndViewDistanceTest {

    @BeforeAll
    static void initProtocols() {
        Block.init();
        Item.init();
        Server server = mock(Server.class);
        when(server.getCompressor()).thenReturn(Compressor.SNAPPY);
        try (MockedStatic<Server> servers = mockStatic(Server.class)) {
            servers.when(Server::getInstance).thenReturn(server);
            AbstractProtocol.PROTOCOL_121_40.getProtocolStart();
        }
    }

    private static ProbePlayer116100 createPlayer(Server server, Level level, List<DataPacket> sent) {
        ProbePlayer116100 player = mock(ProbePlayer116100.class, CALLS_REAL_METHODS);
        player.configure(server, level);
        doAnswer(call -> {
            sent.add(call.getArgument(0));
            return true;
        }).when(player).dataPacket(any(DataPacket.class));
        return player;
    }

    @Test
    void publisherCentersOnChunkMiddleWithHysteresisBufferAndStillUpdatesWhenLoadQueueEmpty() {
        Server server = mock(Server.class);
        Level level = mock(Level.class);
        when(level.getDimension()).thenReturn(Dimension.OVERWORLD);
        when(level.getChunkEntities(anyInt(), anyInt())).thenReturn(Collections.emptyMap());
        when(server.getViewDistance()).thenReturn(8);

        List<DataPacket> sent = new ArrayList<>();
        ProbePlayer116100 player = createPlayer(server, level, sent);
        player.x = -1.2; // chunkX = -1 -> centerX = -8
        player.y = 64.0;
        player.z = 31.9; // chunkZ = 1 -> centerZ = 24
        player.setInitialRadii(10, 10);
        player.hysteresis = 2;

        // Pre-populate every chunk within radius 10 so orderChunks produces an empty loadQueue.
        for (int dx = -10; dx <= 10; dx++) {
            for (int dz = -10; dz <= 10; dz++) {
                if (dx * dx + dz * dz <= 100) {
                    player.usedChunks.put(Level.chunkHash(-1 + dx, 1 + dz), true);
                }
            }
        }

        assertTrue(player.orderChunks());
        assertTrue(player.isLoadQueueEmpty());
        assertEquals(1, sent.size(), "orderChunks must update chunk publisher even when loadQueue is empty");

        NetworkChunkPublisherUpdatePacket11920 pk = assertInstanceOf(NetworkChunkPublisherUpdatePacket11920.class, sent.getFirst());
        assertEquals(-8, pk.x);
        assertEquals(64, pk.y);
        assertEquals(24, pk.z);
        assertEquals((10 + 2 + 2) << 4, pk.radius);

        // Calling again in same chunk/radius/dimension/level is deduplicated.
        player.noticeChunkPublisherUpdate();
        assertEquals(1, sent.size());
    }

    @Test
    void setViewDistanceHonorsOverrideAndUpdatesPublisherAndOrder() {
        Server server = mock(Server.class);
        Level level = mock(Level.class);
        when(server.getViewDistance()).thenReturn(5);

        List<DataPacket> sent = new ArrayList<>();
        ProbePlayer116100 player = createPlayer(server, level, sent);
        player.x = 16.2;
        player.y = 70.0;
        player.z = 0.4;
        player.setInitialRadii(5, 16);
        player.clientMaxViewDistance = 16;
        player.maxRadiusOverride = 14;
        player.hysteresis = 2;
        player.setNextChunkOrderRun(200);

        assertTrue(player.setViewDistance(14));
        assertEquals(14, player.getViewDistance());
        assertEquals(0, player.getNextChunkOrderRun());

        assertEquals(2, sent.size());
        ChunkRadiusUpdatedPacket radiusPk = assertInstanceOf(ChunkRadiusUpdatedPacket.class, sent.get(0));
        assertEquals(14, radiusPk.radius);
        NetworkChunkPublisherUpdatePacket11920 pubPk = assertInstanceOf(NetworkChunkPublisherUpdatePacket11920.class, sent.get(1));
        assertEquals(24, pubPk.x);
        assertEquals(8, pubPk.z);
        assertEquals((14 + 2 + 2) << 4, pubPk.radius);
    }

    @Test
    void setViewDistanceNeverExceedsClientRequestedViewDistanceEvenWhenClientMaxIsHigher() {
        Server server = mock(Server.class);
        Level level = mock(Level.class);
        when(server.getViewDistance()).thenReturn(8);

        List<DataPacket> sent = new ArrayList<>();
        ProbePlayer116100 player = createPlayer(server, level, sent);
        player.x = 16.2;
        player.y = 70.0;
        player.z = 0.4;
        // 客户端真实渲染视距为 4（如 gfx_viewdistance=64），硬件滑块上限为 16
        player.setInitialRadii(4, 4);
        player.clientMaxViewDistance = 16;
        player.maxRadiusOverride = 14;
        player.hysteresis = 2;

        assertFalse(player.setViewDistance(12),
                "setViewDistance(12) must clamp to client requested viewDistance=4 rather than clientMaxViewDistance=16");
        assertEquals(4, player.getViewDistance());
        assertTrue(sent.isEmpty());

        // 若客户端请求视距为 6、当前 chunkRadius 为 4，调用 setViewDistance(12) 应只抬升到 6
        player.setInitialRadii(4, 6);
        assertTrue(player.setViewDistance(12));
        assertEquals(6, player.getViewDistance());
        assertEquals(2, sent.size());
        ChunkRadiusUpdatedPacket radiusPk = assertInstanceOf(ChunkRadiusUpdatedPacket.class, sent.get(0));
        assertEquals(6, radiusPk.radius);
        NetworkChunkPublisherUpdatePacket11920 pubPk = assertInstanceOf(NetworkChunkPublisherUpdatePacket11920.class, sent.get(1));
        assertEquals((6 + 2 + 2) << 4, pubPk.radius);

        // 客户端首包未到达、viewDistance 尚未初始化（<=0）时，不误坍缩到 4
        sent.clear();
        player.setInitialRadii(5, 0);
        player.clientMaxViewDistance = -1;
        player.maxRadiusOverride = 10;
        assertTrue(player.setViewDistance(8));
        assertEquals(8, player.getViewDistance());
    }

    @Test
    void cachedSendChunkRespectsCenterChunkWithoutCacheGuard() {
        Server server = mock(Server.class);
        Level level = mock(Level.class);
        when(level.getChunkEntities(anyInt(), anyInt())).thenReturn(Collections.emptyMap());

        List<DataPacket> sent = new ArrayList<>();
        ProbePlayer116100 player = createPlayer(server, level, sent);
        player.x = 32.5; // chunkX = 2
        player.y = 64.0;
        player.z = 48.5; // chunkZ = 3
        player.setInitialRadii(8, 8);
        player.clientCacheTrack = new Long2ObjectOpenHashMap<>();
        doReturn(true).when(player).isBlobCacheAvailable();
        doReturn(false).when(player).isBlobCacheDisabled();
        doReturn(false).when(player).isSubChunkRequestAvailable();
        doReturn(false).when(player).isNeedLevelChangeLoadScreen();
        doReturn(false).when(player).isMainThreadInputEnabled();

        ChunkBlobCache blobCache = new ChunkBlobCache(
                new long[]{111L},
                new Long2ObjectOpenHashMap<>(Collections.singletonMap(111L, new byte[]{1, 2})),
                new long[]{111L},
                new Long2ObjectOpenHashMap<>(Collections.singletonMap(111L, new byte[]{1, 2})),
                new byte[]{3},
                new byte[0],
                new byte[0][]
        );
        ChunkCachedData cachedData = new ChunkCachedData(4, new byte[0], new byte[0][], new boolean[0], blobCache, null, 1L);
        cn.nukkit.network.protocol.LevelChunkPacket12060 cachedPacket = new cn.nukkit.network.protocol.LevelChunkPacket12060();
        cachedPacket.data = new byte[]{9, 8, 7};

        player.sendChunk(0, 2, 3, 4, cachedData, cachedPacket);

        LevelChunkPacket sentChunk = sent.stream()
                .filter(p -> p instanceof LevelChunkPacket)
                .map(p -> (LevelChunkPacket) p)
                .findFirst()
                .orElseThrow();
        assertFalse(sentChunk.cacheEnabled, "Center chunk must bypass blob cache when CENTER_CHUNK_WITHOUT_CACHE is enabled");
        assertArrayEquals(new byte[]{9, 8, 7}, sentChunk.data);
    }

    @Test
    void netease860And898KeepBlobCacheEnabledOnCenterChunkInBothCachedAndUncachedPaths() {
        for (int proto : new int[]{AbstractProtocol.PROTOCOL_121_124.getProtocolStart(), AbstractProtocol.PROTOCOL_121_130.getProtocolStart()}) {
            Server server = mock(Server.class);
            Level level = mock(Level.class);
            when(level.getChunkEntities(anyInt(), anyInt())).thenReturn(Collections.emptyMap());

            List<DataPacket> sent = new ArrayList<>();
            ProbePlayer116100 player = createPlayer(server, level, sent);
            player.setProtocolAndBlockVersion(proto, StaticVersion.fromProtocol(proto, true));
            player.x = 32.5; // chunkX = 2
            player.y = 64.0;
            player.z = 48.5; // chunkZ = 3
            player.setInitialRadii(12, 12);
            player.clientCacheTrack = new Long2ObjectOpenHashMap<>();
            doReturn(true).when(player).isNetEaseClient();
            doReturn(true).when(player).isBlobCacheAvailable();
            doReturn(false).when(player).isBlobCacheDisabled();
            doReturn(false).when(player).isSubChunkRequestAvailable();
            doReturn(false).when(player).isNeedLevelChangeLoadScreen();
            doReturn(false).when(player).isMainThreadInputEnabled();

            ChunkBlobCache blobCache = new ChunkBlobCache(
                    new long[]{111L, 222L},
                    new Long2ObjectOpenHashMap<>(Collections.singletonMap(111L, new byte[]{1, 2})),
                    new long[]{111L, 222L},
                    new Long2ObjectOpenHashMap<>(Collections.singletonMap(111L, new byte[]{1, 2})),
                    new byte[]{3},
                    new byte[0],
                    new byte[0][]
            );
            ChunkCachedData cachedData = new ChunkCachedData(4, new byte[0], new byte[0][], new boolean[0], blobCache, null, 1L);
            cn.nukkit.network.protocol.LevelChunkPacket12060 cachedPacket = new cn.nukkit.network.protocol.LevelChunkPacket12060();
            cachedPacket.data = new byte[]{9, 8, 7};

            // Cached 6-arg path
            player.sendChunk(0, 2, 3, 4, cachedData, cachedPacket);
            LevelChunkPacket sentCached = sent.stream()
                    .filter(p -> p instanceof LevelChunkPacket)
                    .map(p -> (LevelChunkPacket) p)
                    .findFirst()
                    .orElseThrow();
            assertTrue(sentCached.cacheEnabled,
                    "NetEase protocol " + proto + " must keep blob cache enabled even on center chunk (cached path)");
            assertArrayEquals(new byte[]{3}, sentCached.data);

            // Uncached 7-arg path
            sent.clear();
            player.sendChunk(0, 2, 3, 4, cachedData, new byte[]{9, 8, 7}, new byte[0]);
            LevelChunkPacket sentUncached = sent.stream()
                    .filter(p -> p instanceof LevelChunkPacket)
                    .map(p -> (LevelChunkPacket) p)
                    .findFirst()
                    .orElseThrow();
            assertTrue(sentUncached.cacheEnabled,
                    "NetEase protocol " + proto + " must keep blob cache enabled even on center chunk (uncached path)");
            assertArrayEquals(new byte[]{3}, sentUncached.data);
        }
    }


    @Test
    void legacyProtocolUsesCustomChunkPublisherCenterAndRadius() {
        Server server = mock(Server.class);
        Level level = mock(Level.class);
        List<DataPacket> sent = new ArrayList<>();
        ProbePlayer116100 player = createPlayer(server, level, sent);
        player.setProtocolAndBlockVersion(AbstractProtocol.PROTOCOL_118_30.getProtocolStart(), null);
        player.x = 0.5;
        player.y = 65.0;
        player.z = -9.5;
        player.setInitialRadii(40, 40);
        player.customPublisherCenter = new BlockVector3(0, 65, 528);
        player.customPublisherRadius = 39 << 4;

        player.noticeChunkPublisherUpdate();
        assertEquals(1, sent.size());
        NetworkChunkPublisherUpdatePacket18 pk = assertInstanceOf(NetworkChunkPublisherUpdatePacket18.class, sent.get(0));
        assertEquals(new BlockVector3(0, 65, 528), pk.position);
        assertEquals(39 << 4, pk.radius);

        // Moving custom center triggers a fresh legacy packet instead of staying frozen on stale dedup cache
        sent.clear();
        player.customPublisherCenter = new BlockVector3(16, 70, 544);
        player.noticeChunkPublisherUpdate();
        assertEquals(1, sent.size());
        NetworkChunkPublisherUpdatePacket18 pk2 = assertInstanceOf(NetworkChunkPublisherUpdatePacket18.class, sent.get(0));
        assertEquals(new BlockVector3(16, 70, 544), pk2.position);
        assertEquals(39 << 4, pk2.radius);
    }

    @Test
    void handleSubChunkRequestUsesCustomChunkOrderCenter() {
        Server server = mock(Server.class);
        Level level = mock(Level.class);
        when(level.getHeightRange()).thenReturn(HeightRange.blockY(-64, 320));
        List<DataPacket> sent = new ArrayList<>();
        ProbePlayer116100 player = createPlayer(server, level, sent);
        player.x = 0.5;
        player.y = 65.0;
        player.z = -9.5; // chunkZ = -1
        player.setInitialRadii(40, 40);
        player.customPublisherCenter = new BlockVector3(0, 65, 528); // chunkZ = 33
        player.customPublisherRadius = 39 << 4;
        doReturn(1).when(player).getLoaderId();

        // Managed chunk (0, 50) is 17 chunks from custom center (0, 33), though 51 chunks from player chunkZ=-1
        assertTrue(player.handleSubChunkRequest(0, 0, 4, 50));
        assertTrue(sent.isEmpty(), "Accepted subchunk request must not send NO_SUCH_CHUNK");

        // Out-of-bounds relative to custom center (0, 33) + radius(40) + threshold(2) = 75 -> z=80 rejected
        assertFalse(player.handleSubChunkRequest(0, 0, 4, 80));
        assertEquals(1, sent.size());
    }

    static class ProbePlayer116100 extends SynapsePlayer116100 {
        int hysteresis;
        int maxRadiusOverride = -1;
        BlockVector3 customPublisherCenter;
        int customPublisherRadius = -1;

        ProbePlayer116100() {
            super(null, null, 0L, new InetSocketAddress("127.0.0.1", 19132));
        }

        void configure(Server server, Level level) {
            this.server = server;
            this.level = level;
            this.connected = true;
            this.spawned = true;
            this.protocol = AbstractProtocol.PROTOCOL_121_40.getProtocolStart();
            this.allowOrderChunks = true;
            this.transferDimension = -1;
            this.usedChunks = new Long2BooleanOpenHashMap();
            this.loadQueue = new Long2IntOpenHashMap();
            setFinalField("subChunkSendQueue", new Long2ObjectOpenHashMap<>());
            setFinalField("subChunkRequestQueue", new Long2ObjectOpenHashMap<>());
        }

        private void setFinalField(String name, Object value) {
            try {
                java.lang.reflect.Field field = SynapsePlayer116100.class.getDeclaredField(name);
                field.setAccessible(true);
                field.set(this, value);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        void setProtocolAndBlockVersion(int proto, StaticVersion version) {
            this.protocol = proto;
            this.blockVersion = version;
        }

        void setInitialRadii(int chunkRadius, int viewDistance) {
            this.chunkRadius = chunkRadius;
            this.viewDistance = viewDistance;
        }

        boolean isLoadQueueEmpty() {
            return this.loadQueue.isEmpty();
        }

        void setNextChunkOrderRun(int ticks) {
            this.nextChunkOrderRun = ticks;
        }

        int getNextChunkOrderRun() {
            return this.nextChunkOrderRun;
        }

        @Override
        public int getChunkUnloadHysteresis() {
            return hysteresis;
        }

        @Override
        public int getMaxChunkRadiusOverride() {
            return maxRadiusOverride;
        }

        @Override
        protected BlockVector3 getCustomChunkPublisherCenter() {
            return customPublisherCenter;
        }

        @Override
        protected int getCustomChunkPublisherRadius() {
            return customPublisherRadius;
        }
    }
}
