package org.itxtech.synapseapi;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.network.Compressor;
import cn.nukkit.block.Block;
import cn.nukkit.block.BlockAir;
import cn.nukkit.block.BlockSlabSmoothStone;
import cn.nukkit.block.BlockStone;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.event.player.PlayerMoveEvent;
import cn.nukkit.event.player.PlayerToggleCrawlEvent;
import cn.nukkit.level.Level;
import cn.nukkit.level.HeightRange;
import cn.nukkit.level.format.FullChunk;
import cn.nukkit.math.SimpleAxisAlignedBB;
import cn.nukkit.network.input.InputValidationResult;
import cn.nukkit.network.input.ServerInputDispatcher;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.PlayerActionPacket;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.LoginChainData;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;
import org.itxtech.synapseapi.multiprotocol.protocol116100ne.protocol.MovePlayerPacket116100NE;
import org.itxtech.synapseapi.multiprotocol.protocol116220.protocol.PlayerAuthInputPacket116220;
import org.itxtech.synapseapi.multiprotocol.protocol119.protocol.PlayerActionPacket119;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.BitSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.itxtech.synapseapi.multiprotocol.common.PlayerAuthInputFlags.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CrawlStopClearanceTest {
    @Test
    void authInputKeepsMovingUnderOneBlockAndFinishesOnLaterFrame() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.frame(1.4f, STOP_CRAWLING);
        f.assertPose(1.4, true, 0.6);
        f.frame(1.8f, STOP_CRAWLING);
        f.assertPose(1.8, true, 0.6);
        f.frame(2.4f);
        f.assertPose(2.4, false, 1.8);
        f.assertStopEvents(1);
    }

    @Test
    void authInputCanStandOnTheSameFrameThatExits() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.frame(2.4f, STOP_CRAWLING);
        f.assertPose(2.4, false, 1.8);
        f.assertStopEvents(1);
    }

    @Test
    void heldSneakStillBlocksInOneBlockButFitsUnderATopSlab() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.frame(1.5f, START_SNEAKING, STOP_CRAWLING);
        f.assertPose(1.5, true, 0.6);
        f.frame(2.4f);
        f.assertPose(2.4, false, 1.49);
        assertTrue(f.player.isSneaking());

        Fixture slab = new Fixture(true, 1.5, 1);
        slab.enter();
        slab.frame(1.5f, START_SNEAKING, STOP_CRAWLING);
        slab.assertPose(1.5, false, 1.49);
    }

    @Test
    void checksScaledHeightAndExitsImmediatelyWithClearance() throws Exception {
        Fixture f = new Fixture(true, 1, 0.5f);
        f.enter();
        f.frame(1.4f, STOP_CRAWLING);
        f.assertPose(1.4, false, 0.9);

        Fixture open = new Fixture(true, 1, 1);
        open.frame(0.5f, START_CRAWLING);
        open.frame(0.5f, STOP_CRAWLING);
        open.assertPose(0.5, false, 1.8);
    }

    @Test
    void anotherStartWithdrawsTheDeferredStop() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.frame(1.4f, STOP_CRAWLING);
        f.frame(1.5f, START_CRAWLING);
        f.frame(2.4f);
        f.assertPose(2.4, true, 0.6);
        f.assertStopEvents(1);
    }

    @Test
    void cancelledStopDoesNotStandWhenThePlayerExits() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.cancelStop = true;
        f.frame(1.4f, STOP_CRAWLING);
        f.frame(2.4f);
        f.assertPose(2.4, true, 0.6);
        f.assertStopEvents(1);
    }

    @Test
    void cancelledMovementCannotStandAtTheRejectedDestination() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.cancelMove = true;
        f.frame(2.4f, STOP_CRAWLING);
        f.assertPose(1.3, true, 0.6);
        assertNotNull(f.player.correction());
        f.cancelMove = false;
        f.frame(1.4f);
        f.frame(2.4f);
        f.assertPose(2.4, false, 1.8);
        f.assertStopEvents(1);
    }

    @Test
    void staleStopDoesNotFollowAChangedMovementEpoch() throws Exception {
        Fixture f = new Fixture(true, 1, 1);
        f.enter();
        f.frame(1.4f, STOP_CRAWLING);
        assertTrue(f.player.applyInputCorrection(f.player.getLocation(), true));
        f.frame(2.4f);
        f.assertPose(2.4, true, 0.6);
    }

    @Test
    void legacyPlayerActionDefersUntilThePeriodicPositionCommit() throws Exception {
        Fixture f = new Fixture(false, 1, 1);
        f.action(PlayerActionPacket.ACTION_START_CRAWLING);
        f.legacyMove(1.3f);
        f.action(PlayerActionPacket.ACTION_STOP_CRAWLING);
        f.assertPose(1.3, true, 0.6);
        f.legacyMove(1.8f);
        f.assertPose(1.8, true, 0.6);
        f.legacyMove(2.4f);
        f.assertPose(2.4, false, 1.8);
        f.assertStopEvents(1);
    }

    private static final class Fixture {
        final ProbePlayer player;
        final Level level = mock(Level.class);
        final PluginManager plugins = mock(PluginManager.class);
        long tick;
        int stopEvents;
        boolean cancelStop;
        boolean cancelMove;

        Fixture(boolean authority, double clearance, float scale) throws Exception {
            Server server = mock(Server.class);
            when(server.getPluginManager()).thenReturn(plugins);
            when(server.isPrimaryThread()).thenReturn(true);
            if (authority) {
                when(server.getInputDispatcher()).thenReturn(new ServerInputDispatcher(Thread.currentThread(),
                        16, 1024, 16, 1024, failure -> fail(failure)));
            } else {
                initializeProtocol(server);
            }
            doAnswer(call -> {
                if (call.getArgument(0) instanceof PlayerToggleCrawlEvent event && !event.isCrawling()) {
                    stopEvents++;
                    event.setCancelled(cancelStop);
                }
                if (cancelMove && call.getArgument(0) instanceof PlayerMoveEvent event) {
                    event.setCancelled(true);
                }
                return null;
            }).when(plugins).callEvent(any());
            doCallRealMethod().when(level).hasCollision(any());
            doCallRealMethod().when(level).hasCollision(nullable(Entity.class), any(), eq(false));
            Block ceiling;
            if (clearance == 1) {
                ceiling = block(BlockStone.class);
            } else {
                BlockSlabSmoothStone slab = block(BlockSlabSmoothStone.class);
                slab.setTopSlot(true);
                ceiling = slab;
            }
            ceiling.setComponents(1, 1, 0);
            Block air = block(BlockAir.class);
            when(level.getBlock(anyInt(), anyInt(), anyInt(), eq(false))).thenAnswer(call ->
                    call.<Integer>getArgument(0) == 1 && call.<Integer>getArgument(1) == 1
                            && call.<Integer>getArgument(2) == 0 ? ceiling : air);

            player = mock(ProbePlayer.class, CALLS_REAL_METHODS);
            player.configure(server, level, scale);
            set(Entity.class, player, "dataProperties", new EntityMetadata().putLong(Entity.DATA_FLAGS, 0));
            set(SynapsePlayer.class, player, "inputValidation", InputValidationResult.ACCEPTED);
            set(SynapsePlayer.class, player, "inputSession", new ServerInputDispatcher.Session(UUID.randomUUID()));
            doReturn(UUID.randomUUID()).when(player).getSessionId();
            doReturn(mock(LoginChainData.class)).when(player).getLoginChainData();
            doReturn(authority).when(player).isMainThreadInputEnabled();
            doReturn(authority).when(player).isServerAuthoritativeMovementEnabled();
            doReturn(false).when(player).isServerAuthoritativeInventoryEnabled();
            doReturn(true).when(player).isInitialized();
            doReturn(true).when(player).callPacketReceiveEvent(any());
            doReturn(false).when(player).isFoodEnabled();
            when(level.getDifficulty()).thenReturn(1);
            when(level.getHeightRange()).thenReturn(mock(HeightRange.class));
            doReturn(true).when(player).isAlive();
            doReturn(true).when(player).isOnline();
            doReturn(false).when(player).isInsideOfWater(anyFloat());
            doReturn(false).when(player).isInsideOfWater(anyBoolean());
            doNothing().when(player).onClientTickUpdated(anyLong());
            doNothing().when(player).sendData(player);
            doReturn(true).when(player).dataPacket(any(DataPacket.class));
            player.recalculateBoundingBox(false);
        }

        void enter() {
            frame(0.5f, START_CRAWLING);
            frame(1.3f);
            assertPose(1.3, true, player.getScale() * 0.6);
        }

        void frame(float x, int... flags) {
            PlayerAuthInputPacket116220 packet = new PlayerAuthInputPacket116220();
            packet.x = x;
            packet.y = 1.8f * 0.9f;
            packet.z = 0.5f;
            packet.tick = ++tick;
            packet.inputFlags = new BitSet();
            for (int flag : flags) {
                packet.inputFlags.set(flag);
            }
            player.handleDataPacket(packet);
        }

        void action(int action) {
            PlayerActionPacket119 packet = new PlayerActionPacket119();
            packet.action = action;
            player.handleDataPacket(packet);
        }

        void legacyMove(float x) {
            MovePlayerPacket116100NE packet = new MovePlayerPacket116100NE();
            packet.x = x;
            packet.y = 1.8f * 0.9f;
            packet.z = 0.5f;
            player.handleDataPacket(packet);
            player.processMovement(1);
        }

        void assertPose(double x, boolean crawling, double height) {
            assertEquals(x, player.x, 0.00001);
            assertEquals(crawling, player.isCrawling());
            assertEquals(height, player.getBoundingBox().getMaxY() - player.getBoundingBox().getMinY(), 0.00001);
            assertFalse(level.hasCollision(player.getBoundingBox()));
        }

        void assertStopEvents(int expected) {
            assertEquals(expected, stopEvents);
        }
    }

    private static void initializeProtocol(Server server) throws Exception {
        // 协议枚举初始化读取全局压缩配置；测试不启动完整服务器。
        Field field = Server.class.getDeclaredField("instance");
        field.setAccessible(true);
        Object previous = field.get(null);
        when(server.getCompressor()).thenReturn(Compressor.SNAPPY);
        try {
            field.set(null, server);
            AbstractProtocol.PROTOCOL_119.getProtocolStart();
        } finally {
            field.set(null, previous);
        }
    }

    private static <T extends Block> T block(Class<T> type) throws Exception {
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private static void set(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static class ProbePlayer extends SynapsePlayer116100 {
        ProbePlayer() {
            super(null, null, 1L, InetSocketAddress.createUnresolved("localhost", 0));
        }

        void configure(Server server, Level level, float scale) {
            this.server = server;
            this.level = level;
            this.connected = true;
            this.firstMove = false;
            this.isSynapseLogin = true;
            this.spawned = true;
            this.protocol = 860;
            this.scale = scale;
            this.x = 0.5;
            this.z = 0.5;
            this.lastX = this.x;
            this.lastZ = this.z;
            this.onGround = true;
            this.boundingBox = new SimpleAxisAlignedBB(0, 0, 0, 1, 1, 1);
            this.hasSpawned = new ConcurrentHashMap<>();
            this.chunk = mock(FullChunk.class);
            when(chunk.isGenerated()).thenReturn(true);
        }

        Object correction() {
            return this.forceMovement;
        }

        @Override
        protected void checkChunks() {
            // 用例只使用同一个已生成区块。
        }

        @Override
        protected void updateFallState(boolean grounded) {
            // 测试只检查同一地面的碰撞箱与水平位移。
        }

        @Override
        public void addMovement(double x, double y, double z, double yaw, double pitch, double headYaw) {
            // 测试场景没有旁观者。
        }
    }
}
