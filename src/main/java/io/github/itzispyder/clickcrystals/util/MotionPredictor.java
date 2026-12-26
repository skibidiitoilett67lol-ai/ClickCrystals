package io.github.itzispyder.clickcrystals.util;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class MotionPredictor {

    public static final double GRAVITY = 0.08, VERTICAL_DRAG = 0.98, AIR_FRICTION = 0.91;
    public static final double MS_PER_TICK = 50.0;

    public static final double MAX_INPUT_THRUST = 0.25;
    public static final double STEP_HEIGHT = 0.6;
    public static final double TELEPORT_HORIZONTAL = 2.5, TELEPORT_VERTICAL = 4.5;

    private static final double EPS = 1.0E-7;
    private static final int THRUST_WINDOW = 3;
    private static final double STRENGTH_CAP = 2.5;
    private static final int MAX_PREDICT_STEPS = 40;
    private static final double BLOCKED_MOVE = 0.01, BLOCKED_CARRY = 0.04;
    private static final double AIR_ACCEL = 0.02;

    private MotionPredictor() {}


    public record V3(double x, double y, double z) {
        public static final V3 ZERO = new V3(0, 0, 0);
        public V3 add(V3 o)       { return new V3(x + o.x, y + o.y, z + o.z); }
        public V3 sub(V3 o)       { return new V3(x - o.x, y - o.y, z - o.z); }
        public V3 scale(double s)   { return new V3(x * s, y * s, z * s); }
        public V3 lerp(V3 o, double t) { return add(o.sub(this).scale(t)); }
        public double horizontal() { return Math.hypot(x, z); }
    }

    public enum Medium { AIR, WATER, LAVA, CLIMBING }

    public record Surface(double blockFriction, double speedFactor, Medium medium, V3 stuck) {
        public static final Surface DEFAULT = new Surface(0.6, 1.0, Medium.AIR, null);
    }

    public record Sample(V3 pos, boolean onGround, Surface surface, double width, double height,
                         boolean sneaking, boolean discontinuity) {
        public Sample(V3 pos, boolean onGround, Surface surface, double width, double height, boolean sneaking) {
            this(pos, onGround, surface, width, height, sneaking, false);
        }
        Sample withDiscontinuity(boolean d) {
            return new Sample(pos, onGround, surface, width, height, sneaking, d);
        }
    }

    public record Box(V3 min, V3 max) {
        public static Box around(V3 feet, double width, double height, double margin) {
            double hw = width / 2 + margin;
            return new Box(new V3(feet.x() - hw, feet.y() - margin, feet.z() - hw),
                    new V3(feet.x() + hw, feet.y() + height + margin, feet.z() + hw));
        }
    }

    public record Teleport(long visibleFromTick, long landTick, V3 dest) {}

    public interface Environment {
        void solids(double[] region, List<double[]> out);

        Surface surface(V3 feet, double width, double height);

        Environment OPEN = new Environment() {
            public void solids(double[] region, List<double[]> out) {}
            public Surface surface(V3 feet, double width, double height) { return Surface.DEFAULT; }
        };
    }


    public static double frictionOnly(Surface s, boolean onGround) {
        return switch (s.medium()) {
            case WATER -> 0.8;
            case LAVA -> 0.5;
            default -> (onGround ? s.blockFriction() : 1.0) * AIR_FRICTION;
        };
    }

    public static double baseAccel(Surface s, boolean onGround) {
        if (s.medium() == Medium.AIR && onGround) {
            double f = s.blockFriction();
            return 0.1 * (0.216 / (f * f * f));
        }
        return AIR_ACCEL;
    }

    private static double verticalCarry(Medium m, double vy) {
        return switch (m) {
            case WATER -> vy * 0.8 - 0.02;
            case LAVA -> vy * 0.5 - 0.02;
            case CLIMBING -> vy >= 0 ? vy : Math.max((vy - GRAVITY) * VERTICAL_DRAG, -0.15);
            default -> (vy - GRAVITY) * VERTICAL_DRAG;
        };
    }

    private static final double FALL_CARRY = (0.0 - GRAVITY) * VERTICAL_DRAG;

    public record MoveResult(V3 delta, boolean hitX, boolean hitY, boolean hitZ, boolean onGround) {}

    private static double[] boxOf(V3 feet, double w, double h) {
        double hw = w / 2;
        return new double[]{feet.x() - hw, feet.y(), feet.z() - hw, feet.x() + hw, feet.y() + h, feet.z() + hw};
    }

    private static double[] shifted(double[] b, double dx, double dy, double dz) {
        return new double[]{b[0] + dx, b[1] + dy, b[2] + dz, b[3] + dx, b[4] + dy, b[5] + dz};
    }

    private static double[] expanded(double[] b, double dx, double dy, double dz) {
        double[] r = b.clone();
        if (dx < 0) r[0] += dx; else r[3] += dx;
        if (dy < 0) r[1] += dy; else r[4] += dy;
        if (dz < 0) r[2] += dz; else r[5] += dz;
        return r;
    }

    private static boolean free(double[] b, List<double[]> solids) {
        for (double[] s : solids) {
            if (b[3] > s[0] + EPS && b[0] < s[3] - EPS
                    && b[4] > s[1] + EPS && b[1] < s[4] - EPS
                    && b[5] > s[2] + EPS && b[2] < s[5] - EPS) return false;
        }
        return true;
    }

    private static double clip(int axis, double[] b, List<double[]> solids, double d) {
        if (d == 0) return 0;
        int a1 = (axis + 1) % 3, a2 = (axis + 2) % 3;
        for (double[] s : solids) {
            if (b[a1 + 3] - EPS <= s[a1] || b[a1] + EPS >= s[a1 + 3]) continue;
            if (b[a2 + 3] - EPS <= s[a2] || b[a2] + EPS >= s[a2 + 3]) continue;
            if (d > 0 && s[axis] >= b[axis + 3] - EPS) d = Math.min(d, s[axis] - b[axis + 3]);
            else if (d < 0 && s[axis + 3] <= b[axis] + EPS) d = Math.max(d, s[axis + 3] - b[axis]);
        }
        return d;
    }

    private static double[] resolve(double[] box, double mx, double my, double mz, List<double[]> solids) {
        double[] b = box.clone();
        double[] r = new double[3];
        r[1] = clip(1, b, solids, my);
        b[1] += r[1]; b[4] += r[1];
        if (Math.abs(mx) >= Math.abs(mz)) {
            r[0] = clip(0, b, solids, mx);
            b[0] += r[0]; b[3] += r[0];
            r[2] = clip(2, b, solids, mz);
        } else {
            r[2] = clip(2, b, solids, mz);
            b[2] += r[2]; b[5] += r[2];
            r[0] = clip(0, b, solids, mx);
        }
        return r;
    }

    private static double h2(double[] v) { return v[0] * v[0] + v[2] * v[2]; }

    private static double[] collide(double[] box, double mx, double my, double mz, List<double[]> solids, boolean onGround) {
        double[] res = resolve(box, mx, my, mz, solids);
        boolean xDiff = Math.abs(res[0] - mx) > EPS, yDiff = Math.abs(res[1] - my) > EPS, zDiff = Math.abs(res[2] - mz) > EPS;
        boolean grounded = onGround || (yDiff && my < 0);
        if (grounded && (xDiff || zDiff)) {
            double[] s1 = resolve(box, mx, STEP_HEIGHT, mz, solids);
            double[] up = resolve(expanded(box, mx, 0, mz), 0, STEP_HEIGHT, 0, solids);
            if (up[1] < STEP_HEIGHT) {
                double[] s3 = resolve(shifted(box, up[0], up[1], up[2]), mx, 0, mz, solids);
                s3 = new double[]{s3[0] + up[0], s3[1] + up[1], s3[2] + up[2]};
                if (h2(s3) > h2(s1)) s1 = s3;
            }
            if (h2(s1) > h2(res)) {
                double[] down = resolve(shifted(box, s1[0], s1[1], s1[2]), 0, -s1[1] + my, 0, solids);
                return new double[]{s1[0] + down[0], s1[1] + down[1], s1[2] + down[2]};
            }
        }
        return res;
    }

    private static double[] backOffEdge(double[] box, double mx, double mz, List<double[]> solids) {
        double x = mx, z = mz;
        final double d = 0.05;
        while (x != 0 && free(shifted(box, x, -STEP_HEIGHT, 0), solids)) x = Math.abs(x) < d ? 0 : x - Math.copySign(d, x);
        while (z != 0 && free(shifted(box, 0, -STEP_HEIGHT, z), solids)) z = Math.abs(z) < d ? 0 : z - Math.copySign(d, z);
        while (x != 0 && z != 0 && free(shifted(box, x, -STEP_HEIGHT, z), solids)) {
            x = Math.abs(x) < d ? 0 : x - Math.copySign(d, x);
            z = Math.abs(z) < d ? 0 : z - Math.copySign(d, z);
        }
        return new double[]{x, z};
    }

    public static MoveResult move(Environment env, V3 feet, double w, double h, V3 move, boolean onGround, boolean sneaking) {
        double mx = move.x(), my = move.y(), mz = move.z();
        double[] box = boxOf(feet, w, h);
        double[] region = {
                box[0] + Math.min(mx, 0) - 0.01, box[1] + Math.min(my, 0) - STEP_HEIGHT - 0.01, box[2] + Math.min(mz, 0) - 0.01,
                box[3] + Math.max(mx, 0) + 0.01, box[4] + Math.max(my, 0) + STEP_HEIGHT + 0.01, box[5] + Math.max(mz, 0) + 0.01};
        List<double[]> solids = new ArrayList<>();
        env.solids(region, solids);

        if (sneaking && onGround && my <= 0) {
            double[] bo = backOffEdge(box, mx, mz, solids);
            mx = bo[0];
            mz = bo[1];
        }
        double[] d = collide(box, mx, my, mz, solids, onGround);
        boolean hx = Math.abs(d[0] - mx) > EPS, hy = Math.abs(d[1] - my) > EPS, hz = Math.abs(d[2] - mz) > EPS;
        return new MoveResult(new V3(d[0], d[1], d[2]), hx, hy, hz, hy && my < 0);
    }


    public static final class Track {
        private final ArrayList<Sample> samples = new ArrayList<>();
        private final int capacity;
        private final Environment env;
        private long firstTick = 0;
        private boolean pendingDiscontinuity;
        private boolean anticipateTeleports = false;
        private final Map<Integer, Teleport> teleports = new HashMap<>();
        private final Map<Long, Sim> sims = new HashMap<>();

        public Track(int capacity, Environment env) {
            this.capacity = capacity;
            this.env = env;
        }

        public Track(int capacity) { this(capacity, Environment.OPEN); }

        public int size() { return samples.size(); }

        public long currentTick() { return firstTick + samples.size() - 1; }

        public void push(Sample s) {
            boolean disc = s.discontinuity() || pendingDiscontinuity;
            if (!disc && !samples.isEmpty()) {
                V3 d = s.pos().sub(samples.get(samples.size() - 1).pos());
                disc = d.horizontal() > TELEPORT_HORIZONTAL || Math.abs(d.y()) > TELEPORT_VERTICAL;
            }
            pendingDiscontinuity = false;
            if (disc != s.discontinuity()) s = s.withDiscontinuity(disc);
            samples.add(s);
            if (samples.size() > capacity) {
                samples.remove(0);
                firstTick++;
            }
            sims.keySet().removeIf(k -> (k >> 1) < firstTick);
        }

        public void flagDiscontinuity() { pendingDiscontinuity = true; }

        public void setAnticipateTeleports(boolean b) {
            if (anticipateTeleports != b) {
                anticipateTeleports = b;
                sims.clear();
            }
        }

        public void scheduleTeleport(int id, long landTick, V3 dest) {
            Teleport old = teleports.get(id);
            Teleport n = new Teleport(old != null ? old.visibleFromTick() : currentTick(), landTick, dest);
            if (!n.equals(old)) {
                teleports.put(id, n);
                sims.clear();
            }
        }

        public void cancelTeleport(int id) {
            if (teleports.remove(id) != null) sims.clear();
        }

        public void clear() {
            samples.clear();
            sims.clear();
            teleports.clear();
            pendingDiscontinuity = false;
            firstTick = 0;
        }

        public V3 latestPos() { return samples.isEmpty() ? null : samples.get(samples.size() - 1).pos(); }

        public boolean isStationary(double eps) {
            if (samples.size() < 3) return false;
            for (int i = 1; i < samples.size(); i++) {
                V3 d = samples.get(i).pos().sub(samples.get(i - 1).pos());
                if (Math.abs(d.x()) > eps || Math.abs(d.y()) > eps || Math.abs(d.z()) > eps) return false;
            }
            return true;
        }


        public V3 believedPosAt(double delayTicks, double frac) {
            int n = samples.size() - 1;
            if (n < 1) return null;
            if (delayTicks <= 1e-9) return samples.get(n - 1).pos().lerp(samples.get(n).pos(), frac);

            double now = n - 1 + frac;
            double tInfo = now - delayTicks;
            int m1 = (int) Math.floor(tInfo);
            double w = tInfo - m1;

            V3 a = project(m1, now - m1, true);
            if (a == null) return isStationary(1e-4) ? latestPos() : null;
            if (w < 1e-9) return a;
            V3 b = project(m1 + 1, now - (m1 + 1), true);
            return b == null ? a : a.lerp(b, w);
        }

        public V3 predictAhead(double ticks) {
            return project(samples.size() - 1, ticks, false);
        }

        public double believedHeight(double delayTicks, double fallback) {
            if (samples.isEmpty()) return fallback;
            int n = samples.size() - 1;
            int idx = (int) Math.round(n - 1 - delayTicks);
            return samples.get(Math.max(0, Math.min(n, idx))).height();
        }

        public double latestThrustHorizontal() {
            double[] t = rawThrust(samples.size() - 1);
            return t == null ? 0.0 : Math.hypot(t[0], t[1]);
        }

        public V3 impulseShift(double delayTicks, double frac) {
            V3 delayed = believedPosAt(delayTicks, frac);
            V3 current = believedPosAt(0.0, frac);
            return (delayed == null || current == null) ? null : delayed.sub(current);
        }


        private V3 project(int idx, double steps, boolean belief) {
            if (steps < 0) return null;
            Sim s = sim(idx, belief);
            return s == null ? null : s.at(steps);
        }

        private Sim sim(int idx, boolean belief) {
            if (idx < 2 || idx >= samples.size()) return null;
            long key = ((firstTick + idx) << 1) | (belief ? 1 : 0);
            Sim s = sims.get(key);
            if (s == null) {
                s = new Sim(idx, belief);
                sims.put(key, s);
            }
            return s;
        }

        private double[] carryAfter(int i) {
            if (i < 1) return new double[]{0, FALL_CARRY, 0};
            Sample si = samples.get(i), sp = samples.get(i - 1);
            if (si.discontinuity() || sp.surface().stuck() != null) return new double[]{0, FALL_CARRY, 0};
            V3 d = si.pos().sub(sp.pos());
            double fr = frictionOnly(sp.surface(), sp.onGround()) * si.surface().speedFactor();
            return new double[]{d.x() * fr, verticalCarry(sp.surface().medium(), d.y()), d.z() * fr};
        }

        private double[] rawThrust(int m) {
            if (m < 2 || m >= samples.size()) return null;
            Sample s2 = samples.get(m), s1 = samples.get(m - 1);
            if (s2.discontinuity()) return null;
            V3 d = s2.pos().sub(s1.pos());
            double[] c = carryAfter(m - 1);
            V3 mult = s1.surface().stuck();
            double mx = mult == null ? 1.0 : mult.x(), mz = mult == null ? 1.0 : mult.z();
            double dx = d.x() / mx, dz = d.z() / mz;
            boolean blockedX = Math.abs(d.x()) < BLOCKED_MOVE && Math.abs(c[0]) > BLOCKED_CARRY;
            boolean blockedZ = Math.abs(d.z()) < BLOCKED_MOVE && Math.abs(c[2]) > BLOCKED_CARRY;
            return new double[]{blockedX ? 0 : dx - c[0], blockedZ ? 0 : dz - c[2]};
        }

        private double[] strengthAt(int m) {
            double sx = 0, sz = 0;
            int count = 0;
            for (int k = m; k >= 2 && k > m - THRUST_WINDOW; k--) {
                double[] t = rawThrust(k);
                if (t == null || Math.hypot(t[0], t[1]) > MAX_INPUT_THRUST) continue;
                Sample start = samples.get(k - 1);
                double base = baseAccel(start.surface(), start.onGround());
                sx += t[0] / base;
                sz += t[1] / base;
                count++;
            }
            if (count == 0) return new double[]{0, 0};
            sx /= count;
            sz /= count;
            double len = Math.hypot(sx, sz);
            if (len > STRENGTH_CAP) {
                sx *= STRENGTH_CAP / len;
                sz *= STRENGTH_CAP / len;
            }
            return new double[]{sx, sz};
        }


        private final class Sim {
            final long baseTick;
            final List<V3> pts = new ArrayList<>();
            final BitSet jumps = new BitSet();
            final List<Teleport> events = new ArrayList<>();
            final double w, h;
            final boolean sneaking;
            final double sx, sz;
            V3 pos;
            boolean og;
            Surface surface;
            double cx, cy, cz;
            long tick;

            Sim(int idx, boolean belief) {
                Sample s = samples.get(idx);
                baseTick = firstTick + idx;
                tick = baseTick;
                pos = s.pos();
                og = s.onGround();
                surface = s.surface();
                w = s.width();
                h = s.height();
                sneaking = s.sneaking();
                double[] c = carryAfter(idx);
                cx = c[0]; cy = c[1]; cz = c[2];
                double[] st = strengthAt(idx);
                sx = st[0]; sz = st[1];
                for (Teleport e : teleports.values()) {
                    if (e.landTick() <= baseTick) continue;
                    if (belief && (!anticipateTeleports || e.visibleFromTick() > baseTick)) continue;
                    events.add(e);
                }
                pts.add(pos);
            }

            V3 at(double steps) {
                steps = Math.min(steps, MAX_PREDICT_STEPS);
                int k = (int) Math.floor(steps);
                double frac = steps - k;
                boolean partial = frac > 1e-9;
                while (pts.size() <= k + (partial ? 1 : 0)) step();
                V3 a = pts.get(k);
                if (!partial) return a;
                V3 b = pts.get(k + 1);
                if (jumps.get(k)) return frac < 0.5 ? a : b;
                return a.lerp(b, frac);
            }

            void step() {
                long t = tick + 1;
                for (Teleport e : events) {
                    if (e.landTick() == t) {
                        jumps.set(pts.size() - 1);
                        pos = e.dest();
                        og = false;
                        surface = env.surface(pos, w, h);
                        cx = 0; cz = 0; cy = FALL_CARRY;
                        tick = t;
                        pts.add(pos);
                        return;
                    }
                }

                double accel = baseAccel(surface, og);
                double vx = cx + sx * accel, vy = cy, vz = cz + sz * accel;
                if (surface.medium() == Medium.CLIMBING) {
                    vx = Math.max(-0.15, Math.min(0.15, vx));
                    vz = Math.max(-0.15, Math.min(0.15, vz));
                    vy = Math.max(vy, -0.15);
                    if (sneaking && vy < 0) vy = 0;
                }
                V3 mult = surface.stuck();
                V3 move = mult == null ? new V3(vx, vy, vz) : new V3(vx * mult.x(), vy * mult.y(), vz * mult.z());

                MoveResult r = MotionPredictor.move(env, pos, w, h, move, og, sneaking);
                V3 npos = pos.add(r.delta());
                Surface next = env.surface(npos, w, h);

                if (mult != null) {
                    cx = 0; cz = 0; cy = FALL_CARRY;
                } else {
                    double fr = frictionOnly(surface, og) * next.speedFactor();
                    cx = (r.hitX() ? 0 : vx) * fr;
                    cz = (r.hitZ() ? 0 : vz) * fr;
                    cy = verticalCarry(surface.medium(), r.hitY() ? 0 : vy);
                }
                og = r.onGround();
                pos = npos;
                surface = next;
                tick = t;
                pts.add(pos);
            }
        }
    }


    public static double rayBox(V3 o, V3 dir, Box b) {
        double[] oo = {o.x(), o.y(), o.z()}, dd = {dir.x(), dir.y(), dir.z()};
        double[] lo = {b.min().x(), b.min().y(), b.min().z()}, hi = {b.max().x(), b.max().y(), b.max().z()};
        double tMin = 0, tMax = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 3; i++) {
            if (Math.abs(dd[i]) < 1e-12) {
                if (oo[i] < lo[i] || oo[i] > hi[i]) return Double.NaN;
            } else {
                double t1 = (lo[i] - oo[i]) / dd[i], t2 = (hi[i] - oo[i]) / dd[i];
                if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin > tMax) return Double.NaN;
            }
        }
        return tMin;
    }

    public static double distanceToBox(V3 p, Box b) {
        double dx = Math.max(Math.max(b.min().x() - p.x(), 0), p.x() - b.max().x());
        double dy = Math.max(Math.max(b.min().y() - p.y(), 0), p.y() - b.max().y());
        double dz = Math.max(Math.max(b.min().z() - p.z(), 0), p.z() - b.max().z());
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    public static boolean leavesReach(Track target, Track self, double eyeHeight, double width, double height,
                                      double reach, double margin, int ticks) {
        if (ticks < 1) return false;
        for (int i = Math.max(1, ticks / 2); i <= ticks; i++) {
            V3 t = target.predictAhead(i), s = self.predictAhead(i);
            if (t == null || s == null) return false;
            double d = distanceToBox(new V3(s.x(), s.y() + eyeHeight, s.z()), Box.around(t, width, height, 0.0));
            if (d <= reach) return false;
            if (i == ticks && d <= reach + margin) return false;
        }
        return true;
    }

    public static boolean believesOnTargetAt(V3 eye, V3 look, double reach, Track t, double reactionMs,
                                             double frac, double width, double height, double margin) {
        double delay = reactionMs / MS_PER_TICK;
        V3 p = t.believedPosAt(delay, frac);
        if (p == null) return false;
        double dist = rayBox(eye, look, Box.around(p, width, t.believedHeight(delay, height), margin));
        return !Double.isNaN(dist) && dist <= reach;
    }
}