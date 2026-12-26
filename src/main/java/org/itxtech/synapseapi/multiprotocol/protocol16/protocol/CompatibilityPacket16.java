package org.itxtech.synapseapi.multiprotocol.protocol16.protocol;

import cn.nukkit.network.protocol.DataPacket;
import lombok.ToString;

@ToString
public class CompatibilityPacket16 extends Packet16 {

    public DataPacket origin;

    @Override
    public int pid() {
        return -1;
    }

    @Override
    public void encode() {
        super.superReset();
        origin.setHelper(this.helper);
        origin.neteaseMode = this.neteaseMode;
        origin.tryEncode();
        byte[] originBuf = origin.getBufferUnsafe();
        int originLen = origin.getCount();
        if (originLen > 0) {
            this.putByte(originBuf[0]);
        }
        if (originLen > 3) {
            this.put(originBuf, 3, originLen - 3);
        }
    }

    @Override
    public void decode() {

    }
}
