package org.itxtech.synapseapi.runnable;

import cn.nukkit.Server;
import cn.nukkit.math.NukkitMath;
import cn.nukkit.network.Compressor;
import cn.nukkit.network.Network;
import cn.nukkit.network.protocol.*;
import cn.nukkit.network.protocol.BatchPacket.Track;
import cn.nukkit.utils.Binary;
import cn.nukkit.utils.BinaryStream;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import lombok.extern.log4j.Log4j2;
import org.itxtech.synapseapi.SynapseAPI;
import org.itxtech.synapseapi.SynapsePlayer;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;
import org.itxtech.synapseapi.multiprotocol.PacketRegister;
import org.itxtech.synapseapi.multiprotocol.protocol16.protocol.CompatibilityPacket16;
import org.itxtech.synapseapi.event.player.SynapsePlayerBatchSendEvent;
import org.itxtech.synapseapi.network.MovementRedirectPacket;
import org.itxtech.synapseapi.network.OutboundPacket;
import org.itxtech.synapseapi.network.protocol.PacketSequence;
import org.itxtech.synapseapi.network.SynapseInterface;
import org.itxtech.synapseapi.network.SynapseMetrics;
import org.itxtech.synapseapi.network.protocol.spp.RedirectPacket;
import org.itxtech.synapseapi.network.protocol.spp.SynapseDataPacket;
import org.itxtech.synapseapi.utils.PacketLogger;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BooleanSupplier;
import javax.annotation.Nullable;

import static cn.nukkit.SharedConstants.BREAKPOINT_DEBUGGING;
import static org.itxtech.synapseapi.SynapseSharedConstants.CLIENTBOUND_PACKET_LOGGING;

/**
 * org.itxtech.synapseapi.runnable
 * ===============
 * author: boybook
 * SynapseAPI Project
 * itxTech
 * ===============
 */
@Log4j2
public class SynapseEntryPutPacketThread extends Thread {
    private static SynapseMetrics METRICS;

    private final SynapseInterface synapseInterface;
    private final Queue<PacketEntry> queue = new LinkedBlockingQueue<>();

    private final boolean isAutoCompress;
    private long tickUseTime = 0;
    private long lastWarning;
    private boolean isRunning = true;

    public SynapseEntryPutPacketThread(SynapseInterface synapseInterface) {
        super("SynapseEntryPutPacketThread");
        this.synapseInterface = synapseInterface;
        this.isAutoCompress = SynapseAPI.getInstance().isAutoCompress();
        this.start();
    }

    public void addMainToThread(SynapsePlayer player, DataPacket packet) {
        addMainToThread(player, packet, null);
    }

    public void addMainToThread(SynapsePlayer player, DataPacket packet, @Nullable BooleanSupplier valid) {
        if (BREAKPOINT_DEBUGGING && player.getSynapseEntry().getSynapse().isRecordPacketStack()) {
            packet.stack = new Throwable();
        }
        if (!enqueue(new ForwardEntry(player, packet, valid))) {
            PacketSequence.discard(packet);
            packet.stack = null;
        }
    }

    public boolean supportsPacketSequences() {
        return this.isAutoCompress;
    }

    public void addTransferBarrier(SynapsePlayer player, SynapseDataPacket packet) {
        enqueue(new TransferEntry(player, packet));
    }

    private boolean enqueue(PacketEntry entry) {
        return isRunning && queue.offer(entry);
    }

    public void setRunning(boolean running) {
        isRunning = running;
    }

