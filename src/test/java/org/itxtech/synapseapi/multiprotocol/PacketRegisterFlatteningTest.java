package org.itxtech.synapseapi.multiprotocol;

import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.utils.Binary;
import org.itxtech.synapseapi.multiprotocol.protocol16.protocol.CompatibilityPacket16;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * 核验 PacketRegister 预展平查表与原递归/链式查询完全等价，以及 CompatibilityPacket16 零冗余拷贝等价性。
 */
public class PacketRegisterFlatteningTest {

    @SuppressWarnings("unchecked")
    @Test
    public void testFlattenedTablesMatchReferenceWalk() throws Exception {
        PacketRegister.init();

        Field poolField = PacketRegister.class.getDeclaredField("packetPool");
        poolField.setAccessible(true);
        Map<AbstractProtocol, Class<? extends DataPacket>[]> packetPool =
                (Map<AbstractProtocol, Class<? extends DataPacket>[]>) poolField.get(null);

        Field resolvedPoolField = PacketRegister.class.getDeclaredField("resolvedPacketPool");
        resolvedPoolField.setAccessible(true);
        Class<? extends DataPacket>[][] resolvedPacketPool =
                (Class<? extends DataPacket>[][]) resolvedPoolField.get(null);

        Field repField = PacketRegister.class.getDeclaredField("replacements");
        repField.setAccessible(true);
        Map<AbstractProtocol, Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>>> replacements =
                (Map<AbstractProtocol, Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>>>) repField.get(null);

        Field resolvedRepField = PacketRegister.class.getDeclaredField("resolvedReplacements");
        resolvedRepField.setAccessible(true);
        Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>>[] resolvedReplacements =
                (Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>>[]) resolvedRepField.get(null);

        Set<Class<? extends DataPacket>> allDefaultPackets = new HashSet<>();
        for (Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>> layer : replacements.values()) {
            allDefaultPackets.addAll(layer.keySet());
        }

        for (AbstractProtocol ptl : AbstractProtocol.values()) {
            int ord = ptl.ordinal();

            // 核验入站包表（保留 PROTOCOL_12 断点）
            for (int id = 0; id < ProtocolInfo.COUNT; id++) {
                Class<? extends DataPacket> expected = resolveInboundReference(packetPool, ptl, id);
                assertSame(expected, resolvedPacketPool[ord][id],
                        "Inbound mismatch for protocol=" + ptl + " pid=" + id);
            }

            // 核验出站替换表
            if (ord >= AbstractProtocol.PROTOCOL_12.ordinal()) {
                Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>> actualMap = resolvedReplacements[ord];
                for (Class<? extends DataPacket> pktClass : allDefaultPackets) {
                    Class<? extends IterationProtocolPacket> expected = resolveOutboundReference(replacements, ptl, pktClass);
                    assertSame(expected, actualMap.get(pktClass),
                            "Outbound mismatch for protocol=" + ptl + " packet=" + pktClass.getSimpleName());
                }
            }
        }
    }

    @Test
    public void testCompatibilityPacket16MatchesLegacyCopy() {
        byte[] normal = new byte[]{0x12, 0x00, 0x00, 0x34, 0x56, 0x78};
        assertMatchesLegacy(normal);

        byte[] exactThree = new byte[]{0x09, 0x00, 0x00};
        assertMatchesLegacy(exactThree);
    }

    private static void assertMatchesLegacy(byte[] encodedOrigin) {
        DataPacket origin = new DataPacket() {
            @Override
            public int pid() {
                return encodedOrigin[0] & 0xFF;
            }

            @Override
            public void decode() {
            }

            @Override
            public void encode() {
                this.reset();
                this.setBuffer(encodedOrigin, 0);
                this.setCount(encodedOrigin.length);
            }
        };

        CompatibilityPacket16 actual = new CompatibilityPacket16();
        actual.origin = origin;
        actual.encode();

        byte[] expectedPid = Binary.subBytes(encodedOrigin, 0, 1);
        byte[] expectedData = Binary.subBytes(encodedOrigin, 3, encodedOrigin.length);
        byte[] expected = new byte[expectedPid.length + expectedData.length];
        System.arraycopy(expectedPid, 0, expected, 0, expectedPid.length);
        System.arraycopy(expectedData, 0, expected, expectedPid.length, expectedData.length);

        assertEquals(expected.length, actual.getCount());
        assertArrayEquals(expected, actual.getBuffer());
    }

    private static Class<? extends DataPacket> resolveInboundReference(
            Map<AbstractProtocol, Class<? extends DataPacket>[]> packetPool,
            AbstractProtocol ptl,
            int id) {
        Class<? extends DataPacket>[] classes = packetPool.get(ptl);
        Class<? extends DataPacket> clazz = classes != null ? classes[id] : null;
        if (clazz != null) {
            return clazz;
        }
        if (ptl == AbstractProtocol.PROTOCOL_12) {
            return null;
        }
        AbstractProtocol previous = ptl.previous();
        return previous != null ? resolveInboundReference(packetPool, previous, id) : null;
    }

    private static Class<? extends IterationProtocolPacket> resolveOutboundReference(
            Map<AbstractProtocol, Map<Class<? extends DataPacket>, Class<? extends IterationProtocolPacket>>> replacements,
            AbstractProtocol endpointProtocol,
            Class<? extends DataPacket> pktClass) {
        AbstractProtocol index = endpointProtocol;
        do {
            Class<? extends IterationProtocolPacket> clazz =
                    replacements.getOrDefault(index, Collections.emptyMap()).get(pktClass);
            if (clazz != null) {
                return clazz;
            }
        } while ((index = index.previous()) != null);
        return null;
    }
}
