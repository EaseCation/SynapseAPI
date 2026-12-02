package org.itxtech.synapseapi;

import cn.nukkit.Player;
import cn.nukkit.entity.Entity;
import cn.nukkit.lang.TextContainer;
import cn.nukkit.level.Level;
import cn.nukkit.level.Position;
import cn.nukkit.level.format.generic.ChunkBlobCache;
import cn.nukkit.level.format.generic.ChunkCachedData;
import cn.nukkit.level.util.AroundChunkComparator;
import cn.nukkit.network.SourceInterface;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.LevelChunkPacket;
import cn.nukkit.network.protocol.ProtocolInfo;
import com.google.gson.JsonElement;
import com.nukkitx.network.raknet.RakNetReliability;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;
import org.itxtech.synapseapi.multiprotocol.protocol112.protocol.ClientCacheBlobStatusPacket112;
import org.itxtech.synapseapi.multiprotocol.protocol112.protocol.ClientCacheMissResponsePacket112;
import org.itxtech.synapseapi.multiprotocol.protocol112.protocol.ClientCacheStatusPacket112;
import org.itxtech.synapseapi.multiprotocol.protocol112.protocol.StartGamePacket112;
import org.itxtech.synapseapi.multiprotocol.utils.BiomeDefinitions;
import org.itxtech.synapseapi.network.protocol.spp.PlayerLoginPacket;
import org.itxtech.synapseapi.utils.BlobTrack;

import javax.annotation.Nullable;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.itxtech.synapseapi.SynapseSharedConstants.*;

public class SynapsePlayer112 extends SynapsePlayer19 {

	protected static final int CLIENT_CACHE_TRACK_MAX_SIZE = 16384;
	protected static final int CLIENT_RECENT_BLOB_CACHE_MAX_SIZE = 4096;

	public Long2ObjectMap<BlobTrack> clientCacheTrack = null; // 为 null 表示客户端未支持
	private final Object clientCacheLock = new Object();
	private Long2ObjectLinkedOpenHashMap<byte[]> recentClientBlobs = null;
	protected int clientChunkLoadCount = 0;
	protected boolean sendQueuedChunk = true;
	protected long teleportChunkBlobHash;

	public SynapsePlayer112(SourceInterface interfaz, SynapseEntry synapseEntry, Long clientID, InetSocketAddress socketAddress) {
		super(interfaz, synapseEntry, clientID, socketAddress);
		// this.levelChangeLoadScreen = false;
	}

	@Override
	public void handleLoginPacket(PlayerLoginPacket packet) {
		super.handleLoginPacket(packet);
		// 跨服时立即进入 completeLoginSequence 并开始发块，不等待客户端对 LOGIN_SUCCESS 的 RTT 回复；
		// 依赖上一服透传的 blob_cache 状态提前初始化（initClientBlobCache 幂等，后续收到 ClientCacheStatusPacket 无副作用）。
		if (this.isSynapseLogin && !this.isFirstTimeLogin && !this.closed && packet.extra != null) {
			JsonElement blobCache = packet.extra.get("blob_cache");
			if (blobCache != null && blobCache.isJsonPrimitive() && blobCache.getAsBoolean()) {
				this.initClientBlobCache();
			}
		}
	}

