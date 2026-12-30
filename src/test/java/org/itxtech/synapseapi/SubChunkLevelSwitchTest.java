package org.itxtech.synapseapi;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.entity.Entity;
import cn.nukkit.level.HeightRange;
import cn.nukkit.level.Level;
import cn.nukkit.level.format.LevelProvider;
import cn.nukkit.level.format.generic.BaseFullChunk;
import cn.nukkit.level.util.AroundPlayerChunkComparator;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.SubChunkPacket;
import cn.nukkit.plugin.PluginManager;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 换世界后，接入层持有的子区块请求必须全部结算，不能带到新世界，也不能阻塞新世界同坐标的请求。
 */
class SubChunkLevelSwitchTest {
    private static final int BUDGET = 4;

    @Test
    void requestsBeyondTickBudgetAreAnsweredInsteadOfMovingToNewLevel() throws Exception {
        Level old = level();
        Level target = mock(Level.class);
        Session session = new Session(1, old);
        for (int x = 1; x <= BUDGET + 1; x++) {
            session.request(x);
        }
        session.player.processSubChunkRequest();
        for (int x = 1; x <= BUDGET + 1; x++) {
            assertTrue(session.player.hasPendingSubChunkRequest(Level.chunkHash(x, 0)));
        }

        assertTrue(session.player.switchLevel(target));
        session.player.processSubChunkRequest();

        assertEquals(BUDGET + 1, session.rejected.size());
        assertTrue(session.rejected.stream().allMatch(packet -> packet.requestResult == SubChunkPacket.REQUEST_RESULT_NO_SUCH_CHUNK));
        verify(target, never()).requestSubChunks(anyInt(), anyInt(), any(), anyInt());
        for (int x = 1; x <= BUDGET + 1; x++) {
            assertFalse(session.player.hasPendingSubChunkRequest(Level.chunkHash(x, 0)));
        }
    }

    @Test
    void peerSwitchedInsideDeliveryCallbackCanRequestSameColumnInNewLevel() throws Exception {
        Level old = level();
        Level target = mock(Level.class);
        when(target.getHeightRange()).thenReturn(HeightRange.blockY(0, 256));
        Session first = new Session(1, old);
        Session peer = new Session(2, old);
        for (Session session : List.of(first, peer)) {
            session.request(1);
            session.player.processSubChunkRequest();
        }
        // 无论先结算谁，都在其发包期间把另一名等待者切走
        first.onPacket = () -> switchOnce(peer, old, target);
        peer.onPacket = () -> switchOnce(first, old, target);

        finishTask(old);

        Session switched = first.player.level == target ? first : peer;
        assertTrue(switched.player.level == target);
        assertEquals(1, switched.rejected.size());
        assertFalse(switched.player.hasPendingSubChunkRequest(Level.chunkHash(1, 0)));
        switched.request(1);
        switched.player.processSubChunkRequest();
        verify(target).requestSubChunks(1, 0, switched.player, 0);
    }

    @Test
    void oldTaskCannotSettleRequestMadeAfterReturning() throws Exception {
        Level old = level();
        Session session = new Session(1, old);
        session.request(1);
        session.player.processSubChunkRequest();
        assertTrue(session.player.switchLevel(mock(Level.class)));
        assertTrue(session.player.switchLevel(old));
        session.rejected.clear();

        session.request(1);
        finishTask(old);

        assertTrue(session.rejected.isEmpty());
        assertTrue(session.player.hasPendingSubChunkRequest(Level.chunkHash(1, 0)));
    }

    private static void switchOnce(Session session, Level old, Level target) {
        if (session.player.level == old && session.rejected.isEmpty()) {
            session.onPacket = () -> {
            };
            assertTrue(session.player.switchLevel(target));
        }
    }

    /**
     * 第 1 列的编码任务结束，按失败结算；成功投递使用相同的“先摘除整列再逐个发包”顺序。
     */
    private static void finishTask(Level level) throws Exception {
        Field field = Level.class.getDeclaredField("chunkSendTasks");
        field.setAccessible(true);
        ((LongSet) field.get(level)).add(Level.chunkHash(1, 0));
        level.chunkRequestFailureCallback(1, 0);
    }

    private static Level level() throws Exception {
        Level level = mock(Level.class, CALLS_REAL_METHODS);
        LevelProvider provider = mock(LevelProvider.class);
        when(provider.getChunk(anyInt(), anyInt(), anyBoolean())).thenReturn(mock(BaseFullChunk.class));
        setField(level, Level.class, "provider", provider);
        setField(level, Level.class, "chunkSendQueue", new Long2ObjectOpenHashMap<>());
        setField(level, Level.class, "subChunkSendQueue", new Long2ObjectOpenHashMap<>());
        setField(level, Level.class, "chunkSendTasks", new LongOpenHashSet());
        doReturn(HeightRange.blockY(0, 256)).when(level).getHeightRange();
        doReturn(new ConcurrentHashMap<>()).when(level).getChunkEntities(anyInt(), anyInt());
        doNothing().when(level).addEntity(any());
        doNothing().when(level).removeEntity(any());
        doNothing().when(level).onPlayerAdd(any());
        return level;
    }

    private static void setField(Object target, Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class Session {
        private final SynapsePlayer116100 player = mock(SynapsePlayer116100.class, CALLS_REAL_METHODS);
        private final List<SubChunkPacket> rejected = new ArrayList<>();
        private Runnable onPacket = () -> {
        };

        private Session(int loaderId, Level level) throws Exception {
            Server server = mock(Server.class);
            when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
            player.level = level;
            player.transferDimension = -1;
            player.usedChunks = new Long2BooleanOpenHashMap();
            setField(player, Entity.class, "server", server);
            setField(player, Player.class, "loadQueue", new Long2IntOpenHashMap());
            setField(player, Player.class, "connected", true);
            setField(player, Player.class, "chunkComparator", new AroundPlayerChunkComparator(player));
            setField(player, SynapsePlayer116100.class, "subChunkSendQueue", new Long2ObjectOpenHashMap<>());
            setField(player, SynapsePlayer116100.class, "subChunkRequestQueue", new Long2ObjectOpenHashMap<>());
            doReturn(loaderId).when(player).getLoaderId();
            doReturn(BUDGET).when(player).getSubChunksPerTick();
            doReturn(8).when(player).getViewDistance();
            doReturn(false).when(player).isMainThreadInputEnabled();
            Method onLevelSwitch = Player.class.getDeclaredMethod("onLevelSwitch", Level.class, Level.class);
            onLevelSwitch.setAccessible(true);
            onLevelSwitch.invoke(doReturn(true).when(player), any(Level.class), any(Level.class));
            doNothing().when(player).despawnFromAll();
            doNothing().when(player).resetChunkPublisherUpdateCache();
            doAnswer(call -> new SubChunkPacket()).when(player).createSubChunkPacket();
            doAnswer(call -> {
                rejected.add(call.getArgument(0));
                onPacket.run();
                return true;
            }).when(player).dataPacket(any(DataPacket.class));
        }

        private void request(int chunkX) {
            assertTrue(player.handleSubChunkRequest(0, chunkX, 2, 0));
        }
    }
}
