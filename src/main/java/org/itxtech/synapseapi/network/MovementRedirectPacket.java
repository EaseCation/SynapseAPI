package org.itxtech.synapseapi.network;

import cn.nukkit.network.Compressor;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.utils.Binary;
import org.itxtech.synapseapi.network.protocol.PacketSequence;
import org.itxtech.synapseapi.network.protocol.spp.RedirectPacket;

import javax.annotation.Nullable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.zip.DataFormatException;

/**
 * 等待代理连接写出时只记录快广的字节范围，避免保留整批未压缩数据。
 */
public final class MovementRedirectPacket extends RedirectPacket {
    private final Compressor compressor;
    private final int compressionLevel;
    private final int uncompressedSize;
    private final List<Range> ranges;

    private record Range(int start, int end, BooleanSupplier current, @Nullable PacketSequence sequence) {
    }

    private MovementRedirectPacket(Compressor compressor, int compressionLevel, int size, List<Range> ranges) {
        this.compressor = compressor;
        this.compressionLevel = compressionLevel;
        this.uncompressedSize = size;
        this.ranges = ranges;
    }

    public static RedirectPacket single(OutboundPacket packet) {
        byte[] buffer = packet.buffers().getFirst();
        RedirectPacket redirect = packet.valid() == null ? new RedirectPacket()
                : new MovementRedirectPacket(Compressor.NONE, 0, buffer.length,
                        List.of(new Range(0, buffer.length, packet.valid(), null)));
        redirect.mcpeBuffer = buffer;
        return redirect;
    }

    public static RedirectPacket batch(List<OutboundPacket> packets, Compressor compressor, int level) throws IOException {
        int count = 0;
        for (OutboundPacket packet : packets) count += packet.buffers().size();
        byte[][] payload = new byte[count * 2][];
        @Nullable List<Range> ranges = null;
        int index = 0;
        int offset = 0;
        for (OutboundPacket packet : packets) {
            int start = offset;
            for (byte[] buffer : packet.buffers()) {
                byte[] size = Binary.writeUnsignedVarInt(buffer.length);
                payload[index++] = size;
                payload[index++] = buffer;
                offset += size.length + buffer.length;
            }
            if (packet.valid() != null) {
                if (ranges == null) ranges = new ArrayList<>(1);
                ranges.add(new Range(start, offset, packet.valid(),
                        packet.packet() instanceof PacketSequence sequence ? sequence : null));
            }
        }
        RedirectPacket redirect = ranges == null ? new RedirectPacket()
                : new MovementRedirectPacket(compressor, level, offset, ranges);
        redirect.mcpeBuffer = Binary.appendBytes((byte) ProtocolInfo.BATCH_PACKET, compressor.compress(payload, level));
        return redirect;
    }

    @Nullable
    public RedirectPacket forWrite() throws IOException, DataFormatException {
        @Nullable List<Range> expired = null;
        int retained = uncompressedSize;
        for (Range range : ranges) {
            if (range.current.getAsBoolean()) continue;
            if (expired == null) expired = new ArrayList<>(1);
            expired.add(range);
            retained -= range.end - range.start;
            if (range.sequence != null) PacketSequence.discard(range.sequence);
        }
        if (expired == null) return this;
        if (retained == 0) return null;

        // 仅在已压缩的混合批包中有快广过期时重组，范围包含每个子包的长度前缀。
        byte[] original = compressor.decompress(Arrays.copyOfRange(mcpeBuffer, 1, mcpeBuffer.length),
                Math.max(mcpeBuffer.length, uncompressedSize + 1));
        byte[] filtered = new byte[retained];
        int read = 0;
        int written = 0;
        for (Range range : expired) {
            int length = range.start - read;
            System.arraycopy(original, read, filtered, written, length);
            written += length;
            read = range.end;
        }
        System.arraycopy(original, read, filtered, written, original.length - read);
        RedirectPacket redirect = new RedirectPacket();
        redirect.sessionId = sessionId;
        redirect.protocol = protocol;
        redirect.compressionAlgorithm = compressionAlgorithm;
        redirect.mcpeBuffer = Binary.appendBytes((byte) ProtocolInfo.BATCH_PACKET, compressor.compress(filtered, compressionLevel));
        return redirect;
    }
}
