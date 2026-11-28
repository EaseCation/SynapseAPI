package org.itxtech.synapseapi;

import cn.nukkit.inventory.PlayerInventory;
import cn.nukkit.inventory.PlayerUIInventory;
import cn.nukkit.inventory.transaction.CraftingTransaction;
import cn.nukkit.inventory.transaction.action.CraftingTakeResultAction;
import cn.nukkit.item.Item;
import cn.nukkit.network.protocol.types.NetworkInventoryAction;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.MainLogger;
import org.itxtech.synapseapi.multiprotocol.protocol116.protocol.InventoryTransactionPacket116;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 合成界面重置或收到客户端关窗包时作废未执行的多包合成（NI-CRAFT-STALE-TRANSACTION-01）：
 * 否则之后放入合成格的普通事务与合成分片都会并入残留事务，合成持续失败直到重新登录。
 */
class CraftingTransactionResetTest {
    @Test
    void resettingTheCraftingGridAbandonsThePendingCraft() {
        ItemActionAdmissionTest.TestPlayer player = ItemActionAdmissionTest.player();
        CraftingTransaction pending = mock(CraftingTransaction.class);
        player.pendingCraft(pending);
        assertSame(pending, player.pendingCraft());
        player.resetCraftingGridType();
        assertNull(player.pendingCraft());
    }

    @Test
    void clientCloseAbandonsThePendingCraftAndResyncsOnlyOwnInventories() {
        ItemActionAdmissionTest.TestPlayer player = ItemActionAdmissionTest.player();
        PlayerInventory inventory = mock(PlayerInventory.class);
        PlayerUIInventory ui = mock(PlayerUIInventory.class);
        player.useInventory(inventory);
        doReturn(ui).when(player).getUIInventory();
        player.pendingCraft(mock(CraftingTransaction.class));

        player.abandonPendingCraftOnClientClose();

        assertNull(player.pendingCraft());
        verify(inventory).sendContents(player);
        verify(ui).sendContents(player);
        verify(player, never()).sendAllInventories();
    }

    @Test
    void clientCloseWithoutPendingCraftSendsNothing() {
        ItemActionAdmissionTest.TestPlayer player = ItemActionAdmissionTest.player();
        PlayerInventory inventory = mock(PlayerInventory.class);
        player.useInventory(inventory);

        player.abandonPendingCraftOnClientClose();

        verify(inventory, never()).sendContents(player);
        verify(player, never()).getUIInventory();
    }

    @Test
    void failedCraftingPartDoesNotFallThroughToNormalInventoryTransaction() {
        ItemActionAdmissionTest.TestPlayer player = ItemActionAdmissionTest.player();
        player.isSynapseLogin = true;
        doReturn(true).when(player).callPacketReceiveEvent(any());
        doReturn(true).when(player).isConnected();
        doReturn(true).when(player).isInitialized();
        MainLogger logger = mock(MainLogger.class);
        PluginManager pluginManager = mock(PluginManager.class);
        when(player.getServer().getLogger()).thenReturn(logger);
        when(player.getServer().getPluginManager()).thenReturn(pluginManager);
        PlayerUIInventory ui = mock(PlayerUIInventory.class);
        doReturn(ui).when(player).getUIInventory();
        doReturn(false).when(player).isServerAuthoritativeInventoryEnabled();
        doReturn(false).when(player).isSpectator();

        CraftingTransaction pending = mock(CraftingTransaction.class);
        RuntimeException primaryMismatch = new RuntimeException("Primary result item has already been set");
        doThrow(primaryMismatch).when(pending).addAction(any());
        player.pendingCraft(pending);

        NetworkInventoryAction takeResult = mock(NetworkInventoryAction.class);
        when(takeResult.createInventoryAction(player)).thenReturn(new CraftingTakeResultAction(mock(Item.class), mock(Item.class)));

        InventoryTransactionPacket116 packet = new InventoryTransactionPacket116();
        packet.transactionType = InventoryTransactionPacket116.TYPE_NORMAL;
        packet.isCraftingPart = true;
        packet.actions = new NetworkInventoryAction[]{takeResult};

        assertDoesNotThrow(() -> player.handleDataPacket(packet));

        assertNull(player.pendingCraft());
        verify(ui).sendContents(player);
        verify(logger).logException(primaryMismatch);
    }
}
