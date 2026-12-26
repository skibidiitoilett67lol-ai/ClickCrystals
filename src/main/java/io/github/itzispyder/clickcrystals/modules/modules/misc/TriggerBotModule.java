package io.github.itzispyder.clickcrystals.modules.modules.misc;

import io.github.itzispyder.clickcrystals.modules.Categories;
import io.github.itzispyder.clickcrystals.modules.ModuleSetting;
import io.github.itzispyder.clickcrystals.modules.modules.ListenerModule;
import io.github.itzispyder.clickcrystals.modules.settings.SettingSection;
import io.github.itzispyder.clickcrystals.util.MinecraftEnvironment;
import io.github.itzispyder.clickcrystals.util.MotionPredictor;
import io.github.itzispyder.clickcrystals.util.minecraft.InteractionUtils;
import io.github.itzispyder.clickcrystals.util.minecraft.PlayerUtils;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public class TriggerBotModule extends ListenerModule {

    private static final float MACE_SMASH_MIN_FALL = 1.5f;
    private static final int MAX_PEARL_PREDICT_TICKS = 40;

    public TriggerBotModule() {
        super("trigger-bot", Categories.MISC, "Clicks for you when your crosshair is over a target");

        ClientTickEvents.END_CLIENT_TICK.register(client -> sampleTargets());
        LevelRenderEvents.START_MAIN.register(context -> decideFrame());
    }

    private final SettingSection scGeneral = getGeneralSection();
    public final ModuleSetting<TargetMode> targetMode = scGeneral.add(createEnumSetting(TargetMode.class)
            .name("targets")
            .description("Determines what is a valid target (HOSTILE includes players).")
            .def(TargetMode.HOSTILE)
            .build()
    );
    public final ModuleSetting<AttackItems> attackItems = scGeneral.add(createEnumSetting(AttackItems.class)
            .name("attack-with")
            .description("What you can attack with.")
            .def(AttackItems.WEAPONS_ONLY)
            .build()
    );
    public final ModuleSetting<CritMode> critMode = scGeneral.add(createEnumSetting(CritMode.class)
            .name("crit-mode")
            .description("Condition for an attack to be valid (HOLD_WHILE_RISING = will not attack when y-velocity is +ve).")
            .def(CritMode.HOLD_WHILE_RISING)
            .build()
    );
    public final ModuleSetting<Integer> whiffChance = scGeneral.add(createIntSetting()
            .name("whiff-chance-percent")
            .description("This is the chance it will attack when your crosshair is not over a target but is where a target was predicted to be X [ms] ago.")
            .def(20)
            .min(0)
            .max(100)
            .build()
    );
    public final ModuleSetting<Integer> reactionMs = scGeneral.add(createIntSetting()
            .name("reaction-time")
            .description("IDK how to explain this")
            .def(150)
            .min(0)
            .max(500)
            .build()
    );
    public final ModuleSetting<Integer> minCharge = scGeneral.add(createIntSetting()
            .name("min-attack-charge")
            .description("How charged an attack must be in order for the program to click (ignored when holding a mace and falling).")
            .def(100)
            .min(0)
            .max(100)
            .build()
    );
    public final ModuleSetting<Integer> trackRadius = scGeneral.add(createIntSetting()
            .name("track-radius")
            .description("Tracks the movement of all targets in this radius.")
            .def(128)
            .min(32)
            .max(256)
            .build()
    );

    private final MinecraftEnvironment env = new MinecraftEnvironment();
    private final Map<Integer, MotionPredictor.Track> tracks = new HashMap<>();
    private final Map<Integer, UUID> trackIdentity = new HashMap<>();
    private final Map<Integer, Integer> pearlOwners = new HashMap<>();
    private final Map<Integer, Long> pearlLandedAt = new HashMap<>();
    private Object lastLevel;
    private static final double TRACK_DROP_MARGIN = 8.0;
    private long lastFireGameTime = Long.MIN_VALUE;
    private boolean ghostEpisode = false;
    private boolean ghostArmed = false;

    private static final double EXPLOSION_THRUST = 0.5;
    private final MotionPredictor.Track selfTrack = new MotionPredictor.Track(20, env);
    private long tickCounter = 0;
    private long lastImpulseTick = Long.MIN_VALUE;
    private int lastHurtTime = 0;

    private static final int MAX_RISE_HOLD_TICKS = 14;
    private static final int MAX_JUMP_WAIT_TICKS = 4;
    private int riseHoldTicks = 0;
    private int jumpWaitTicks = 0;

    private void clearAll() {
        tracks.clear();
        trackIdentity.clear();
        pearlOwners.clear();
        pearlLandedAt.clear();
        selfTrack.clear();
        lastImpulseTick = Long.MIN_VALUE;
        riseHoldTicks = 0;
        jumpWaitTicks = 0;
    }

    private void sampleTargets() {
        if (!isEnabled() || PlayerUtils.invalid() || mc.level == null) {
            clearAll();
            lastLevel = null;
            return;
        }
        if (mc.level != lastLevel) {
            clearAll();
            lastLevel = mc.level;
        }
        sampleSelf();

        double r = trackRadius.getVal();
        double r2 = r * r;
        double drop2 = (r + TRACK_DROP_MARGIN) * (r + TRACK_DROP_MARGIN);
        Set<Integer> seen = new HashSet<>();
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof LivingEntity e) || e == mc.player) continue;
            double dist2 = mc.player.distanceToSqr(e);
            if (dist2 > drop2 || !isTrackable(e)) continue;

            int id = e.getId();
            UUID uuid = e.getUUID();
            MotionPredictor.Track track = tracks.get(id);
            if (track != null && !uuid.equals(trackIdentity.get(id))) {
                track = null;
            }
            if (track == null) {
                if (dist2 > r2) continue;
                track = new MotionPredictor.Track(20, env);
                track.setAnticipateTeleports(true);
                tracks.put(id, track);
                trackIdentity.put(id, uuid);
            } else {
                track.setAnticipateTeleports(true);
            }
            seen.add(id);
            flagPearlTeleport(id, track, e);
            track.push(sampleOf(e));
        }
        tracks.keySet().retainAll(seen);
        trackIdentity.keySet().retainAll(seen);

        samplePearls();
    }

    private MotionPredictor.Sample sampleOf(Entity e) {
        MotionPredictor.V3 pos = new MotionPredictor.V3(e.getX(), e.getY(), e.getZ());
        double w = e.getBbWidth(), h = e.getBbHeight();
        return new MotionPredictor.Sample(pos, e.onGround(), env.surface(pos, w, h), w, h, e.isShiftKeyDown());
    }

    private void samplePearls() {
        Map<Integer, Integer> now = new HashMap<>();
        Set<Integer> scheduledOwners = new HashSet<>();

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!isPearl(entity) || !(entity instanceof Projectile pearl)) continue;
            Entity owner = pearl.getOwner();
            if (owner == null) continue;
            int ownerId = owner.getId();
            now.put(pearl.getId(), ownerId);

            MotionPredictor.Track track = tracks.get(ownerId);
            if (track == null) continue;

            MinecraftEnvironment.Impact impact = env.predictPearl(pearl, MAX_PEARL_PREDICT_TICKS);
            if (impact != null && hasLineOfSightToLanding(impact.pos())) {
                long landTick = track.currentTick() + impact.ticks();
                track.scheduleTeleport(pearl.getId(), landTick, impact.pos());
                scheduledOwners.add(ownerId);
            } else {
                track.cancelTeleport(pearl.getId());
            }
        }

        for (Map.Entry<Integer, Integer> old : pearlOwners.entrySet()) {
            int pearlId = old.getKey();
            int ownerId = old.getValue();
            MotionPredictor.Track track = tracks.get(ownerId);
            if (track != null) {
                track.cancelTeleport(pearlId);
            }
            if (!now.containsKey(pearlId)) {
                pearlLandedAt.put(ownerId, tickCounter);
            }
        }
        pearlOwners.clear();
        pearlOwners.putAll(now);
    }

    private boolean hasLineOfSightToLanding(MotionPredictor.V3 landing) {
        if (mc.player == null || mc.level == null) return false;
        Vec3 eye = mc.player.getEyePosition(1.0f);
        Vec3 target = new Vec3(landing.x(), landing.y() + 0.25, landing.z());
        double maxDist = trackRadius.getVal() + TRACK_DROP_MARGIN;
        if (eye.distanceToSqr(target) > maxDist * maxDist) return false;

        BlockHitResult hit = mc.level.clip(new ClipContext(
                eye, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
        if (hit.getType() == HitResult.Type.MISS) return true;
        return hit.getLocation().distanceToSqr(target) <= 0.35 * 0.35;
    }

    private static boolean isPearl(Entity e) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equals("ender_pearl");
    }

    private void flagPearlTeleport(int id, MotionPredictor.Track track, Entity e) {
        Long landed = pearlLandedAt.get(id);
        if (landed == null) return;
        if (tickCounter - landed > 3) {
            pearlLandedAt.remove(id);
            return;
        }
        MotionPredictor.V3 last = track.latestPos();
        if (last == null) return;
        double dx = e.getX() - last.x(), dy = e.getY() - last.y(), dz = e.getZ() - last.z();
        if (dx * dx + dy * dy + dz * dz > 1.0) {
            track.flagDiscontinuity();
            pearlLandedAt.remove(id);
        }
    }

    private void sampleSelf() {
        var p = mc.player;
        MotionPredictor.V3 pos = new MotionPredictor.V3(p.getX(), p.getY(), p.getZ());

        MotionPredictor.V3 last = selfTrack.latestPos();
        if (last != null && Math.hypot(pos.x() - last.x(), pos.z() - last.z()) > 8.0) {
            selfTrack.clear();
            lastImpulseTick = Long.MIN_VALUE;
        }

        flagPearlTeleport(p.getId(), selfTrack, p);
        selfTrack.push(sampleOf(p));
        tickCounter++;

        boolean critHere = critPossibleHere(p);
        riseHoldTicks = (critHere && !p.onGround() && p.fallDistance <= 0) ? riseHoldTicks + 1 : 0;
        jumpWaitTicks = (critHere && p.onGround() && mc.options.keyJump.isDown()) ? jumpWaitTicks + 1 : 0;

        boolean hurtEdge = p.hurtTime > lastHurtTime;
        lastHurtTime = p.hurtTime;
        boolean spike = selfTrack.latestThrustHorizontal() > EXPLOSION_THRUST;
        if (hurtEdge || spike) {
            lastImpulseTick = tickCounter;
        }
    }

    private void decideFrame() {
        if (!isEnabled() || PlayerUtils.invalid() || mc.level == null || mc.gui.screen() != null)
            return;
        if (PlayerUtils.player().isSpectator())
            return;
        if (isBlockingWithShield())
            return;

        long gameTime = mc.level.getGameTime();
        if (gameTime == lastFireGameTime)
            return;

        Player p = mc.player;
        float charge = p.getAttackStrengthScale(0.5f);
        if (!canBypassCharge(p) && charge < minCharge.getVal() / 100.0f) return;
        if (!heldItemAllowed()) return;
        if (!critGateAllows()) return;

        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        Vec3 eye = p.getEyePosition(partial);
        Vec3 look = p.getViewVector(partial);

        double delayTicks = reactionMs.getVal() / MotionPredictor.MS_PER_TICK;
        double ageTicks = (tickCounter - lastImpulseTick) + partial;
        if (lastImpulseTick != Long.MIN_VALUE && ageTicks < delayTicks + 1.0) {
            MotionPredictor.V3 shift = selfTrack.impulseShift(delayTicks, partial);
            if (shift != null) eye = eye.add(shift.x(), shift.y(), shift.z());
        }
        MotionPredictor.V3 eyeV = new MotionPredictor.V3(eye.x, eye.y, eye.z);
        MotionPredictor.V3 lookV = new MotionPredictor.V3(look.x, look.y, look.z);
        double reach = p.entityInteractionRange();

        Entity target = landingTarget(reach);
        if (target != null) {
            ghostEpisode = false;
            MotionPredictor.Track track = tracks.get(target.getId());
            if (track != null && believesOn(target, track, eyeV, lookV, reach, partial)) {
                lastFireGameTime = gameTime;
                InteractionUtils.leftClick();
            }
            return;
        }

        if (whiffChance.getVal() <= 0) {
            ghostEpisode = false;
            return;
        }
        double blockDist = (mc.hitResult != null && mc.hitResult.getType() == HitResult.Type.BLOCK)
                ? mc.hitResult.getLocation().distanceTo(eye) : Double.POSITIVE_INFINITY;
        if (!ghostPresent(eyeV, lookV, reach, partial, blockDist)) {
            ghostEpisode = false;
            return;
        }
        if (!ghostEpisode) {
            ghostEpisode = true;
            ghostArmed = ThreadLocalRandom.current().nextInt(100) < whiffChance.getVal();
        }
        if (ghostArmed) {
            ghostArmed = false;
            lastFireGameTime = gameTime;
            InteractionUtils.leftClick();
        }
    }

    private Entity landingTarget(double reach) {
        Vec3 eye = mc.player.getEyePosition(1.0f);
        Vec3 look = mc.player.getViewVector(1.0f);
        MotionPredictor.V3 eyeV = new MotionPredictor.V3(eye.x, eye.y, eye.z);
        MotionPredictor.V3 lookV = new MotionPredictor.V3(look.x, look.y, look.z);

        Entity best = null;
        double bestDist = reach;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e == mc.player || e.isSpectator() || !e.isPickable()) continue;
            MotionPredictor.V3 pos = new MotionPredictor.V3(e.getX(), e.getY(), e.getZ());
            double d = MotionPredictor.rayBox(eyeV, lookV, MotionPredictor.Box.around(pos, e.getBbWidth(), e.getBbHeight(), 0.0));
            if (Double.isNaN(d) || d > bestDist) continue;
            best = e;
            bestDist = d;
        }
        if (best == null || !isValidTarget(best)) return null;

        BlockHitResult wall = mc.level.clip(new ClipContext(eye, eye.add(look.scale(bestDist)),
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
        return wall.getType() == HitResult.Type.MISS ? best : null;
    }

    private boolean canBypassCharge(Player p) {
        return p.getMainHandItem().is(Items.MACE)
                && !p.onGround()
                && !p.isFallFlying()
                && p.fallDistance > MACE_SMASH_MIN_FALL;
    }

    private boolean believesOn(Entity e, MotionPredictor.Track track, MotionPredictor.V3 eye,
                               MotionPredictor.V3 look, double reach, float partial) {
        return MotionPredictor.believesOnTargetAt(eye, look, reach, track, reactionMs.getVal(), partial,
                e.getBbWidth(), e.getBbHeight(), 0.0);
    }

    private boolean ghostPresent(MotionPredictor.V3 eye, MotionPredictor.V3 look, double reach,
                                 float partial, double blockDist) {
        double near = reach + 3.0;
        double near2 = near * near;
        double delayTicks = reactionMs.getVal() / MotionPredictor.MS_PER_TICK;

        for (Map.Entry<Integer, MotionPredictor.Track> entry : tracks.entrySet()) {
            MotionPredictor.Track track = entry.getValue();
            MotionPredictor.V3 real = track.latestPos();
            if (real == null) continue;
            double dx = real.x() - eye.x(), dy = real.y() - eye.y(), dz = real.z() - eye.z();
            if (dx * dx + dy * dy + dz * dz > near2) continue;

            Entity e = mc.level.getEntity(entry.getKey());
            if (e == null || !isValidTarget(e)) continue;
            double w = e.getBbWidth(), h = e.getBbHeight();

            double realHit = MotionPredictor.rayBox(eye, look, MotionPredictor.Box.around(real, w, h, 0.0));
            if (!Double.isNaN(realHit) && realHit <= reach) continue;

            MotionPredictor.V3 believed = track.believedPosAt(delayTicks, partial);
            if (believed == null) continue;
            double bh = track.believedHeight(delayTicks, h);
            double d = MotionPredictor.rayBox(eye, look, MotionPredictor.Box.around(believed, w, bh, 0.0));
            if (Double.isNaN(d) || d > reach) continue;
            if (d > blockDist) continue;
            return true;
        }
        return false;
    }

    private boolean heldItemAllowed() {
        return attackItems.getVal() == AttackItems.ANYTHING || isWeapon(mc.player.getMainHandItem());
    }

    private static boolean isWeapon(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (stack.is(ItemTags.SWORDS) || stack.is(ItemTags.AXES)) return true;
        if (stack.is(Items.MACE) || stack.is(Items.TRIDENT)) return true;
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("spear");
    }

    private boolean critGateAllows() {
        CritMode mode = critMode.getVal();
        if (mode == CritMode.OFF)
            return true;

        Player p = mc.player;
        boolean critPossible = critPossibleHere(p);

        if (mode == CritMode.CRITS_ONLY)
            return critPossible && !p.onGround() && p.fallDistance > 0;

        if (!critPossible) return true;
        if (p.onGround()) {
            boolean jumpPending = mc.options.keyJump.isDown() && jumpWaitTicks <= MAX_JUMP_WAIT_TICKS;
            return !jumpPending;
        }
        if (p.fallDistance > 0) return true;
        return riseHoldTicks > MAX_RISE_HOLD_TICKS;
    }

    private boolean critPossibleHere(Player p) {
        if (p.isInWater() || p.isInLava() || p.onClimbable() || p.isPassenger()) return false;
        if (p.isSprinting() || p.isFallFlying() || p.getAbilities().flying) return false;
        if (p.hasEffect(MobEffects.BLINDNESS) || p.hasEffect(MobEffects.SLOW_FALLING) || p.hasEffect(MobEffects.LEVITATION))
            return false;
        return !stuckInWeb(p);
    }

    private boolean stuckInWeb(Player p) {
        AABB box = p.getBoundingBox().deflate(1.0E-7);
        for (BlockPos pos : BlockPos.betweenClosed(box)) {
            var state = mc.level.getBlockState(pos);
            if (state.is(Blocks.COBWEB) || state.is(Blocks.SWEET_BERRY_BUSH))
                return true;
        }
        return false;
    }

    private boolean isTrackable(LivingEntity e) {
        if (!e.isAlive() || e.isSpectator()) return false;
        return switch (targetMode.getVal()) {
            case ALL -> true;
            case HOSTILE -> e instanceof Mob || e instanceof Player;
            case PLAYERS -> e instanceof Player;
        };
    }

    private boolean isValidTarget(Entity e) {
        if (e == mc.player || !(e instanceof LivingEntity le) || !isTrackable(le)) return false;
        if (targetMode.getVal() != TargetMode.HOSTILE) return true;
        return e instanceof Player || e instanceof Enemy || (e instanceof Mob m && m.isAggressive());
    }

    private boolean isBlockingWithShield() {
        Player p = mc.player;
        if (p.isBlocking()) return true;
        return p.isUsingItem() && p.getUseItem().is(Items.SHIELD);
    }

    public enum TargetMode {
        ALL,
        HOSTILE,
        PLAYERS
    }

    public enum AttackItems {
        ANYTHING,
        WEAPONS_ONLY
    }

    public enum CritMode {
        OFF,
        HOLD_WHILE_RISING,
        CRITS_ONLY
    }
}