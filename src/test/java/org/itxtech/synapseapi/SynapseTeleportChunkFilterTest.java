package org.itxtech.synapseapi;

import cn.nukkit.Server;
import cn.nukkit.level.Level;
import cn.nukkit.math.Vector3;
import cn.nukkit.scheduler.ServerScheduler;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SynapseTeleportChunkFilterTest {

    private static ProbeSynapsePlayer createPlayer(BiPredicate<Integer, Integer> filter) {
        Server server = mock(Server.class);
        ServerScheduler scheduler = mock(ServerScheduler.class);
        Level level = mock(Level.class);
        when(server.getScheduler()).thenReturn(scheduler);

        ProbeSynapsePlayer player = mock(ProbeSynapsePlayer.class, CALLS_REAL_METHODS);
        player.configure(server, level, filter);
        doNothing().when(player).spawnToAll();
        return player;
    }

    @Test
    void teleportAtFilterBoundaryCompletesWhenAllowedChunksAreDelivered() {
        // 复现偷蛋独立 Boss 竞技场受管区块范围（cx=11..18, cz=-3..2），落点位于边界区块 (11, 0)。
        BiPredicate<Integer, Integer> arenaFilter = (cx, cz) -> cx >= 11 && cx <= 18 && cz >= -3 && cz <= 2;
        ProbeSynapsePlayer player = createPlayer(arenaFilter);
        player.setTeleportTarget(11 * 16 + 8.0, 65.0, 8.0, 4);

        assertTrue(player.orderChunks());
        assertFalse(player.isQueued(10, 0),
                "Filtered chunk outside arena boundary must not be queued");
        assertTrue(player.isQueued(11, 0),
                "Center chunk must be queued");

        player.deliverAllQueuedChunks();

        assertTrue(player.checkTeleportPosition(),
                "SynapsePlayer teleport must complete once all allowed chunks around boundary are delivered");
        assertNull(player.currentTeleportPosition());
        assertEquals(11 * 16 + 8.0, player.currentForceMovement().x);
    }

    @Test
    void teleportStillWaitsForRequiredAllowedNeighborChunk() {
        BiPredicate<Integer, Integer> arenaFilter = (cx, cz) -> cx >= 11 && cx <= 18 && cz >= -3 && cz <= 2;
        ProbeSynapsePlayer player = createPlayer(arenaFilter);
        Vector3 target = player.setTeleportTarget(11 * 16 + 8.0, 65.0, 8.0, 4);

        assertTrue(player.orderChunks());
        long missingAllowedNeighbor = Level.chunkHash(12, 0);
        assertTrue(player.isQueued(12, 0));

        player.deliverAllQueuedChunksExcept(missingAllowedNeighbor);

        assertFalse(player.checkTeleportPosition(),
                "SynapsePlayer teleport must wait until every allowed 3x3 neighbor chunk is delivered");
        assertSame(target, player.currentTeleportPosition());

        player.markChunkDelivered(missingAllowedNeighbor);
        assertTrue(player.checkTeleportPosition());
        assertNull(player.currentTeleportPosition());
    }

    @Test
    void teleportAtNegativeCoordinateNearZeroAlignsCenterChunkWithOrderChunks() {
        BiPredicate<Integer, Integer> negativeSideOnly = (cx, cz) -> cx <= -1 && cz <= -1;
        ProbeSynapsePlayer player = createPlayer(negativeSideOnly);
        player.setTeleportTarget(-0.5, 65.0, -0.5, 4);

        assertTrue(player.orderChunks());
        assertTrue(player.isQueued(-1, -1));
        assertFalse(player.isQueued(0, 0));

        player.deliverAllQueuedChunks();

        assertTrue(player.checkTeleportPosition(),
                "Negative coordinate near zero must resolve center chunk via floor rather than truncation");
        assertNull(player.currentTeleportPosition());
    }

    private static class ProbeSynapsePlayer extends SynapsePlayer {
        private BiPredicate<Integer, Integer> chunkFilter;

        private ProbeSynapsePlayer() {
            super(null, null, 0L, InetSocketAddress.createUnresolved("localhost", 0));
        }

        private void configure(Server server, Level level, BiPredicate<Integer, Integer> chunkFilter) {
            this.server = server;
            this.level = level;
            this.chunkFilter = chunkFilter;
            this.connected = true;
            this.spawned = true;
            this.allowOrderChunks = true;
            this.isLevelChange = false;
            this.teleportChunkLoaded = true;
            this.usedChunks = new Long2BooleanOpenHashMap();
            this.loadQueue = new Long2IntOpenHashMap();
        }

        private Vector3 setTeleportTarget(double x, double y, double z, int radius) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.chunkRadius = radius;
            this.teleportPosition = new Vector3(x, y, z);
            this.forceMovement = this.teleportPosition;
            return this.teleportPosition;
        }

        private boolean isQueued(int chunkX, int chunkZ) {
            return this.loadQueue.containsKey(Level.chunkHash(chunkX, chunkZ));
        }

        private Vector3 currentTeleportPosition() {
            return this.teleportPosition;
        }

        private Vector3 currentForceMovement() {
            return this.forceMovement;
        }

        private void markChunkDelivered(long index) {
            this.usedChunks.put(index, true);
        }

        private void deliverAllQueuedChunks() {
            deliverAllQueuedChunksExcept(Long.MIN_VALUE);
        }

        private void deliverAllQueuedChunksExcept(long skipIndex) {
            LongList indexes = new LongArrayList(this.loadQueue.keySet());
            for (long index : indexes) {
                if (index == skipIndex) {
                    continue;
                }
                this.usedChunks.put(index, true);
                this.loadQueue.remove(index);
            }
        }

        @Override
        protected boolean shouldSendChunk(int chunkX, int chunkZ) {
            return chunkFilter == null || chunkFilter.test(chunkX, chunkZ);
        }
    }
}