	@Override
	protected DataPacket generateStartGamePacket(Position spawnPosition) {
		StartGamePacket112 startGamePacket = new StartGamePacket112();
		startGamePacket.netease = this.isNetEaseClient();
		startGamePacket.entityUniqueId = SYNAPSE_PLAYER_ENTITY_ID;
		startGamePacket.entityRuntimeId = SYNAPSE_PLAYER_ENTITY_ID;
		startGamePacket.playerGamemode = getClientFriendlyGamemode(this.gamemode);
		startGamePacket.x = (float) this.x;
		startGamePacket.y = (float) this.y;
		startGamePacket.z = (float) this.z;
		startGamePacket.yaw = (float) this.yaw;
		startGamePacket.pitch = (float) this.pitch;
		startGamePacket.seed = -1;
		startGamePacket.dimension = (byte) (this.level.getDimension().getId() & 0xff);
		startGamePacket.worldGamemode = getClientFriendlyGamemode(this.gamemode);
		startGamePacket.difficulty = this.level.getDifficulty();
		startGamePacket.spawnX = (int) spawnPosition.x;
		startGamePacket.spawnY = (int) spawnPosition.y;
		startGamePacket.spawnZ = (int) spawnPosition.z;
		startGamePacket.hasAchievementsDisabled = true;
		startGamePacket.dayCycleStopTime = -1;
		startGamePacket.eduMode = false;
		startGamePacket.rainLevel = 0;
		startGamePacket.lightningLevel = 0;
		startGamePacket.commandsEnabled = this.isEnableClientCommand();
		startGamePacket.levelId = "";
		startGamePacket.worldName = this.getServer().getNetwork().getName();
		startGamePacket.generator = 1; // 0 old, 1 infinite, 2 flat
		startGamePacket.gameRules = getSupportedRules();
		startGamePacket.isTexturePacksRequired = server.getForceResources();
		startGamePacket.enchantmentSeed = ThreadLocalRandom.current().nextInt();
		return startGamePacket;
	}

	@Override
	protected void sendBiomeDefinitionList() {
		DataPacket pk = BiomeDefinitions.getPacket(AbstractProtocol.fromRealProtocol(this.getProtocol()), isNetEaseClient());
		if (pk == null) {
			return;
		}
		this.dataPacket(pk);
	}

	/**
	 * Returns a client-friendly gamemode of the specified real gamemode This
	 * function takes care of handling gamemodes known to MCPE (as of 1.1.0.3, that
	 * includes Survival, Creative and Adventure)
	 * <p>
	 * TODO: remove this when Spectator Mode gets added properly to MCPE
	 */
	private static int getClientFriendlyGamemode(int gamemode) {
		gamemode &= 0x03;
		if (gamemode == Player.SPECTATOR) {
			return Player.CREATIVE;
		}
		return gamemode;
	}

    protected LevelChunkPacket createLevelChunkPacket() {
        return new LevelChunkPacket();
    }

	@Override
	public void sendChunk(int dimension, int x, int z, int subChunkCount, ChunkCachedData cachedData, DataPacket packet) {
		@Nullable ChunkSendContext chunkContext = this.captureChunkSendContext();
		if (!this.isBlobCacheAvailable() || this.isBlobCacheDisabled()) {
			super.sendChunk(dimension, x, z, subChunkCount, cachedData, packet);
		} else {
			if (!this.connected) {
				return;
			}
			this.noticeChunkPublisherUpdate();
			if (chunkContext != null && !chunkContext.isCurrent(this)) return;
			long chunkHash = Level.chunkHash(x, z);

			ChunkBlobCache blobCache = cachedData.getBlobCache();
			long[] blobIds = blobCache.getBlobIdsLegacy();
			Long2ObjectMap<byte[]> blobs = blobCache.getBlobsLegacy();

			this.usedChunks.put(chunkHash, true);
			this.chunkLoadCount++;

			ObjectIterator<Long2ObjectMap.Entry<byte[]>> iter = Long2ObjectMaps.fastIterator(blobs);
			while (iter.hasNext()) {
				Long2ObjectMap.Entry<? extends byte[]> entry = iter.next();
				this.trackClientCacheBlob(entry.getLongKey(), entry.getValue());
			}

			LevelChunkPacket pk = createLevelChunkPacket();
			pk.chunkX = x;
			pk.chunkZ = z;
            pk.dimension = dimension;
			pk.subChunkCount = subChunkCount;
			pk.cacheEnabled = true;
			pk.blobIds = blobIds;
			pk.data = blobCache.getFullChunkPayload();
			pk.setReliability(RakNetReliability.RELIABLE_ORDERED);
			this.dataPacket(pk);
			if (chunkContext != null && !chunkContext.isCurrent(this)) return;

			this.sendQueuedChunk = false;

			if (!this.spawnChunkBlockEntities(x, z, chunkContext)) return;

			if (this.spawned) {
				for (Entity entity : this.level.getChunkEntities(x, z).values()) {
					if (this != entity && !entity.closed && entity.isAlive() && entity.isWithinEntityViewDistance(this)) {
						entity.spawnTo(this);
						if (chunkContext != null && !chunkContext.isCurrent(this)) return;
					}
				}
			}

			if (chunkHash == this.teleportChunkIndex) {
				if (blobIds.length > 1) {
					this.teleportChunkBlobHash = blobIds[0];
					//this.teleportChunkLoaded = false;
				} else {
					this.teleportChunkLoaded = true;
				}
			}
		}
	}

