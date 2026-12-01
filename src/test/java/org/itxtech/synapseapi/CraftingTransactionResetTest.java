package org.itxtech.synapseapi;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.block.Block;
import cn.nukkit.inventory.CraftingGrid;
import cn.nukkit.inventory.CraftingManager;
import cn.nukkit.inventory.CraftingRecipe;
import cn.nukkit.inventory.PlayerInventory;
import cn.nukkit.inventory.PlayerUIComponent;
import cn.nukkit.inventory.PlayerUIInventory;
import cn.nukkit.inventory.RecipeTag;
import cn.nukkit.inventory.StonecutterInventory;
import cn.nukkit.inventory.transaction.CraftingTransaction;
import cn.nukkit.inventory.transaction.action.CraftingTakeResultAction;
import cn.nukkit.inventory.transaction.action.CraftingTransferMaterialAction;
import cn.nukkit.inventory.transaction.action.InventoryAction;
import cn.nukkit.inventory.transaction.action.SlotChangeAction;
import cn.nukkit.inventory.transaction.action.TakeResultAction;
import cn.nukkit.item.Item;
import cn.nukkit.item.ItemID;
import cn.nukkit.level.Position;
import cn.nukkit.network.protocol.types.NetworkInventoryAction;
import cn.nukkit.network.protocol.types.UiContainerSlots;
import cn.nukkit.plugin.PluginManager;
import cn.nukkit.utils.MainLogger;
import org.itxtech.synapseapi.inventory.JavaItemUseRouting;
import org.itxtech.synapseapi.multiprotocol.protocol116.protocol.InventoryTransactionPacket116;
import org.itxtech.synapseapi.multiprotocol.protocol12630.protocol.InventoryTransactionPacket12630;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 旧版多包合成事务（this.craftingTransaction）生命周期回归测试：
 * - 合成界面重置与客户端关窗包作废残留事务；
 * - 2×2 / 3×3 失败合成立即作废并回同步，不污染同窗切换的下一配方；
 * - 同窗普通背包操作自动作废残留事务（不关窗）；
 * - 切石机跨包顺序（结果 -5 → UI 50 → 原料 -5）与中途切换配方；
 * - SynapsePlayer116100（1.26.30+）异常捕获后 break 且同步主背包与 UI 库存；
 * - 制图台/织布机走 TYPE_NORMAL 不遗留 craftingTransaction。
 */
class CraftingTransactionResetTest {

    private static final int MODERN_INVENTORY_PROTOCOL = 1001; // Bedrock 1.26.30

    @BeforeAll
    static void initializeItems() {
        Block.init();
        Item.init();
    }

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
            doNothing().when(player).setButtonText(any());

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