    @Override
    public void run() {
        Long2ObjectMap<SynapsePlayer> queuedPlayers = new Long2ObjectOpenHashMap<>();
        Set<SynapsePlayer> blockedPlayerQueues = Collections.newSetFromMap(new WeakHashMap<>());
        Set<SynapsePlayer> failedPlayerQueues = Collections.newSetFromMap(new WeakHashMap<>());

        Network network = Server.getInstance().getNetwork();
        try {
            while (this.isRunning) {
    //            long start = System.currentTimeMillis();

                SynapseMetrics metrics = METRICS;

                PacketEntry packetEntry;
                while (this.isRunning && (packetEntry = queue.poll()) != null) {
                    if (packetEntry instanceof TransferEntry(SynapsePlayer player, SynapseDataPacket packet)) {
                        queuedPlayers.remove(player.getId());

                        if (player.isClosed()) {
                            clearPlayerOutboundState(player);
                            failedPlayerQueues.remove(player);
                        } else if (blockedPlayerQueues.contains(player)) {
                            clearPlayerOutboundState(player);
                            failedPlayerQueues.remove(player);
                            log.warn("Ignoring duplicate transfer marker for player: {}", player.getName());
                        } else if (failedPlayerQueues.remove(player)) {
                            clearPlayerOutboundState(player);
                            scheduleTransferRecovery(player);
                            log.error("Cannot transfer player because a queued player packet failed: {}", player.getName());
                        } else {
                            try {
                                flushPlayerOutboundQueue(player, network, metrics);
                                blockedPlayerQueues.add(player);
                                this.synapseInterface.putPacket(packet);
                            } catch (Exception e) {
                                blockedPlayerQueues.remove(player);
                                clearPlayerOutboundState(player);
                                scheduleTransferRecovery(player);
                                log.error("Failed to flush player packets or submit transfer: {}", player.getName(), e);
                            }
                        }
                        break;
                    }

                    ForwardEntry entry = (ForwardEntry) packetEntry;
                    if (blockedPlayerQueues.contains(entry.player)) {
                        PacketSequence.discard(entry.packet);
                        entry.packet.stack = null;
                        continue;
                    }
                    try {
                        if (entry.valid != null && !entry.valid.getAsBoolean()
                                || entry.player.isClosed() && entry.packet.pid() != ProtocolInfo.DISCONNECT_PACKET) {
                            PacketSequence.discard(entry.packet);
                            continue;
                        }
                        if (entry.packet instanceof BatchPacket batch) {
                            flushPlayerOutboundQueue(entry.player, network, metrics);
                            queuedPlayers.remove(entry.player.getId());
                            forwardBatch(entry.player, batch, network, metrics);
                        } else if (this.isAutoCompress) {
                            OutboundPacket packet = encodePacket(entry.player, entry.packet, false, entry.valid);
                            if (packet == null) {
                                if (entry.packet instanceof PacketSequence) {
                                    failedPlayerQueues.add(entry.player);
                                }
                                continue;
                            }
                            entry.player.outboundQueue.add(packet);
                            queuedPlayers.put(entry.player.getId(), entry.player);
                            PacketSequence.appended(entry.packet);
                        } else if (entry.packet instanceof PacketSequence) {
                            PacketSequence.discard(entry.packet);
                        } else {
                            OutboundPacket packet = encodePacket(entry.player, entry.packet, false, entry.valid);
                            if (packet == null || packet.isStale()) {
                                continue;
                            }
                            RedirectPacket redirect = MovementRedirectPacket.single(packet);
                            redirect.compressionAlgorithm = entry.player.getServer().getCompressor().getAlgorithm();
                            redirect.sessionId = entry.player.getSessionId();
                            this.synapseInterface.putPacket(redirect);
                            network.addUploadStatistic(redirect.mcpeBuffer.length);
                            if (metrics != null) {
                                metrics.bytesOut(redirect.mcpeBuffer.length);
                            }
                        }
                    } catch (Exception exception) {
                        PacketSequence.discard(entry.packet);
                        failedPlayerQueues.add(entry.player);
                        log.error("Failed to encode or submit player packet: {}", entry.player.getName(), exception);
                        if (entry.packet.stack != null) {
                            log.error("Main thread packet creation stack", entry.packet.stack);
                        }
                    } finally {
                        entry.packet.stack = null;
                    }
                }

                for (SynapsePlayer player : queuedPlayers.values()) {
                    try {
                        if (!isRunning) {
                            clearPlayerOutboundState(player);
                            continue;
                        }
                        flushPlayerOutboundQueue(player, network, metrics);
                    } catch (Exception e) {
                        failedPlayerQueues.add(player);
                        log.error("Failed to flush queued player packets: {}", player.getName(), e);
                    }
                }
                queuedPlayers.clear();

                try {
                    Thread.sleep(1);
                } catch (InterruptedException ignored) {
                }
                /*tickUseTime = System.currentTimeMillis() - start;
                if (tickUseTime < 10){
                    try {
                        Thread.sleep(10 - tickUseTime);
                    } catch (InterruptedException e) {
                        //ignore
                    }
                }*/ /*else if (System.currentTimeMillis() - lastWarning >= 5000) {
                    Server.getInstance().getLogger().warning("SynapseOutgoing<" + synapseInterface.getSynapse().getHash() + "> Async Thread is overloading! TPS: " + getTicksPerSecond() + " tickUseTime: " + tickUseTime);
                    lastWarning = System.currentTimeMillis();
                }*/
            }
        } finally {
            setRunning(false);
            PacketEntry remaining;
            while ((remaining = queue.poll()) != null) {
                if (remaining instanceof ForwardEntry entry) {
                    PacketSequence.discard(entry.packet);
                    entry.packet.stack = null;
                }
            }
            for (SynapsePlayer player : queuedPlayers.values()) {
                clearPlayerOutboundState(player);
            }
        }
    }

