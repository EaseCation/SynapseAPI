package org.itxtech.synapseapi;

import cn.nukkit.AdventureSettings;
import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.block.BlockID;
import cn.nukkit.data.ServerConfiguration;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.event.player.PlayerToggleCrawlEvent;
import cn.nukkit.event.player.PlayerToggleSwimEvent;
import cn.nukkit.inventory.ArmorInventory;
import cn.nukkit.inventory.PlayerInventory;
import cn.nukkit.item.Item;
import cn.nukkit.item.ItemID;
import cn.nukkit.level.Level;
import cn.nukkit.level.Position;
import cn.nukkit.level.format.generic.BaseFullChunk;
import cn.nukkit.math.Vector3;
import cn.nukkit.network.input.InputValidationResult;
import cn.nukkit.network.input.PlayerInputProcessor;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.LoginChainData;
import cn.nukkit.utils.MainLogger;
import org.itxtech.synapseapi.multiprotocol.common.PlayerAuthInputFlags;
import org.itxtech.synapseapi.multiprotocol.protocol116220.protocol.PlayerAuthInputPacket116220;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JavaSwimPoseSynchronizerTest {

    @BeforeAll
    static void initialize() {
        LegacyMovementAdmissionTest.protocols();
    }

    @Test
    void javaSprintIntoOneBlockWaterTunnelEntersSwimmingAndPreventsSuffocation() {
        try (WorldFixture f = new WorldFixture(true, true)) {
            // x=0: 2 格深水源（站立入水起游）；x=1: 1 格高含水通道，上方 y=65 为实心石头
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.setWater(1, 64, 0, 1);
            f.setSolid(1, 65, 0);
            f.setSolid(0, 63, 0);
            f.setSolid(1, 63, 0);

            f.placePlayer(0.5, 64.0, 0.5);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);

            assertTrue(f.player.isSprinting());
            assertTrue(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);
            assertEquals(0.54f, f.player.getEyeHeight(), 1.0e-4f);
            assertTrue(f.player.isInsideOfWater());
            assertFalse(f.player.isInsideOfSolid());
            assertEquals(List.of(true), f.swimToggleEvents);

            // 游入 1 格高水通道
            f.sendInput(1.5f, 64.0f, 0.5f);

            assertTrue(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);
            assertEquals(0.54f, f.player.getEyeHeight(), 1.0e-4f);
            assertTrue(f.player.isInsideOfWater());
            assertFalse(f.player.isInsideOfSolid());
        }
    }

    @Test
    void javaStoppingSprintInsideOneBlockWaterTunnelKeepsLowPoseWithoutSuffocating() {
        try (WorldFixture f = new WorldFixture(true, true)) {
            // 模拟 BuildUHC 等 allowCrawl=false 玩法：取消趴下事件，确保停跑水拆不回弹站立窒息
            f.cancelCrawl = true;
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.setWater(1, 64, 0, 1);
            f.setSolid(1, 65, 0);
            // 通道前方实心墙体（水拆目标墙，x=2）
            f.setSolid(2, 64, 0);
            f.setSolid(2, 65, 0);
            f.setSolid(0, 63, 0);
            f.setSolid(1, 63, 0);

            f.placePlayer(0.5, 64.0, 0.5);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            assertTrue(f.player.isSwimming());

            // 游入 1 格通道并贴墙、略微上浮（模拟 32 位浮点舍入与水下停跑水拆）
            f.sendInput(1.7f, 64.4f, 0.5f, PlayerAuthInputFlags.STOP_SPRINTING, PlayerAuthInputFlags.START_CRAWLING);

            assertFalse(f.player.isSprinting());
            assertFalse(f.player.isCrawling());
            assertTrue(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);
            assertEquals(0.54f, f.player.getEyeHeight(), 1.0e-4f);
            assertFalse(f.player.isInsideOfSolid());

            // 持续多帧静止挖掘均不退出低姿、不触发窒息
            f.sendInput(1.7f, 64.4f, 0.5f);
            assertTrue(f.player.isSwimming());
            assertFalse(f.player.isInsideOfSolid());
        }
    }

    @Test
    void javaLeavingTunnelAndWaterRestoresStandingHeight() {
        try (WorldFixture f = new WorldFixture(true, true)) {
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.setWater(1, 64, 0, 1);
            f.setSolid(1, 65, 0);
            f.setSolid(0, 63, 0);
            f.setSolid(1, 63, 0);
            f.setSolid(2, 63, 0);

            f.placePlayer(0.5, 64.0, 0.5);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            f.sendInput(1.5f, 64.0f, 0.5f, PlayerAuthInputFlags.STOP_SPRINTING);
            assertTrue(f.player.isSwimming());

            // 离开 1 格通道进入开阔干燥区域
            f.sendInput(2.5f, 64.0f, 0.5f);

            assertFalse(f.player.isSwimming());
            assertEquals(1.8f, f.player.getHeight(), 1.0e-4f);
            assertEquals(1.62f, f.player.getEyeHeight(), 1.0e-4f);
            assertFalse(f.player.isInsideOfSolid());
            assertEquals(List.of(true, false), f.swimToggleEvents);
        }
    }

    @Test
    void javaWaterloggedExtraLayerAndShallowFlowingTunnelStartSwimming() {
        try (WorldFixture f = new WorldFixture(true, true)) {
            // extra layer 含水方块 + 浅流水（damage=5，水面约 64.44）处于 1 格高通道
            f.setBlock(0, 64, 0, BlockID.KELP, 0);
            f.setExtraWater(0, 64, 0, 0);
            f.setWater(1, 64, 0, 5);
            f.setSolid(0, 65, 0);
            f.setSolid(1, 65, 0);
            f.setSolid(0, 63, 0);
            f.setSolid(1, 63, 0);

            f.placePlayer(0.5, 64.0, 0.5);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            assertTrue(f.player.isSwimming());
            assertFalse(f.player.isInsideOfSolid());

            // 进入更浅流水的 1 格通道并停跑，仍保持低姿不窒息
            f.sendInput(1.5f, 64.0f, 0.5f, PlayerAuthInputFlags.STOP_SPRINTING);
            assertTrue(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);
            assertFalse(f.player.isInsideOfSolid());
        }
    }

    @Test
    void javaHandsOffLowPoseWhenCrawlingIsAllowed() {
        try (WorldFixture f = new WorldFixture(true, true)) {
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.setWater(1, 64, 0, 1);
            f.setSolid(1, 65, 0);

            f.placePlayer(0.5, 64.0, 0.5);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            assertTrue(f.player.isSwimming());

            // 允许爬行且收到 START_CRAWLING 时，停跑可退出 swimming 并由 crawling 维持 0.6f 高度
            f.sendInput(1.5f, 64.0f, 0.5f, PlayerAuthInputFlags.STOP_SPRINTING, PlayerAuthInputFlags.START_CRAWLING);
            assertTrue(f.player.isCrawling());
            assertFalse(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);
            assertFalse(f.player.isInsideOfSolid());
        }
    }

    @Test
    void javaDoesNotOverrideExternallySetSwimmingAndExitsOnSpectatorOrFlight() {
        try (WorldFixture f = new WorldFixture(true, true)) {
            f.setSolid(0, 63, 0);
            f.placePlayer(0.5, 64.0, 0.5);

            // 外部插件主动开启空中游泳（无水），同步器不得将其清除
            f.player.setSwimming(true);
            f.sendInput(0.5f, 64.0f, 0.5f);
            assertTrue(f.player.isSwimming());
            assertTrue(f.swimToggleEvents.isEmpty());

            // 恢复后通过入水疾跑开启 Java 推导泳姿，再切换旁观/飞行应退出泳姿
            f.player.setSwimming(false);
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            assertTrue(f.player.isSwimming());

            doReturn(true).when(f.player).isSpectator();
            f.sendInput(0.5f, 64.0f, 0.5f);
            assertFalse(f.player.isSwimming());
            assertEquals(1.8f, f.player.getHeight(), 1.0e-4f);
        }
    }

    @Test
    void legacyProcessMovementPathAlsoSynchronizesJavaSwimPose() {
        try (WorldFixture f = new WorldFixture(true, false)) {
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.setWater(1, 64, 0, 1);
            f.setSolid(1, 65, 0);

            f.placePlayer(0.5, 64.0, 0.5);
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            f.player.processMovement(1);
            assertTrue(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);

            f.sendInput(1.5f, 64.0f, 0.5f, PlayerAuthInputFlags.STOP_SPRINTING);
            f.player.processMovement(1);
            assertTrue(f.player.isSwimming());
            assertFalse(f.player.isInsideOfSolid());
        }
    }

    @Test
    void bedrockClientKeepsOriginalExplicitSwimPathWithoutAutoDerivation() {
        try (WorldFixture f = new WorldFixture(false, true)) {
            f.setWater(0, 64, 0, 0);
            f.setWater(0, 65, 0, 0);
            f.placePlayer(0.5, 64.0, 0.5);

            // 基岩端仅发疾跑、未发 START_SWIMMING 时不应被自动切换泳姿
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SPRINTING);
            assertFalse(f.player.isSwimming());
            assertTrue(f.swimToggleEvents.isEmpty());

            // 基岩端显式发送 START_SWIMMING / STOP_SWIMMING 保持原行为
            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.START_SWIMMING);
            assertTrue(f.player.isSwimming());
            assertEquals(0.6f, f.player.getHeight(), 1.0e-4f);

            f.sendInput(0.5f, 64.0f, 0.5f, PlayerAuthInputFlags.STOP_SWIMMING);
            assertFalse(f.player.isSwimming());
            assertEquals(1.8f, f.player.getHeight(), 1.0e-4f);
            assertEquals(List.of(true, false), f.swimToggleEvents);
        }
    }

    private static final class WorldFixture implements AutoCloseable {
        final MockedStatic<Server> global = mockStatic(Server.class);
        final Server server = mock(Server.class);
        final Level level = mock(Level.class);
        final PluginManager plugins = mock(PluginManager.class);
        final PlayerInputProcessor processor = mock(PlayerInputProcessor.class);
        final PlayerInventory inventory = mock(PlayerInventory.class);
        final LoginChainData loginChainData = mock(LoginChainData.class);
        final SynapseEntry synapseEntry = mock(SynapseEntry.class);
        final BaseFullChunk chunk = mock(BaseFullChunk.class);
        final Probe player;
        final Map<Long, Block> layer0 = new HashMap<>();
        final Map<Long, Block> layer1 = new HashMap<>();
        final List<Boolean> swimToggleEvents = new ArrayList<>();
        boolean cancelCrawl;
        long tick;

        WorldFixture(boolean javaClient, boolean mainThreadInput) {
            when(server.getConfiguration()).thenReturn(mock(ServerConfiguration.class));
            when(server.getDefaultLevel()).thenReturn(level);
            when(server.getPluginManager()).thenReturn(plugins);
            when(server.getLogger()).thenReturn(mock(MainLogger.class));
            when(server.isPrimaryThread()).thenReturn(true);
            when(server.getPlayerInputProcessor()).thenReturn(processor);
            global.when(Server::getInstance).thenReturn(server);

            when(chunk.isGenerated()).thenReturn(true);
            cn.nukkit.level.HeightRange heightRange = mock(cn.nukkit.level.HeightRange.class);
            when(heightRange.getMinY()).thenReturn(-64);
            when(heightRange.getMaxY()).thenReturn(320);
            when(level.getHeightRange()).thenReturn(heightRange);
            when(level.getChunk(anyInt(), anyInt(), anyBoolean())).thenReturn(chunk);
            when(level.getBlock(anyInt(), anyInt(), anyInt())).thenAnswer(c ->
                    blockAt(0, c.getArgument(0), c.getArgument(1), c.getArgument(2)));
            when(level.getBlock(anyInt(), anyInt(), anyInt(), anyBoolean())).thenAnswer(c ->
                    blockAt(0, c.getArgument(0), c.getArgument(1), c.getArgument(2)));
            when(level.getBlock(anyInt(), anyInt(), anyInt(), anyInt(), anyBoolean())).thenAnswer(c ->
                    blockAt(c.getArgument(0), c.getArgument(1), c.getArgument(2), c.getArgument(3)));
            when(level.getExtraBlock(anyInt(), anyInt(), anyInt(), anyBoolean())).thenAnswer(c ->
                    blockAt(1, c.getArgument(0), c.getArgument(1), c.getArgument(2)));
            when(level.getExtraBlock(any(Vector3.class))).thenAnswer(c -> {
                Vector3 v = c.getArgument(0);
                return blockAt(1, v.getFloorX(), v.getFloorY(), v.getFloorZ());
            });
            when(level.getCollisionCubes(any(), any(), anyBoolean())).thenReturn(new cn.nukkit.math.AxisAlignedBB[0]);
            when(level.getCollisionBlocks(any())).thenReturn(new Block[0]);
            when(level.getCollisionBlocks(any(), anyBoolean())).thenReturn(new Block[0]);
            when(level.getNearbyEntities(any(), any())).thenReturn(new Entity[0]);

            when(loginChainData.getCurrentInputMode()).thenReturn(PlayerAuthInputPacket116220.INPUT_MODE_MOUSE_KEYBOARD);
            when(loginChainData.getViaProxyAuthToken()).thenReturn(javaClient ? "viaproxy-test-token" : null);
            when(synapseEntry.isMainThreadInputEnabled()).thenReturn(mainThreadInput);

            when(processor.validateReceivedPacket(any(), any(), anyBoolean())).thenReturn(InputValidationResult.ACCEPTED);
            doAnswer(call -> {
                Object event = call.getArgument(0);
                if (event instanceof PlayerToggleSwimEvent e) {
                    swimToggleEvents.add(e.isSwimming());
                } else if (event instanceof PlayerToggleCrawlEvent e && cancelCrawl && e.isCrawling()) {
                    e.setCancelled(true);
                }
                return null;
            }).when(plugins).callEvent(any());

            try {
                this.player = spy(new Probe(synapseEntry));
            } catch (RuntimeException | Error error) {
                global.close();
                throw error;
            }
            this.player.configure(server, level, chunk, inventory, loginChainData);
            doReturn(UUID.randomUUID()).when(player).getSessionId();
            doReturn(mock(cn.nukkit.PlayerFood.class)).when(player).getFoodData();
            doReturn(mainThreadInput).when(player).isMainThreadInputEnabled();
            doReturn(true).when(player).isInitialized();
            doReturn(true).when(player).isOnline();
            doReturn(true).when(player).isAcceptingInputPackets();
            doReturn(true).when(player).isCurrentInputPosition();
            doReturn(true).when(player).isServerAuthoritativeMovementEnabled();
            doReturn(false).when(player).isServerAuthoritativeInventoryEnabled();
            doReturn(false).when(player).isSpectator();
            doReturn(false).when(player).isObserverRawBroadcastEnabled();
            doReturn(new AdventureSettings(player)).when(player).getAdventureSettings();
            doNothing().when(player).sendData(any(Player[].class), any(EntityMetadata.class));
            doNothing().when(player).sendData(any(Player.class));
            doNothing().when(player).addMovement(anyDouble(), anyDouble(), anyDouble(), anyDouble(), anyDouble(), anyDouble());
            doNothing().when(player).sendPosition(any(), anyDouble(), anyDouble(), anyInt());
            doReturn(true).when(player).dataPacket(any());
        }

        void placePlayer(double x, double y, double z) {
            player.x = x;
            player.y = y;
            player.z = z;
            player.recalculateBoundingBox(false);
        }

        void setSolid(int x, int y, int z) {
            setBlock(x, y, z, BlockID.STONE, 0);
        }

        void setWater(int x, int y, int z, int damage) {
            setBlock(x, y, z, BlockID.WATER, damage);
        }

        void setExtraWater(int x, int y, int z, int damage) {
            Block water = Block.get(BlockID.WATER, damage, new Position(x, y, z, level));
            layer1.put(key(x, y, z), water);
        }

        void setBlock(int x, int y, int z, int id, int damage) {
            Block block = Block.get(id, damage, new Position(x, y, z, level));
            layer0.put(key(x, y, z), block);
        }

        Block blockAt(int layer, int x, int y, int z) {
            Map<Long, Block> map = layer == 1 ? layer1 : layer0;
            Block block = map.get(key(x, y, z));
            return block != null ? block : Block.get(BlockID.AIR, 0, new Position(x, y, z, level));
        }

        void sendInput(float x, float feetY, float z, int... flags) {
            PlayerAuthInputPacket116220 packet = mock(PlayerAuthInputPacket116220.class);
            when(packet.pid()).thenReturn(ProtocolInfo.PLAYER_AUTH_INPUT_PACKET);
            when(packet.getTick()).thenReturn(++tick);
            when(packet.getInputMode()).thenReturn(PlayerAuthInputPacket116220.INPUT_MODE_MOUSE_KEYBOARD);
            when(packet.getX()).thenReturn(x);
            when(packet.getY()).thenReturn(feetY + 1.62f);
            when(packet.getZ()).thenReturn(z);
            BitSet bitSet = new BitSet();
            for (int flag : flags) {
                bitSet.set(flag);
                when(packet.hasFlag(flag)).thenReturn(true);
            }
            when(packet.getInputFlags()).thenReturn(bitSet);
            player.handleDataPacket(packet);
        }

        private static long key(int x, int y, int z) {
            return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
        }

        @Override
        public void close() {
            global.close();
        }
    }

    static class Probe extends SynapsePlayer116100 {
        Probe(SynapseEntry synapseEntry) {
            super(null, synapseEntry, 1L, new InetSocketAddress("127.0.0.1", 19132));
        }

        void configure(Server server, Level level, BaseFullChunk chunk, PlayerInventory inventory, LoginChainData loginChainData) {
            this.server = server;
            this.level = level;
            this.chunk = chunk;
            this.inventory = inventory;
            this.armorInventory = mock(ArmorInventory.class);
            when(this.armorInventory.getBoots()).thenReturn(Item.get(ItemID.AIR));
            this.loginChainData = loginChainData;
            this.spawned = true;
            this.connected = true;
            this.loggedIn = true;
            this.isSynapseLogin = true;
            this.protocol = 975;
            this.health = 20;
            this.scale = 1.0f;
            this.boundingBox = new cn.nukkit.math.SimpleAxisAlignedBB(0, 0, 0, 0, 0, 0);
        }
    }
}
