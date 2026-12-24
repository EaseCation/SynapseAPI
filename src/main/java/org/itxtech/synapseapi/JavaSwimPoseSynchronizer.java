package org.itxtech.synapseapi;

import cn.nukkit.AdventureSettings;
import cn.nukkit.block.Block;
import cn.nukkit.block.BlockLiquid;
import cn.nukkit.event.player.PlayerToggleSwimEvent;
import cn.nukkit.level.Level;
import cn.nukkit.math.AxisAlignedBB;
import cn.nukkit.math.Mth;
import cn.nukkit.math.SimpleAxisAlignedBB;

import javax.annotation.Nullable;

/**
 * 为通过 ViaProxy/ViaBedrock 接入的 Java 客户端同步服务端泳姿（DATA_FLAG_SWIMMING）。
 * <p>
 * Java 原版协议不发送开始/停止游泳数据包，而是由服务端按疾跑、入水与 1 格高头顶碰撞箱推导泳姿与低姿。
 * 本同步器仅对 {@code player.isJavaClient()} 生效，不改变基岩客户端原有 {@code START_SWIMMING}/{@code STOP_SWIMMING} 路径，
 * 且仅回收由本同步器开启的泳姿，不干扰外部插件主动设置的游泳状态（例如大厅无重力空中游泳）。
 */
final class JavaSwimPoseSynchronizer {

    private static final float LOW_POSE_HEIGHT = 0.6f;
    private static final float STANDING_HEIGHT = 1.8f;
    private static final float SNEAKING_HEIGHT_MODERN = 1.49f;
    private static final float SNEAKING_HEIGHT_LEGACY = 1.65f;
    private static final double POSE_BOX_EPS = 1.0e-3;
    private static final double FLUID_SURFACE_OFFSET = 0.1111111;

    private JavaSwimPoseSynchronizer() {
    }

    /**
     * 按当前已提交坐标与输入标志同步一次 Java 客户端的服务端泳姿。
     *
     * @param requireInputContinuation 若处于输入包处理流程内，调用事件后需按 {@code canContinueInputState()} 决定是否继续后续动作
     * @return 若调用方可以继续当前流程则返回 {@code true}
     */
    static boolean sync(SynapsePlayer116 player, boolean requireInputContinuation) {
        if (!player.isJavaClient()) {
            player.setJavaDerivedSwimming(false);
            return true;
        }
        Level level = player.getLevel();
        if (!player.isOnline() || !player.isAlive() || !player.spawned || level == null) {
            player.setJavaDerivedSwimming(false);
            return true;
        }
        if (player.hasPendingTeleport()) {
            return true;
        }

        boolean currentlySwimming = player.isSwimming();
        if (!currentlySwimming) {
            player.setJavaDerivedSwimming(false);
        }

        if (isDisallowedState(player)) {
            if (currentlySwimming && player.isJavaDerivedSwimming()) {
                return applySwimming(player, false, requireInputContinuation);
            }
            return true;
        }

        float scale = player.getScale();
        if (!(scale > 0f) || !Float.isFinite(scale)) {
            return true;
        }

        AxisAlignedBB lowBox = poseBox(player, scale, LOW_POSE_HEIGHT * scale, POSE_BOX_EPS);
        if (!currentlySwimming) {
            if (shouldEnterSwimming(player, level, scale, lowBox)) {
                return applySwimming(player, true, requireInputContinuation);
            }
            return true;
        }

        if (!player.isJavaDerivedSwimming()) {
            return true;
        }

        if (!shouldKeepSwimming(player, level, scale, lowBox)) {
            return applySwimming(player, false, requireInputContinuation);
        }
        return true;
    }

    private static boolean isDisallowedState(SynapsePlayer116 player) {
        AdventureSettings settings = player.getAdventureSettings();
        boolean flying = settings != null && settings.get(AdventureSettings.Type.FLYING);
        return player.riding != null
                || player.isSpectator()
                || player.isSleeping()
                || player.isGliding()
                || flying;
    }

    private static boolean shouldEnterSwimming(SynapsePlayer116 player, Level level, float scale, AxisAlignedBB lowBox) {
        if (!player.isSprinting()) {
            return false;
        }
        if (!touchesWater(level, lowBox)) {
            return false;
        }
        double currentEyeY = player.y + player.getEyeHeight() * scale;
        if (isPointInWater(level, player.x, currentEyeY, player.z)) {
            return true;
        }
        return isConstrainedToLowPose(player, level, scale, lowBox);
    }

    private static boolean shouldKeepSwimming(SynapsePlayer116 player, Level level, float scale, AxisAlignedBB lowBox) {
        if (player.isSprinting() && touchesWater(level, lowBox)) {
            return true;
        }
        // 在 1 格高受限空间内松开疾跑（如水拆方块/拆床）：若未由独立趴下态维持低姿，则保持泳姿避免高度回弹到 1.8f 触发窒息。
        return !player.isCrawling() && isConstrainedToLowPose(player, level, scale, lowBox);
    }