    private void scheduleTransferRecovery(SynapsePlayer player) {
        try {
            Server.getInstance().getScheduler().scheduleTask(SynapseAPI.getInstance(), () -> {
                if (!player.isOnline()) {
                    return;
                }
                try {
                    player.rejoinGame("disconnectionScreen.internalError");
                } catch (Exception e) {
                    log.error("Failed to recover player after transfer failure: {}", player.getName(), e);
                    try {
                        player.close("", "disconnectionScreen.internalError");
                    } catch (Exception closeException) {
                        log.error("Failed to close player after transfer recovery failed: {}", player.getName(), closeException);
                    }
                }
            });
        } catch (Exception e) {
            log.error("Failed to schedule transfer recovery: {}", player.getName(), e);
        }
    }

    private void forwardBatch(SynapsePlayer player, BatchPacket batch, Network network, @Nullable SynapseMetrics metrics) {
        if (metrics != null) {
            Track[] tracks = batch.tracks;
            if (tracks != null) {
                for (Track track : tracks) {
                    metrics.packetOut(track.packetId, track.size);
                }
            } else {
                metrics.packetOut(batch.pid(), 1 + batch.payload.length);
            }
        }
        RedirectPacket packet = new RedirectPacket();
        packet.compressionAlgorithm = player.getServer().getCompressor().getAlgorithm();
        packet.sessionId = player.getSessionId();
        packet.mcpeBuffer = Binary.appendBytes((byte) ProtocolInfo.BATCH_PACKET, batch.payload);
        this.synapseInterface.putPacket(packet);
        network.addUploadStatistic(packet.mcpeBuffer.length);
        if (metrics != null) {
            metrics.bytesOut(packet.mcpeBuffer.length);
        }
    }

    private void flushPlayerOutboundQueue(SynapsePlayer player, Network network, @Nullable SynapseMetrics metrics) {
        List<OutboundPacket> outboundQueue = player.outboundQueue;
        discardStalePackets(outboundQueue);
        if (outboundQueue.isEmpty()) {
            return;
        }
        if (player.isClosed()) {
            discardSequences(outboundQueue);
        } else {
            List<DataPacket> packets = new ArrayList<>(outboundQueue.size());
            for (OutboundPacket packet : outboundQueue) {
                packets.add(packet.packet());
            }
            SynapsePlayerBatchSendEvent event = new SynapsePlayerBatchSendEvent(player, packets);
            try {
                event.call();
                for (DataPacket additional : event.getAdditionalPackets()) {
                    OutboundPacket packet = encodePacket(player, additional, true, null);
                    if (packet != null) {
                        outboundQueue.add(packet);
                        PacketSequence.appended(additional);
                    }
                }
            } catch (Exception exception) {
                for (DataPacket additional : event.getAdditionalPackets()) {
                    PacketSequence.discard(additional);
                }
                discardTailPackets(outboundQueue);
                log.error("Batch send event failed for player: {}", player.getName(), exception);
            }
        }
        // 批尾回调也可能在本次发送中暂停快广。
        discardStalePackets(outboundQueue);
        if (outboundQueue.isEmpty()) return;

        Compressor compressor = Compressor.byProtocol(player.getProtocol());
        int size;
        try {
            RedirectPacket batch;
            try {
                batch = MovementRedirectPacket.batch(outboundQueue, compressor, Server.getInstance().networkCompressionLevel);
            } catch (IOException exception) {
                discardSequences(outboundQueue);
                log.warn("Failed to batch player packets, falling back to ordinary packets: {}", player.getName(), exception);
                Iterator<OutboundPacket> iterator = outboundQueue.iterator();
                while (iterator.hasNext()) {
                    OutboundPacket original = iterator.next();
                    if (original.isStale()) {
                        iterator.remove();
                        continue;
                    }
                    byte[] packetBuffer = original.buffers().getFirst();
                    RedirectPacket packet = MovementRedirectPacket.single(original);
                    packet.compressionAlgorithm = compressor.getAlgorithm();
                    packet.sessionId = player.getSessionId();
                    this.synapseInterface.putPacket(packet);
                    iterator.remove();
                    network.addUploadStatistic(packetBuffer.length);
                    if (metrics != null) {
                        metrics.bytesOut(packetBuffer.length);
                    }
                }
                return;
            }
            size = batch.mcpeBuffer.length;
            batch.compressionAlgorithm = compressor.getAlgorithm();
            batch.sessionId = player.getSessionId();
            this.synapseInterface.putPacket(batch);
            outboundQueue.clear();
        } catch (RuntimeException exception) {
            discardSequences(outboundQueue);
            throw exception;
        }
        network.addUploadStatistic(size);
        if (metrics != null) {
            metrics.bytesOut(size);
        }
    }