    @Test
    void smallGridFailedCraftIsClearedSoNextRecipeInSameWindowSucceedsWithoutPrimaryConflict() throws Exception {
        try (CraftingFixture fixture = CraftingFixture.create(Player.CRAFTING_SMALL, RecipeTag.CRAFTING_TABLE, false)) {
            Item ironIngot = Item.get(ItemID.IRON_INGOT, 0, 1);
            Item ironTrapdoor = Item.get(Block.IRON_TRAPDOOR, 0, 1);
            Item yellowWool = Item.get(Block.WOOL, 4, 2);
            Item yellowCarpet = Item.get(Block.CARPET, 4, 3);
            Item air = Item.get(Item.AIR);

            CraftingRecipe carpetRecipe = mockRecipe(RecipeTag.CRAFTING_TABLE, false, yellowCarpet);
            when(fixture.craftingManager.matchRecipe(eq(List.of(yellowWool)), eq(yellowCarpet), any(), eq(RecipeTag.CRAFTING_TABLE)))
                    .thenReturn(carpetRecipe);

            // 场景 1：2×2 合成铁活板门时合成格实际为空（模拟前置放料被拒/不同步），SlotChangeAction.isValid() 为 false → canExecute()==false
            InventoryTransactionPacket116 failedTrapdoor = legacyPacket(fixture.player, true,
                    new SlotChangeAction(fixture.craftingGrid, 0, ironIngot, air),
                    new CraftingTransferMaterialAction(air, ironIngot, 0),
                    new CraftingTakeResultAction(ironTrapdoor, air),
                    new SlotChangeAction(fixture.inventory, 0, air, ironTrapdoor));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(failedTrapdoor));

            // 失败的 2×2 合成必须立即作废并双库存回同步，不能残留
            assertNull(fixture.player.pendingCraft());
            verify(fixture.inventory).sendContents(fixture.player);
            verify(fixture.uiInventory).sendContents(fixture.player);
            verify(fixture.logger, never()).logException(any());

            // 场景 2：不关窗直接在同一 2×2 合成格放入黄羊毛并合成黄地毯
            fixture.craftingGrid.setItem(0, yellowWool.clone(), false);
            InventoryTransactionPacket116 craftCarpet = legacyPacket(fixture.player, true,
                    new SlotChangeAction(fixture.craftingGrid, 0, yellowWool, air),
                    new CraftingTransferMaterialAction(air, yellowWool, 0),
                    new CraftingTakeResultAction(yellowCarpet, air),
                    new SlotChangeAction(fixture.inventory, 1, air, yellowCarpet));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(craftCarpet));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.logger, never()).logException(any());
            assertTrue(fixture.craftingGrid.getItem(0).isNull());
            assertTrue(yellowCarpet.equalsExact(fixture.inventory.getItem(1)));
        }
    }

    @Test
    void bigGridFailedCraftIsClearedSoSwitchingRecipeInSameWorkbenchSucceeds() throws Exception {
        try (CraftingFixture fixture = CraftingFixture.create(Player.CRAFTING_BIG, RecipeTag.CRAFTING_TABLE, true)) {
            Item ironBlock = Item.get(Block.IRON_BLOCK, 0, 3);
            Item anvil = Item.get(Block.ANVIL, 0, 1);
            Item planks = Item.get(Block.PLANKS, 0, 6);
            Item shield = Item.get(ItemID.SHIELD, 0, 1);
            Item air = Item.get(Item.AIR);

            CraftingRecipe shieldRecipe = mockRecipe(RecipeTag.CRAFTING_TABLE, true, shield);
            when(fixture.craftingManager.matchRecipe(eq(List.of(planks)), eq(shield), any(), eq(RecipeTag.CRAFTING_TABLE)))
                    .thenReturn(shieldRecipe);

            // 3×3 工作台首笔合成铁砧失败（合成格与客户端不一致）
            InventoryTransactionPacket116 failedAnvil = legacyPacket(fixture.player, true,
                    new SlotChangeAction(fixture.craftingGrid, 0, ironBlock, air),
                    new CraftingTransferMaterialAction(air, ironBlock, 0),
                    new CraftingTakeResultAction(anvil, air),
                    new SlotChangeAction(fixture.inventory, 0, air, anvil));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(failedAnvil));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.inventory).sendContents(fixture.player);
            verify(fixture.uiInventory).sendContents(fixture.player);
            verify(fixture.logger, never()).logException(any());

            // 不关窗切换合成盾牌应成功，且不触发 setPrimaryOutput 冲突
            fixture.craftingGrid.setItem(0, planks.clone(), false);
            InventoryTransactionPacket116 craftShield = legacyPacket(fixture.player, true,
                    new SlotChangeAction(fixture.craftingGrid, 0, planks, air),
                    new CraftingTransferMaterialAction(air, planks, 0),
                    new CraftingTakeResultAction(shield, air),
                    new SlotChangeAction(fixture.inventory, 2, air, shield));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(craftShield));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.logger, never()).logException(any());
            assertTrue(fixture.craftingGrid.getItem(0).isNull());
            assertTrue(shield.equalsExact(fixture.inventory.getItem(2)));
        }
    }

    @Test
    void normalInventoryMoveAbandonsStaleCraftingTransactionWithoutClosingWindows() throws Exception {
        try (CraftingFixture fixture = CraftingFixture.create(Player.CRAFTING_SMALL, RecipeTag.CRAFTING_TABLE, false)) {
            Item ironIngot = Item.get(ItemID.IRON_INGOT, 0, 2);
            Item wool = Item.get(Block.WOOL, 4, 2);
            Item air = Item.get(Item.AIR);

            // 先收到半截 -5 合成分片（尚未收到 primaryOutput），建立待定 craftingTransaction
            InventoryTransactionPacket116 partialCraft = legacyPacket(fixture.player, true,
                    new CraftingTransferMaterialAction(air, ironIngot, 0));
            fixture.player.handleDataPacket(partialCraft);
            assertNotNull(fixture.player.pendingCraft());

            // 同窗收到普通背包移物包（非 UI 50 续接），应作废残留合成事务且正常完成物品移动，不关窗
            fixture.inventory.setItem(0, wool.clone(), false);
            InventoryTransactionPacket116 normalMove = legacyPacket(fixture.player, false,
                    new SlotChangeAction(fixture.inventory, 0, wool, air),
                    new SlotChangeAction(fixture.inventory, 5, air, wool));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(normalMove));

            assertNull(fixture.player.pendingCraft());
            assertTrue(fixture.inventory.getItem(0).isNull());
            assertTrue(wool.equalsExact(fixture.inventory.getItem(5)));
            verify(fixture.player, never()).removeAllWindows(false);
        }
    }

    @Test
    void stonecutterCrossPacketCraftSucceedsAndRecipeSwitchResetsWithoutConflict() throws Exception {
        try (CraftingFixture fixture = CraftingFixture.create(Player.CRAFTING_STONECUTTER, RecipeTag.STONECUTTER, false)) {
            StonecutterInventory stonecutter = new StonecutterInventory(fixture.uiInventory, new Position(0, 64, 0, null));
            Item stone = Item.get(Block.STONE, 0, 1);
            Item slab = Item.get(Block.STONE_SLAB, 0, 2);
            Item stairs = Item.get(Block.STONE_STAIRS, 0, 1);
            Item air = Item.get(Item.AIR);

            CraftingRecipe slabRecipe = mockRecipe(RecipeTag.STONECUTTER, false, slab);
            CraftingRecipe stairsRecipe = mockRecipe(RecipeTag.STONECUTTER, false, stairs);
            when(fixture.craftingManager.matchRecipe(eq(List.of(stone)), eq(slab), any(), eq(RecipeTag.STONECUTTER)))
                    .thenReturn(slabRecipe);
            when(fixture.craftingManager.matchRecipe(eq(List.of(stone)), eq(stairs), any(), eq(RecipeTag.STONECUTTER)))
                    .thenReturn(stairsRecipe);

            // 1) 切石机标准跨包顺序：结果 -5 → UI 50 → 原料 -5
            stonecutter.setItem(StonecutterInventory.INPUT_SLOT, stone.clone(), false);
            fixture.player.handleDataPacket(legacyPacket(fixture.player, true,
                    new CraftingTakeResultAction(slab, air)));
            assertNotNull(fixture.player.pendingCraft());

            fixture.player.handleDataPacket(legacyPacket(fixture.player, false,
                    new SlotChangeAction(fixture.uiInventory, UiContainerSlots.CREATED_ITEM_OUTPUT, air, slab),
                    new SlotChangeAction(fixture.uiInventory, UiContainerSlots.CREATED_ITEM_OUTPUT, slab, air),
                    new SlotChangeAction(fixture.inventory, 0, air, slab)));
            assertNotNull(fixture.player.pendingCraft());

            fixture.player.handleDataPacket(legacyPacket(fixture.player, true,
                    new CraftingTransferMaterialAction(air, stone, 0),
                    new SlotChangeAction(stonecutter, StonecutterInventory.INPUT_SLOT, stone, air)));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.logger, never()).logException(any());
            assertTrue(stonecutter.getItem(StonecutterInventory.INPUT_SLOT).isNull());
            assertTrue(slab.equalsExact(fixture.inventory.getItem(0)));

            // 2) 切石机中途无间隔切换配方：先发旧结果 slab，再直接发新结果 stairs，再补齐原料 -5 与 UI 50
            stonecutter.setItem(StonecutterInventory.INPUT_SLOT, stone.clone(), false);
            fixture.player.handleDataPacket(legacyPacket(fixture.player, true,
                    new CraftingTakeResultAction(slab, air)));
            assertNotNull(fixture.player.pendingCraft());

            assertDoesNotThrow(() -> fixture.player.handleDataPacket(legacyPacket(fixture.player, true,
                    new CraftingTakeResultAction(stairs, air))));
            assertNotNull(fixture.player.pendingCraft());
            assertTrue(stairs.equalsExact(fixture.player.pendingCraft().getPrimaryOutput()));
            verify(fixture.logger, never()).logException(any());
            verify(fixture.inventory, atLeastOnce()).sendContents(fixture.player);
            verify(fixture.uiInventory, atLeastOnce()).sendContents(fixture.player);

            // 若原料 -5 先于 UI 50 到达，UI 50 续接包也应能完成执行并清空事务
            fixture.player.handleDataPacket(legacyPacket(fixture.player, true,
                    new CraftingTransferMaterialAction(air, stone, 0),
                    new SlotChangeAction(stonecutter, StonecutterInventory.INPUT_SLOT, stone, air)));
            assertNotNull(fixture.player.pendingCraft());

            fixture.player.handleDataPacket(legacyPacket(fixture.player, false,
                    new SlotChangeAction(fixture.uiInventory, UiContainerSlots.CREATED_ITEM_OUTPUT, air, stairs),
                    new SlotChangeAction(fixture.uiInventory, UiContainerSlots.CREATED_ITEM_OUTPUT, stairs, air),
                    new SlotChangeAction(fixture.inventory, 1, air, stairs)));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.logger, never()).logException(any());
            assertTrue(stonecutter.getItem(StonecutterInventory.INPUT_SLOT).isNull());
            assertTrue(stairs.equalsExact(fixture.inventory.getItem(1)));
        }
    }

    @Test
    void modernProtocol12630CraftingExceptionBreaksAndResyncsBothInventories() throws Exception {
        assertFalse(JavaItemUseRouting.usesLegacyInventoryHandler(MODERN_INVENTORY_PROTOCOL));
        try (CraftingFixture fixture = CraftingFixture.create(Player.CRAFTING_SMALL, RecipeTag.CRAFTING_TABLE, false)) {
            doReturn(MODERN_INVENTORY_PROTOCOL).when(fixture.player).getProtocol();

            CraftingTransaction pending = mock(CraftingTransaction.class);
            RuntimeException failure = new RuntimeException("simulated crafting failure");
            doThrow(failure).when(pending).addAction(any());
            fixture.player.pendingCraft(pending);

            NetworkInventoryAction takeResult = mock(NetworkInventoryAction.class);
            when(takeResult.createInventoryAction(fixture.player))
                    .thenReturn(new CraftingTakeResultAction(Item.get(Block.IRON_TRAPDOOR, 0, 1), Item.get(Item.AIR)));

            InventoryTransactionPacket12630 packet = new InventoryTransactionPacket12630();
            packet.transactionType = InventoryTransactionPacket12630.TYPE_NORMAL;
            packet.isCraftingPart = true;
            packet.actions = new NetworkInventoryAction[]{takeResult};

            assertDoesNotThrow(() -> fixture.player.handleDataPacket(packet));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.inventory).sendContents(fixture.player);
            verify(fixture.uiInventory).sendContents(fixture.player);
            verify(fixture.logger).logException(failure);
        }
    }

    @Test
    void cartographyAndLoomDoNotLeaveCraftingTransactionAndInterceptStrayCraftingActions() throws Exception {
        try (CraftingFixture fixture = CraftingFixture.create(Player.CRAFTING_CARTOGRAPHY, RecipeTag.CRAFTING_TABLE, false)) {
            Item map = Item.get(ItemID.EMPTY_MAP, 0, 1);
            Item air = Item.get(Item.AIR);
            PlayerUIComponent cartographyUi = mock(PlayerUIComponent.class);
            when(cartographyUi.canTakeResult(fixture.player)).thenReturn(true);
            when(cartographyUi.preTakeResult(fixture.player)).thenReturn(true);
            when(cartographyUi.onTakeResult(fixture.player, map)).thenReturn(true);

            // 1) 正常制图台 TakeResultAction 走 TYPE_NORMAL 执行，且不遗留 craftingTransaction
            InventoryTransactionPacket116 takeCartography = legacyPacket(fixture.player, true,
                    new TakeResultAction(map, air, cartographyUi),
                    new SlotChangeAction(fixture.inventory, 3, air, map));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(takeCartography));

            assertNull(fixture.player.pendingCraft());
            assertTrue(map.equalsExact(fixture.inventory.getItem(3)));
            verify(cartographyUi).onTakeResult(fixture.player, map);
            verify(fixture.logger, never()).logException(any());

            // 2) 非合成类型（织布机）若意外收到 CraftingTakeResultAction，拦截并回同步，绝不落入 TYPE_NORMAL 抛 OnlyCraftingTransactions
            fixture.player.craftingType = Player.CRAFTING_LOOM;
            InventoryTransactionPacket116 strayCraftingAction = legacyPacket(fixture.player, true,
                    new CraftingTakeResultAction(Item.get(Block.IRON_TRAPDOOR, 0, 1), air));
            assertDoesNotThrow(() -> fixture.player.handleDataPacket(strayCraftingAction));

            assertNull(fixture.player.pendingCraft());
            verify(fixture.inventory).sendContents(fixture.player);
            verify(fixture.uiInventory).sendContents(fixture.player);
        }
    }

    private static CraftingRecipe mockRecipe(RecipeTag tag, boolean requiresCraftingTable, Item result) {
        CraftingRecipe recipe = mock(CraftingRecipe.class);
        when(recipe.getTag()).thenReturn(tag);
        when(recipe.requiresCraftingTable()).thenReturn(requiresCraftingTable);
        when(recipe.getResultUnsafe()).thenReturn(result);
        when(recipe.getResult()).thenReturn(result.clone());
        return recipe;
    }

    private static InventoryTransactionPacket116 legacyPacket(
            ItemActionAdmissionTest.TestPlayer player,
            boolean isCraftingPart,
            InventoryAction... actions) {
        NetworkInventoryAction[] networkActions = new NetworkInventoryAction[actions.length];
        for (int i = 0; i < actions.length; i++) {
            NetworkInventoryAction na = mock(NetworkInventoryAction.class);
            when(na.createInventoryAction(player)).thenReturn(actions[i]);
            networkActions[i] = na;
        }
        InventoryTransactionPacket116 packet = new InventoryTransactionPacket116();
        packet.transactionType = InventoryTransactionPacket116.TYPE_NORMAL;
        packet.isCraftingPart = isCraftingPart;
        packet.actions = networkActions;
        return packet;
    }

    private static final class CraftingFixture implements AutoCloseable {
        final ItemActionAdmissionTest.TestPlayer player;
        final PlayerInventory inventory;
        final PlayerUIInventory uiInventory;
        final CraftingGrid craftingGrid;
        final CraftingManager craftingManager;
        final MainLogger logger;
        private final Server previousServerInstance;

        private CraftingFixture(
                ItemActionAdmissionTest.TestPlayer player,
                PlayerInventory inventory,
                PlayerUIInventory uiInventory,
                CraftingGrid craftingGrid,
                CraftingManager craftingManager,
                MainLogger logger,
                Server previousServerInstance) {
            this.player = player;
            this.inventory = inventory;
            this.uiInventory = uiInventory;
            this.craftingGrid = craftingGrid;
            this.craftingManager = craftingManager;
            this.logger = logger;
            this.previousServerInstance = previousServerInstance;
        }

        static CraftingFixture create(int craftingType, RecipeTag recipeTag, boolean bigGrid) throws Exception {
            ItemActionAdmissionTest.TestPlayer player = ItemActionAdmissionTest.player();
            player.isSynapseLogin = true;
            player.craftingType = craftingType;
            player.recipeTag = recipeTag;
            doReturn(775).when(player).getProtocol();
            doReturn(true).when(player).callPacketReceiveEvent(any());
            doReturn(true).when(player).isConnected();
            doReturn(true).when(player).isInitialized();
            doReturn(false).when(player).isServerAuthoritativeInventoryEnabled();
            doReturn(false).when(player).isSpectator();
            doNothing().when(player).setButtonText(any());

            MainLogger logger = mock(MainLogger.class);
            PluginManager pluginManager = mock(PluginManager.class);
            CraftingManager craftingManager = mock(CraftingManager.class);
            when(player.getServer().getLogger()).thenReturn(logger);
            when(player.getServer().getPluginManager()).thenReturn(pluginManager);
            when(player.getServer().getCraftingManager()).thenReturn(craftingManager);

            Field instanceField = Server.class.getDeclaredField("instance");
            instanceField.setAccessible(true);
            Server previous = (Server) instanceField.get(null);
            instanceField.set(null, player.getServer());

            PlayerInventory inventory = spy(new PlayerInventory(player));
            doNothing().when(inventory).sendContents(any(Player.class));
            doNothing().when(inventory).sendSlot(anyInt(), any(Player.class));
            player.useInventory(inventory);

            PlayerUIInventory uiInventory = spy(new PlayerUIInventory(player));
            doNothing().when(uiInventory).sendContents(any(Player.class));
            doNothing().when(uiInventory).sendSlot(anyInt(), any(Player.class));
            doReturn(uiInventory).when(player).getUIInventory();

            CraftingGrid grid = bigGrid ? uiInventory.getBigCraftingGrid() : uiInventory.getCraftingGrid();
            doReturn(grid).when(player).getCraftingGrid();

            return new CraftingFixture(player, inventory, uiInventory, grid, craftingManager, logger, previous);
        }

        @Override
        public void close() throws Exception {
            Field instanceField = Server.class.getDeclaredField("instance");
            instanceField.setAccessible(true);
            instanceField.set(null, previousServerInstance);
        }
    }
}
