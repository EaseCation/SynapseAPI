package org.itxtech.synapseapi;

import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.block.BlockID;
import cn.nukkit.entity.Entity;
import cn.nukkit.entity.data.EntityMetadata;
import cn.nukkit.event.player.PlayerToggleSneakEvent;
import cn.nukkit.level.Level;
import cn.nukkit.level.format.FullChunk;
import cn.nukkit.math.SimpleAxisAlignedBB;
import cn.nukkit.network.input.InputValidationResult;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.LoginChainData;
import org.itxtech.synapseapi.multiprotocol.protocol116220.protocol.PlayerAuthInputPacket116220;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.itxtech.synapseapi.multiprotocol.common.PlayerAuthInputFlags.START_SNEAKING;
import static org.itxtech.synapseapi.multiprotocol.common.PlayerAuthInputFlags.STOP_SNEAKING;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthInputLowCeilingSneakTest {
    private ProbePlayer player;
    private Level level;
    private PluginManager plugins;
    private long tick;

    @BeforeEach
    void setup() throws ReflectiveOperationException {
        Block.init();
        Server server = mock(Server.class);
        plugins = mock(PluginManager.class);
        when(server.getPluginManager()).thenReturn(plugins);
        level = mock(Level.class);
        doCallRealMethod().when(level).hasCollision(any());
        doCallRealMethod().when(level).hasCollision(nullable(Entity.class), any(), eq(false));
        when(level.getBlock(anyInt(), anyInt(), anyInt(), eq(false))).thenAnswer(call -> {
            int x = call.getArgument(0);
            int y = call.getArgument(1);
            int z = call.getArgument(2);
            Block block = x == 1 && y == 1 && z == 0
                    ? Block.get(BlockID.SMOOTH_STONE_SLAB, 1)
                    : Block.get(BlockID.AIR);
            block.setComponents(x, y, z);
            return block;
        });
        player = mock(ProbePlayer.class, CALLS_REAL_METHODS);
        player.configure(server, level);
        doReturn(UUID.randomUUID()).when(player).getSessionId();
        initialize(Entity.class, "dataProperties", new EntityMetadata().putLong(Entity.DATA_FLAGS, 0));
        initialize(SynapsePlayer.class, "inputValidation", InputValidationResult.ACCEPTED);
        doReturn(mock(LoginChainData.class)).when(player).getLoginChainData();
        doReturn(true).when(player).isMainThreadInputEnabled();
        doReturn(true).when(player).isServerAuthoritativeMovementEnabled();
        doReturn(true).when(player).isCurrentInputPosition();
        doReturn(true).when(player).isAcceptingInputPackets();
        doReturn(true).when(player).callPacketReceiveEvent(any());
        doReturn(true).when(player).isAlive();
        doReturn(true).when(player).isOnline();
        doReturn(false).when(player).isInsideOfWater(anyFloat());
        doReturn(false).when(player).isInsideOfWater(anyBoolean());
        doReturn(false).when(player).isServerAuthoritativeInventoryEnabled();
        doNothing().when(player).onClientTickUpdated(anyLong());
        doNothing().when(player).sendData(player);
        doReturn(true).when(player).dataPacket(any(DataPacket.class));
        player.recalculateBoundingBox(false);
    }

    @Test
    void releaseInsideKeepsCrouchUntilAFrameClearsTheCeiling() {
        frame(0.6f, START_SNEAKING);
        frame(1.3f);
        frame(1.4f, STOP_SNEAKING);
        assertPose(1.4, true);
        frame(1.8f);
        assertPose(1.8, true);
        frame(2.4f);
        assertPose(2.4, false);
        verify(plugins, times(1)).callEvent(argThat(e -> e instanceof PlayerToggleSneakEvent sneak && !sneak.isSneaking()));
    }

    @Test
    void releaseOnExitStandsAfterTheSameMovementFrame() {
        frame(0.6f, START_SNEAKING);
        frame(1.8f);
        frame(2.4f, STOP_SNEAKING);
        assertPose(2.4, false);
    }

    @Test
    void pressingSneakAgainCancelsThePendingRelease() {
        frame(0.6f, START_SNEAKING);
        frame(1.3f);
        frame(1.4f, STOP_SNEAKING);
        frame(1.5f, START_SNEAKING);
        frame(2.4f);
        assertPose(2.4, true);
    }

    @Test
    void cancelledReleaseDoesNotStandOnExit() {
        doAnswer(call -> {
            if (call.getArgument(0) instanceof PlayerToggleSneakEvent sneak && !sneak.isSneaking()) {
                sneak.setCancelled(true);
            }
            return null;
        }).when(plugins).callEvent(any());
        frame(0.6f, START_SNEAKING);
        frame(1.3f);
        frame(1.4f, STOP_SNEAKING);
        frame(2.4f);
        assertPose(2.4, true);
    }

    @Test
    void standsImmediatelyInOpenSpace() {
        frame(0.6f, START_SNEAKING);
        frame(0.6f, STOP_SNEAKING);
        assertPose(0.6, false);
    }

    private void frame(float x, int... flags) {
        PlayerAuthInputPacket116220 packet = mock(PlayerAuthInputPacket116220.class);
        when(packet.pid()).thenReturn(ProtocolInfo.PLAYER_AUTH_INPUT_PACKET);
        when(packet.getX()).thenReturn(x);
        when(packet.getY()).thenReturn(1.8f * 0.9f);
        when(packet.getZ()).thenReturn(0.5f);
        when(packet.getTick()).thenReturn(++tick);
        for (int flag : flags) {
            when(packet.hasFlag(flag)).thenReturn(true);
        }
        player.handleDataPacket(packet);
    }

    private void assertPose(double x, boolean sneaking) {
        assertEquals(x, player.x, 0.00001);
        assertEquals(sneaking, player.isSneaking());
        assertEquals(sneaking ? 1.49 : 1.8, player.getBoundingBox().getMaxY(), 0.00001);
        assertFalse(level.hasCollision(player.getBoundingBox()));
    }

    private void initialize(Class<?> declaringClass, String name, Object value) throws ReflectiveOperationException {
        Field field = declaringClass.getDeclaredField(name);
        field.setAccessible(true);
        field.set(player, value);
    }

    private static class ProbePlayer extends SynapsePlayer116 {
        private ProbePlayer() {
            super(null, null, 1L, InetSocketAddress.createUnresolved("localhost", 0));
        }

        private void configure(Server server, Level level) {
            this.server = server;
            this.level = level;
            this.connected = true;
            this.isSynapseLogin = true;
            this.spawned = true;
            this.protocol = 860;
            this.scale = 1;
            this.x = 0.6f;
            this.z = 0.5;
            this.lastX = this.x;
            this.lastZ = this.z;
            this.onGround = true;
            this.boundingBox = new SimpleAxisAlignedBB(0, 0, 0, 1, 1, 1);
            this.hasSpawned = new ConcurrentHashMap<>();
            this.chunk = mock(FullChunk.class);
            when(chunk.isGenerated()).thenReturn(true);
        }

        @Override
        protected void checkChunks() {
            // The fixture stays within a single generated chunk.
        }

        @Override
        protected void updateFallState(boolean grounded) {
            // Fall damage is outside the movement and pose boundary.
        }

        @Override
        public void addMovement(double x, double y, double z, double yaw, double pitch, double headYaw) {
            // No observing clients in this fixture.
        }
    }
}