    private static boolean applySwimming(SynapsePlayer116 player, boolean targetSwimming, boolean requireInputContinuation) {
        PlayerToggleSwimEvent event = new PlayerToggleSwimEvent(player, targetSwimming);
        player.getServer().getPluginManager().callEvent(event);
        if (requireInputContinuation) {
            if (!player.canContinueInputState()) {
                player.setJavaDerivedSwimming(player.isSwimming() && player.isJavaDerivedSwimming());
                return false;
            }
        } else if (!player.isOnline() || !player.isAlive() || !player.spawned || player.getLevel() == null) {
            player.setJavaDerivedSwimming(false);
            return false;
        }

        if (event.isCancelled()) {
            if (!targetSwimming) {
                player.setJavaDerivedSwimming(player.isSwimming());
            }
            return true;
        }

        player.setSwimming(targetSwimming);
        player.setJavaDerivedSwimming(targetSwimming && player.isSwimming());
        return !requireInputContinuation || player.canContinueInputState();
    }

    private static boolean isConstrainedToLowPose(SynapsePlayer116 player, Level level, float scale, AxisAlignedBB lowBox) {
        if (hasBlockCollision(level, lowBox)) {
            return false;
        }
        float sneakingHeight = (player.getProtocol() < 594 ? SNEAKING_HEIGHT_LEGACY : SNEAKING_HEIGHT_MODERN) * scale;
        AxisAlignedBB sneakingBox = poseBox(player, scale, sneakingHeight, POSE_BOX_EPS);
        if (!hasBlockCollision(level, sneakingBox)) {
            return false;
        }
        AxisAlignedBB standingBox = poseBox(player, scale, STANDING_HEIGHT * scale, POSE_BOX_EPS);
        return hasBlockCollision(level, standingBox);
    }

    private static AxisAlignedBB poseBox(SynapsePlayer116 player, float scale, float height, double eps) {
        double radius = (player.getWidth() * scale) / 2.0;
        double epsX = eps > 0.0 ? Math.min(eps, radius * 0.25) : 0.0;
        double epsY = eps > 0.0 ? Math.min(eps, height * 0.25) : 0.0;
        return new SimpleAxisAlignedBB(
                player.x - radius + epsX,
                player.y + epsY,
                player.z - radius + epsX,
                player.x + radius - epsX,
                player.y + height - epsY,
                player.z + radius - epsX
        );
    }

    private static boolean hasBlockCollision(Level level, AxisAlignedBB bb) {
        int minX = Mth.floor(bb.getMinX());
        int minY = Mth.floor(bb.getMinY());
        int minZ = Mth.floor(bb.getMinZ());
        int maxX = Mth.floor(bb.getMaxX());
        int maxY = Mth.floor(bb.getMaxY());
        int maxZ = Mth.floor(bb.getMaxZ());

        for (int z = minZ; z <= maxZ; ++z) {
            for (int x = minX; x <= maxX; ++x) {
                for (int y = minY; y <= maxY; ++y) {
                    Block block = level.getBlock(x, y, z, false);
                    if (block != null && !block.canPassThrough() && block.collide(bb)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean touchesWater(Level level, AxisAlignedBB bb) {
        int minX = Mth.floor(bb.getMinX());
        int minY = Mth.floor(bb.getMinY());
        int minZ = Mth.floor(bb.getMinZ());
        int maxX = Mth.floor(bb.getMaxX());
        int maxY = Mth.floor(bb.getMaxY());
        int maxZ = Mth.floor(bb.getMaxZ());

        for (int z = minZ; z <= maxZ; ++z) {
            for (int x = minX; x <= maxX; ++x) {
                for (int y = minY; y <= maxY; ++y) {
                    double surfaceY = waterSurfaceY(level, x, y, z);
                    if (!Double.isNaN(surfaceY) && bb.getMinY() < surfaceY && bb.getMaxY() > y) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isPointInWater(Level level, double x, double y, double z) {
        int bx = Mth.floor(x);
        int by = Mth.floor(y);
        int bz = Mth.floor(z);
        double surfaceY = waterSurfaceY(level, bx, by, bz);
        return !Double.isNaN(surfaceY) && y < surfaceY;
    }

    private static double waterSurfaceY(Level level, int bx, int by, int bz) {
        Block water = resolveWaterBlock(level, bx, by, bz);
        if (water == null) {
            return Double.NaN;
        }
        if (resolveWaterBlock(level, bx, by + 1, bz) != null) {
            return by + 1.0;
        }
        if (water instanceof BlockLiquid liquid) {
            double surface = (by + 1.0) - (liquid.getFluidHeightPercent() - FLUID_SURFACE_OFFSET);
            return Math.min(by + 1.0, Math.max(by, surface));
        }
        return by + 1.0;
    }

    @Nullable
    private static Block resolveWaterBlock(Level level, int bx, int by, int bz) {
        Block block = level.getBlock(0, bx, by, bz, false);
        if (block == null) {
            return null;
        }
        if (block.isWater()) {
            return block;
        }
        if (!block.isAir() && block.canContainWater()) {
            Block extra = level.getExtraBlock(bx, by, bz, false);
            if (extra != null && extra.isWater()) {
                return extra;
            }
        }
        return null;
    }
}
