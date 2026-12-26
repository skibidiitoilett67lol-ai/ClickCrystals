package io.github.itzispyder.clickcrystals.util;

import io.github.itzispyder.clickcrystals.util.MotionPredictor.Medium;
import io.github.itzispyder.clickcrystals.util.MotionPredictor.Surface;
import io.github.itzispyder.clickcrystals.util.MotionPredictor.V3;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;

public final class MinecraftEnvironment implements MotionPredictor.Environment {

    private static final V3 COBWEB = new V3(0.25, 0.05, 0.25);
    private static final V3 BERRY_BUSH = new V3(0.8, 0.75, 0.8);
    private static final int MAX_SPAN = 12;

    public record Impact(int ticks, V3 pos) {}

    @Override
    public void solids(double[] r, List<double[]> out) {
        Level level = Minecraft.getInstance().level;
        if (level == null) return;
        int x0 = (int) Math.floor(r[0]), y0 = (int) Math.floor(r[1]), z0 = (int) Math.floor(r[2]);
        int x1 = Math.min((int) Math.floor(r[3]), x0 + MAX_SPAN);
        int y1 = Math.min((int) Math.floor(r[4]), y0 + MAX_SPAN);
        int z1 = Math.min((int) Math.floor(r[5]), z0 + MAX_SPAN);

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    pos.set(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) continue;
                    VoxelShape shape = state.getCollisionShape(level, pos);
                    if (shape.isEmpty()) continue;
                    for (AABB b : shape.toAabbs()) {
                        out.add(new double[]{b.minX + x, b.minY + y, b.minZ + z, b.maxX + x, b.maxY + y, b.maxZ + z});
                    }
                }
            }
        }
    }

    @Override
    public Surface surface(V3 feet, double width, double height) {
        Level level = Minecraft.getInstance().level;
        if (level == null) return Surface.DEFAULT;

        double hw = width / 2.0;
        AABB box = new AABB(feet.x() - hw, feet.y(), feet.z() - hw, feet.x() + hw, feet.y() + height, feet.z() + hw).deflate(1.0E-3);

        V3 stuck = null;
        boolean water = false, lava = false;
        for (BlockPos p : BlockPos.betweenClosed(box)) {
            BlockState state = level.getBlockState(p);
            if (state.is(Blocks.COBWEB)) stuck = COBWEB;
            else if (state.is(Blocks.SWEET_BERRY_BUSH) && stuck == null) stuck = BERRY_BUSH;

            FluidState fluid = state.getFluidState();
            if (!fluid.isEmpty() && p.getY() + fluid.getHeight(level, p) > box.minY) {
                if (fluid.is(FluidTags.WATER)) water = true;
                else if (fluid.is(FluidTags.LAVA)) lava = true;
            }
        }

        BlockPos at = BlockPos.containing(feet.x(), feet.y(), feet.z());
        BlockPos below = BlockPos.containing(feet.x(), feet.y() - 0.500001, feet.z());
        BlockState atState = level.getBlockState(at);
        BlockState belowState = level.getBlockState(below);

        double speed = atState.getBlock().getSpeedFactor();
        if (speed == 1.0 && !atState.is(Blocks.WATER) && !atState.is(Blocks.BUBBLE_COLUMN)) {
            speed = belowState.getBlock().getSpeedFactor();
        }

        Medium medium = water ? Medium.WATER : lava ? Medium.LAVA : atState.is(BlockTags.CLIMBABLE) ? Medium.CLIMBING : Medium.AIR;
        return new Surface(belowState.getBlock().getFriction(), speed, medium, stuck);
    }

    public Impact predictPearl(Entity pearl, int maxTicks) {
        Level level = Minecraft.getInstance().level;
        if (level == null) return null;

        Vec3 p = pearl.position(), v = pearl.getDeltaMovement();
        for (int t = 1; t <= maxTicks; t++) {
            Vec3 next = p.add(v);
            BlockHitResult hit = level.clip(new ClipContext(p, next, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, pearl));
            if (hit.getType() != HitResult.Type.MISS) {
                Vec3 l = hit.getLocation();
                return new Impact(t, new V3(l.x, l.y, l.z));
            }
            boolean inWater = level.getFluidState(BlockPos.containing(next)).is(FluidTags.WATER);
            v = v.scale(inWater ? 0.8 : 0.99).subtract(0.0, 0.03, 0.0);
            p = next;
            if (p.y < -1024) return null;
        }
        return null;
    }
}