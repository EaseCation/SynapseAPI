package org.itxtech.synapseapi.network;

import cn.nukkit.network.protocol.DataPacket;
import org.itxtech.synapseapi.network.protocol.PacketSequence;

import javax.annotation.Nullable;
import java.util.List;
import java.util.function.BooleanSupplier;

public record OutboundPacket(DataPacket packet, List<byte[]> buffers, boolean batchTail, @Nullable BooleanSupplier valid) {
    public OutboundPacket(DataPacket packet, List<byte[]> buffers, boolean batchTail) {
        this(packet, buffers, batchTail, null);
    }

    public boolean isStale() {
        return valid != null && !valid.getAsBoolean();
    }

    public boolean requiresBatch() {
        return batchTail || packet instanceof PacketSequence;
    }

    public void discard() {
        PacketSequence.discard(packet);
    }
}