	@Override
	public void sendChunk(int dimension, int x, int z, int subChunkCount, ChunkCachedData cachedData, byte[] payload, byte[] subModePayload) {
		@Nullable ChunkSendContext chunkContext = this.captureChunkSendContext();
		if (!this.connected) {
			return;
		}
		this.noticeChunkPublisherUpdate();
		if (chunkContext != null && !chunkContext.isCurrent(this)) return;
		long chunkHash = Level.chunkHash(x, z);

		this.usedChunks.put(chunkHash, true);
		this.chunkLoadCount++;

		LevelChunkPacket pk = createLevelChunkPacket();

		boolean centerChunk = this.getChunkX() == x && this.getChunkZ() == z;
		if (centerChunk) {
			this.teleportChunkLoaded = true;
		}

		if (this.isBlobCacheAvailable() && (!centerChunk || !CENTER_CHUNK_WITHOUT_CACHE) && !this.isBlobCacheDisabled()) {
			ChunkBlobCache blobCache = cachedData.getBlobCache();
			long[] blobIds = blobCache.getBlobIdsLegacy();
			Long2ObjectMap<byte[]> blobs = blobCache.getBlobsLegacy();

			ObjectIterator<Long2ObjectMap.Entry<byte[]>> iter = Long2ObjectMaps.fastIterator(blobs);
			while (iter.hasNext()) {
				Long2ObjectMap.Entry<? extends byte[]> entry = iter.next();
				this.trackClientCacheBlob(entry.getLongKey(), entry.getValue());
			}

			pk.chunkX = x;
			pk.chunkZ = z;
            pk.dimension = dimension;
			pk.subChunkCount = subChunkCount;
			pk.cacheEnabled = true;
			pk.blobIds = blobIds;
			pk.data = blobCache.getFullChunkPayload();
			pk.setReliability(RakNetReliability.RELIABLE_ORDERED);

			this.sendQueuedChunk = false;

			if (chunkHash == this.teleportChunkIndex) {
				if (blobIds.length > 1) {
					this.teleportChunkBlobHash = blobIds[0];
					//this.teleportChunkLoaded = false;
				} else {
					this.teleportChunkLoaded = true;
				}
			}
		} else {
			pk.chunkX = x;
			pk.chunkZ = z;
            pk.dimension = dimension;
			pk.subChunkCount = subChunkCount;
			pk.data = payload;
			pk.setReliability(RakNetReliability.RELIABLE_ORDERED);
		}

		this.dataPacket(pk);
		if (chunkContext != null && !chunkContext.isCurrent(this)) return;

		if (!this.spawnChunkBlockEntities(x, z, chunkContext)) return;

		if (this.spawned) {
			for (Entity entity : this.level.getChunkEntities(x, z).values()) {
				if (this != entity && !entity.closed && entity.isAlive() && entity.isWithinEntityViewDistance(this)) {
					entity.spawnTo(this);
					if (chunkContext != null && !chunkContext.isCurrent(this)) return;
				}
			}
		}
	}

	@Override
	protected void forceSendEmptyChunks(int chunkRadius, int centerChunkX, int centerChunkZ, int dimension) {
        List<LevelChunkPacket> pkList = new ObjectArrayList<>();
        for (int x = -chunkRadius; x < chunkRadius; x++) {
			for (int z = -chunkRadius; z < chunkRadius; z++) {
                noticeChunkPublisherUpdate();

				LevelChunkPacket chunk = createLevelChunkPacket();
				chunk.chunkX = centerChunkX + x;
				chunk.chunkZ = centerChunkZ + z;
                chunk.dimension = dimension;
				chunk.data = new byte[0];
                pkList.add(chunk);

				if (this.teleportChunkIndex == Level.chunkHash(x, z)) {
					this.teleportChunkLoaded = true;
				}
			}
		}
        pkList.sort(AroundChunkComparator.create(centerChunkX, centerChunkZ));
        pkList.forEach(this::dataPacket);
	}