    private static void clearPlayerOutboundState(SynapsePlayer player) {
        for (OutboundPacket packet : player.outboundQueue) {
            packet.discard();
        }
        player.outboundQueue.clear();
    }

    private static void discardStalePackets(List<OutboundPacket> packets) {
        packets.removeIf(packet -> {
            if (!packet.isStale()) return false;
            packet.discard();
            return true;
        });
    }

    private static void discardSequences(List<OutboundPacket> packets) {
        Iterator<OutboundPacket> iterator = packets.iterator();
        while (iterator.hasNext()) {
            OutboundPacket packet = iterator.next();
            if (packet.requiresBatch()) {
                packet.discard();
                iterator.remove();
            }
        }
    }

    private static void discardTailPackets(List<OutboundPacket> packets) {
        Iterator<OutboundPacket> iterator = packets.iterator();
        while (iterator.hasNext()) {
            OutboundPacket packet = iterator.next();
            if (packet.batchTail()) {
                packet.discard();
                iterator.remove();
            }
        }
    }

    private interface PacketEntry {
        SynapsePlayer player();

        BinaryStream packet();
    }

    private record ForwardEntry(SynapsePlayer player, DataPacket packet, @Nullable BooleanSupplier valid) implements PacketEntry {
    }

    private record TransferEntry(SynapsePlayer player, SynapseDataPacket packet) implements PacketEntry {
    }

    @Nullable
    private static OutboundPacket encodePacket(SynapsePlayer player, DataPacket original, boolean batchTail,
                                               @Nullable BooleanSupplier valid) {
        try {
            if (!(original instanceof PacketSequence)) {
                byte[] buffer = encodeSinglePacket(player, original);
                return buffer == null ? null : new OutboundPacket(original, List.of(buffer), batchTail, valid);
            }
            List<byte[]> buffers = new ArrayList<>();
            Deque<DataPacket> pending = new ArrayDeque<>();
            pending.add(original);
            while (!pending.isEmpty()) {
                DataPacket packet = pending.removeFirst();
                if (packet instanceof PacketSequence sequence) {
                    List<DataPacket> children = sequence.getPackets();
                    for (int index = children.size() - 1; index >= 0; index--) {
                        pending.addFirst(children.get(index));
                    }
                } else {
                    byte[] buffer = encodeSinglePacket(player, packet);
                    if (buffer == null) {
                        PacketSequence.discard(original);
                        return null;
                    }
                    buffers.add(buffer);
                }
            }
            return new OutboundPacket(original, buffers, batchTail, valid);
        } catch (RuntimeException exception) {
            PacketSequence.discard(original);
            throw exception;
        }
    }

    @Nullable
    private static byte[] encodeSinglePacket(SynapsePlayer player, DataPacket packet) {
        if (packet instanceof BatchPacket) {
            return null;
        }
        packet = player.prepareOutboundPacket(packet);
        packet = PacketRegister.getCompatiblePacket(packet, player.getProtocol(), player.isNetEaseClient());
        if (packet == null) {
            return null;
        }
        packet.setHelper(AbstractProtocol.fromRealProtocol(player.getProtocol()).getHelper());
        packet.neteaseMode = player.isNetEaseClient();
        packet.tryEncode();
        byte[] buffer = packet.getBuffer();
        SynapseMetrics metrics = METRICS;
        if (metrics != null) {
            int packetId = packet instanceof CompatibilityPacket16 compatibilityPacket
                    ? compatibilityPacket.origin.pid() : packet.pid();
            metrics.packetOut(packetId, buffer.length);
        }
        if (CLIENTBOUND_PACKET_LOGGING && log.isTraceEnabled()) {
            PacketLogger.handleClientboundPacket(player, packet);
        }
        return buffer;
    }

    public double getTicksPerSecond() {
        long more = this.tickUseTime - 10;
        if (more <= 0) return 100;
        return NukkitMath.round(10d / this.tickUseTime, 3) * 100;
    }

    public static void setMetrics(SynapseMetrics metrics) {
        Objects.requireNonNull(metrics, "metrics");
        METRICS = metrics;
    }
}
