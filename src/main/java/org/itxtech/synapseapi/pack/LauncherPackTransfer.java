package org.itxtech.synapseapi.pack;

import cn.nukkit.network.protocol.ResourcePackClientResponsePacket;
import cn.nukkit.resourcepacks.ResourcePack;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.net.HostAndPort;
import org.itxtech.synapseapi.multiprotocol.AbstractProtocol;

import javax.annotation.Nullable;
import java.time.Duration;
import java.util.UUID;

public final class LauncherPackTransfer {
    private static final Cache<UUID, LauncherPackTransfer> RETURNING = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(30))
            .maximumSize(4096)
            .build();

    private final UUID playerId;
    private final HostAndPort endpoint;
    private Phase phase = Phase.WAITING_FOR_PACKS;

    private LauncherPackTransfer(UUID playerId, HostAndPort endpoint) {
        this.playerId = playerId;
        this.endpoint = endpoint;
    }

    @Nullable
    public static LauncherPackTransfer begin(UUID playerId, int protocol, @Nullable String neteasePlatform, @Nullable String address, ResourcePack[] packs) {
        if (!AbstractProtocol.PROTOCOL_121_130.isEqual(protocol) || !"pe".equals(neteasePlatform) || address == null || address.isBlank()) {
            return null;
        }
        if (RETURNING.asMap().remove(playerId) != null || !requiresServerDownload(packs)) {
            return null;
        }
        HostAndPort endpoint;
        try {
            endpoint = HostAndPort.fromString(address).requireBracketsForIPv6();
        } catch (IllegalArgumentException invalidAddress) {
            return null;
        }
        if (!endpoint.hasPort() || endpoint.getPort() == 0 || endpoint.getHost().isBlank()) {
            return null;
        }
        return new LauncherPackTransfer(playerId, endpoint);
    }

    private static boolean requiresServerDownload(ResourcePack[] packs) {
        for (ResourcePack pack : packs) {
            if (pack.getCdnUrl().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public Phase phase() {
        return phase;
    }

    public HostAndPort endpoint() {
        return endpoint;
    }

    public boolean accept(byte status) {
        if (phase == Phase.WAITING_FOR_PACKS && status == ResourcePackClientResponsePacket.STATUS_HAVE_ALL_PACKS) {
            phase = Phase.WAITING_FOR_COMPLETION;
            return true;
        }
        if (phase == Phase.WAITING_FOR_COMPLETION && status == ResourcePackClientResponsePacket.STATUS_COMPLETED) {
            phase = Phase.STARTING;
            return true;
        }
        return false;
    }

    public boolean prepareTransfer() {
        if (phase != Phase.STARTING) {
            return false;
        }
        phase = Phase.TRANSFERRED;
        RETURNING.put(playerId, this);
        return true;
    }

    public void abort() {
        RETURNING.asMap().remove(playerId, this);
    }

    public enum Phase {
        WAITING_FOR_PACKS,
        WAITING_FOR_COMPLETION,
        STARTING,
        TRANSFERRED,
    }
}