	private Object getClientCacheLock() {
		return this.clientCacheLock != null ? this.clientCacheLock : this;
	}

	protected void initClientBlobCache() {
		if (!USE_CLIENT_BLOB_CACHE) {
			return;
		}
		boolean initialized = false;
		synchronized (this.getClientCacheLock()) {
			if (this.clientCacheTrack == null) {
				this.clientCacheTrack = new Long2ObjectLinkedOpenHashMap<BlobTrack>() {
					@Override
					public BlobTrack put(long hash, BlobTrack track) {
						BlobTrack oldValue = super.put(hash, track);
						if (oldValue != null) {
							track.retain(oldValue.refCnt());
						}
						return oldValue;
					}

					@Override
					public BlobTrack putAndMoveToLast(long hash, BlobTrack track) {
						BlobTrack oldValue = super.putAndMoveToLast(hash, track);
						if (oldValue != null) {
							track.retain(oldValue.refCnt());
						}
						return oldValue;
					}
				};
				initialized = true;
			}
		}
		if (initialized) {
			SynapseAPI api = SynapseAPI.getInstance();
			int blobCacheChunkSendPreTick = api != null ? api.getBlobCacheChunkSendPreTick() : 0;
			this.chunksPerTick = blobCacheChunkSendPreTick > 0 ? blobCacheChunkSendPreTick : this.chunksPerTick * 2;
			if (this.server != null && this.server.getLogger() != null) {
				this.server.getLogger().info(this.getName() + "已启用客户端区块缓存, 每tick发送区块被设为" + this.chunksPerTick);
			}
		}
	}

	protected void trackClientCacheBlob(long hash, @Nullable byte[] blob) {
		if (blob == null) {
			return;
		}
		synchronized (this.getClientCacheLock()) {
			Long2ObjectMap<BlobTrack> trackMap = this.clientCacheTrack;
			if (trackMap == null) {
				return;
			}
			if (trackMap instanceof Long2ObjectLinkedOpenHashMap<BlobTrack> linked) {
				if (linked.size() >= CLIENT_CACHE_TRACK_MAX_SIZE && !linked.containsKey(hash)) {
					BlobTrack evicted = linked.removeFirst();
					if (evicted != null && evicted.getBlob() != null) {
						this.rememberRecentClientBlobLocked(evicted.getHash(), evicted.getBlob());
					}
				}
				linked.putAndMoveToLast(hash, new BlobTrack(hash, blob));
			} else {
				trackMap.put(hash, new BlobTrack(hash, blob));
			}
		}
	}

	private void rememberRecentClientBlobLocked(long hash, byte[] blob) {
		if (this.recentClientBlobs == null) {
			this.recentClientBlobs = new Long2ObjectLinkedOpenHashMap<>();
		}
		this.recentClientBlobs.putAndMoveToLast(hash, blob);
		while (this.recentClientBlobs.size() > CLIENT_RECENT_BLOB_CACHE_MAX_SIZE) {
			this.recentClientBlobs.removeFirst();
		}
	}

	protected void handleClientCacheBlobStatus(LongSet missSet, LongSet hitSet, boolean reliableOrdered) {
		ClientCacheMissResponsePacket112 responsePk = new ClientCacheMissResponsePacket112();
		synchronized (this.getClientCacheLock()) {
			Long2ObjectMap<BlobTrack> trackMap = this.clientCacheTrack;
			if (trackMap == null) {
				return;
			}
			for (long id : missSet) {
				BlobTrack track = trackMap.remove(id);
				if (track != null) {
					byte[] blob = track.getBlob();
					if (blob != null) {
						responsePk.blobs.put(id, blob);
						this.rememberRecentClientBlobLocked(id, blob);
					}
					this.clientChunkLoadCount += track.refCnt();
				} else if (this.recentClientBlobs != null) {
					byte[] recentBlob = this.recentClientBlobs.getAndMoveToLast(id);
					if (recentBlob != null) {
						responsePk.blobs.put(id, recentBlob);
					}
				}

				if (id == this.teleportChunkBlobHash) {
					this.teleportChunkLoaded = true;
				}
			}
		}
		if (reliableOrdered) {
			responsePk.setReliability(RakNetReliability.RELIABLE_ORDERED);
		}
		this.dataPacket(responsePk);

		synchronized (this.getClientCacheLock()) {
			Long2ObjectMap<BlobTrack> trackMap = this.clientCacheTrack;
			if (trackMap != null) {
				for (long id : hitSet) {
					BlobTrack track = trackMap.remove(id);
					if (track != null) {
						byte[] blob = track.getBlob();
						if (blob != null) {
							this.rememberRecentClientBlobLocked(id, blob);
						}
						this.clientChunkLoadCount += track.refCnt();
					}

					if (id == this.teleportChunkBlobHash) {
						this.teleportChunkLoaded = true;
					}
				}
			}
		}

		this.sendQueuedChunk = true;
	}

	protected void clearClientCacheTrack() {
		synchronized (this.getClientCacheLock()) {
			if (this.clientCacheTrack != null) {
				this.clientCacheTrack.clear();
			}
			if (this.recentClientBlobs != null) {
				this.recentClientBlobs.clear();
			}
		}
	}

	@Override
	public void close(TextContainer message, String reason, boolean notify) {
		try {
			super.close(message, reason, notify);
		} finally {
			if (this.closed) {
				this.clearClientCacheTrack();
			}
		}
	}

	@Override
	public Long2ObjectMap<BlobTrack> getClientCacheTrack() {
		return this.clientCacheTrack;
	}

	@Override
	public void handleDataPacket(DataPacket packet) {
		if (!this.isSynapseLogin) {
			super.handleDataPacket(packet);
			return;
		}
		switch (packet.pid()) {
			case ProtocolInfo.CLIENT_CACHE_STATUS_PACKET:
				if (!callPacketReceiveEvent(packet)) break;
				if (((ClientCacheStatusPacket112) packet).supported) this.initClientBlobCache();
				//this.getServer().getLogger().warning("[ClientCache] supported=" + ((ClientCacheStatusPacket112) packet).supported);
				break;
			case ProtocolInfo.CLIENT_CACHE_BLOB_STATUS_PACKET:
				if (!callPacketReceiveEvent(packet)) break;
				if (this.isBlobCacheAvailable()) {
					ClientCacheBlobStatusPacket112 pk = (ClientCacheBlobStatusPacket112) packet;
					this.handleClientCacheBlobStatus(pk.missSet, pk.hitSet, true);
				}
				break;
			default:
				super.handleDataPacket(packet);
				break;
		}
	}

/*
	@Override
	public boolean onUpdate(int currentTick) {
		int tickDiff = currentTick - this.lastUpdate;
		if (tickDiff > 0) {
			if (this.isBlobCacheAvailable() && !this.isBlobCacheDisabled()) {
				if (this.teleportChunkLoaded) {
					if (this.isImmobile() && !this.lastImmobile) {
						//this.setImmobile(false);
					}
				} else if (!this.isImmobile()) {
					//this.setImmobile();
				}
			}
		}
		return super.onUpdate(currentTick);
	}
*/

	@Override
	protected boolean canDoFirstSpawn() {
		return this.isBlobCacheAvailable() && !this.isBlobCacheDisabled() ? this.clientChunkLoadCount >= this.spawnThreshold : super.canDoFirstSpawn();
	}

	@Override
	protected boolean canSendQueuedChunk() {
		return this.sendQueuedChunk;
	}

	/*@Override
	protected boolean sendQueuedChunk() {
		boolean success = super.sendQueuedChunk();
		if (success) {
			this.sendQueuedChunk = false;
		}
		return success;
	}*/

	public boolean isBlobCacheAvailable() {
		return USE_CLIENT_BLOB_CACHE && this.clientCacheTrack != null;
	}

	public boolean isBlobCacheDisabled() {
		return false;
	}
}
